package com.astral.checkin;

import com.astral.checkin.CheckinDeviceProviderAdapter.DeviceAuthorization;
import com.astral.checkin.CheckinDeviceProviderAdapter.DeviceProviderContext;
import com.astral.checkin.CheckinDeviceProviderAdapter.PollOutcome;
import com.astral.checkin.CheckinDeviceProviderAdapter.PollStatus;
import com.astral.checkin.CheckinDeviceProviderAdapter.ProviderGrant;
import com.astral.checkin.CheckinDeviceProviderAdapter.RefreshOutcome;
import com.astral.checkin.CheckinDeviceProviderAdapter.RefreshStatus;
import com.astral.checkin.CheckinDtos.DeviceFlowAdmission;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttempt;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttemptMapper;
import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.checkin.proxy.ProxyRoute;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.metrics.JobMetrics;
import com.astral.plugin.api.PluginRegistry;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Device Flow authorization lifecycle (design 9.3-9.6): create, cancel, refresh and the bounded poll worker.
 * Every provider call runs outside a transaction between two short transactional sections; write paths lock
 * Site then Account then Attempt (definition locking belongs to the account service domain). Provider grants are
 * persisted with generation, credentialVersion and lease-epoch CAS so late responses can never overwrite newer
 * credentials. Manual start and refresh requests are made idempotent through job_command_receipt rows persisted
 * before any provider call. The state machine stops at PROVIDER_AUTHORIZED; the target-site bridge
 * (EXCHANGING/VERIFIED) is a later slice.
 */
@Service
public class CheckinDeviceFlowService {

    private static final Logger log = LoggerFactory.getLogger(CheckinDeviceFlowService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Added to CheckinDtos.DeviceFlowAvailability by the backend owner; string compared until then. */
    private static final String AVAILABLE = "AVAILABLE";

    private static final String KIND_DEVICE = "DEVICE_CODE";
    private static final String KIND_REFRESH = "TOKEN_REFRESH";
    private static final String RECEIPT_START = "DEVICE_FLOW_START";
    private static final String RECEIPT_REFRESH = "TOKEN_REFRESH";
    private static final String RECEIPT_CANCEL = "AUTH_ATTEMPT_CANCEL";
    private static final Set<String> ACTIVE_STATES = Set.of("CREATED", "PENDING", "PROVIDER_AUTHORIZED", "EXCHANGING");

    private static final Duration DEVICE_AUTH_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REFRESH_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration STAGE_WINDOW = Duration.ofSeconds(60);
    private static final Duration POLL_LEASE = Duration.ofSeconds(45);
    private static final Duration REFRESH_LEASE = Duration.ofSeconds(60);
    private static final long SLOW_DOWN_STEP_SECONDS = 5;
    private static final long MAX_TRANSPORT_BACKOFF_SECONDS = 600;
    private static final long MAX_ATTEMPT_LIFETIME_SECONDS = 86_400L;
    private static final long REFRESH_LEAD_CAP_SECONDS = 3_600L;
    private static final long REFRESH_RETRY_BACKOFF_SECONDS = 300;
    private static final long EXCHANGE_LEASE_SECONDS = 45;
    private static final long EXCHANGE_POOL_RETRY_SECONDS = 5;
    private static final Set<String> TRANSPORT_FAILURE_CODES =
            Set.of("NETWORK_ERROR", "REQUEST_TIMEOUT", "REQUEST_INTERRUPTED", "PROXY_UNAVAILABLE", "PROXY_AUTH_FAILED");
    private static final long EXCHANGE_CANDIDATE_TTL_SECONDS = 300;
    private static final String AUTHORIZATION_VERIFIED_EVENT = "checkinAuthorizationCompleted";
    private static final int WORKER_BATCH = 5;
    private static final long WORKER_SCAN_SECONDS = 5;
    private static final Set<String> POLLING_STATES = Set.of("CREATED", "PENDING");
    private static final String NODE = "node:" + UUID.randomUUID();

    private final PluginRegistry plugins;
    private final CheckinService checkinService;
    private final CheckinSiteMapper sites;
    private final CheckinAccountMapper accounts;
    private final CheckinProviderMapper providers;
    private final CheckinAuthAttemptMapper attempts;
    private final JdbcTemplate jdbc;
    private final JobAuditEventMapper audits;
    private final JobCommandReceiptMapper receipts;
    private final JobOutboxMapper outbox;
    private final TransactionTemplate tx;
    private final JobCredentialVault vault;
    private final JobSettingsService settings;
    private final ObjectProvider<CheckinDeviceProviderAdapter> deviceFlowAdapters;
    private final ObjectProvider<CheckinSiteSessionAdapter> siteSessionAdapters;
    private final CheckinProxyService proxies;
    private ScheduledExecutorService worker;
    private boolean draining;

    CheckinDeviceFlowService(
            PluginRegistry plugins,
            CheckinService checkinService,
            CheckinSiteMapper sites,
            CheckinAccountMapper accounts,
            CheckinProviderMapper providers,
            CheckinAuthAttemptMapper attempts,
            JdbcTemplate jdbc,
            JobAuditEventMapper audits,
            JobCommandReceiptMapper receipts,
            JobOutboxMapper outbox,
            TransactionTemplate tx,
            JobCredentialVault vault,
            JobSettingsService settings,
            ObjectProvider<CheckinDeviceProviderAdapter> deviceFlowAdapters,
            ObjectProvider<CheckinSiteSessionAdapter> siteSessionAdapters,
            CheckinProxyService proxies) {
        this.plugins = plugins;
        this.checkinService = checkinService;
        this.sites = sites;
        this.accounts = accounts;
        this.providers = providers;
        this.attempts = attempts;
        this.jdbc = jdbc;
        this.audits = audits;
        this.receipts = receipts;
        this.outbox = outbox;
        this.tx = new JobTransactionTemplate(Objects.requireNonNull(tx.getTransactionManager()));
        this.tx.setTimeout(5);
        this.vault = vault;
        this.settings = settings;
        this.deviceFlowAdapters = deviceFlowAdapters;
        this.siteSessionAdapters = siteSessionAdapters;
        this.proxies = proxies;
    }

    /** Starts a device-flow authorization attempt. expectedVersion is the account version (optimistic lock). */
    public AttemptView startDeviceFlow(long accountId, long actorId, String requestId, int expectedVersion) {
        requireEnabled();
        requireText(requestId, 128, "requestId");
        requireTransactionFree();
        positive(actorId);
        StageOutcome staged = tx.execute(status -> stage(accountId, actorId, requestId, expectedVersion));
        if (staged.existing() != null) {
            return staged.existing();
        }
        DeviceAuthorization authorization = null;
        String failureCode = null;
        try {
            ResolvedAdapter resolved = resolve(staged.staged().providerId());
            authorization = resolved.adapter().begin(resolved.context(), DEVICE_AUTH_TIMEOUT);
            validateAuthorization(authorization, resolved.provider());
        } catch (CheckinHttpTransport.Failure ex) {
            failureCode = sanitize(ex.getMessage());
        } catch (RuntimeException ex) {
            // Provider exceptions may echo sensitive material; log a fixed code without the payload.
            log.warn(
                    "Device flow begin aborted code=DEVICE_FLOW_BEGIN_ERROR type={}",
                    ex.getClass().getSimpleName());
            failureCode = "PROVIDER_UNAVAILABLE";
        }
        final DeviceAuthorization granted = authorization;
        final String failure = failureCode;
        final long attemptId = staged.staged().attemptId();
        return tx.execute(status -> stagedResult(attemptId, granted, failure));
    }

    /** Read-only requester view. Never mutates state and never drives provider polling. */
    public AttemptView authAttempt(long attemptId, long actorId) {
        requireEnabled();
        CheckinAuthAttempt attempt = requireRow(attemptRow(positive(attemptId)));
        if (!Objects.equals(attempt.getRequestedBy(), actorId)) {
            throw BusinessException.of("Authorization attempt not found");
        }
        return view(attempt);
    }

    /** Reopening the authorization panel recovers only this requester's current active generation. */
    public AttemptView activeAuthorization(long accountId, long actorId) {
        requireEnabled();
        positive(actorId);
        requireRow(accountRow(positive(accountId)));
        List<CheckinAuthAttempt> rows = jdbc.query(
                "SELECT a.* FROM checkin_auth_attempt a JOIN checkin_account c ON c.id=a.account_id "
                        + "WHERE a.account_id=? AND a.requested_by=? AND a.generation=c.auth_generation "
                        + "AND c.archived_at IS NULL AND a.state IN ('CREATED','PENDING','PROVIDER_AUTHORIZED','EXCHANGING') "
                        + "AND (a.expires_at IS NULL OR a.expires_at>?) ORDER BY a.generation DESC LIMIT 1",
                BeanPropertyRowMapper.newInstance(CheckinAuthAttempt.class),
                accountId,
                actorId,
                dbNow());
        return rows.isEmpty() ? null : view(rows.getFirst());
    }

    /** Cancels an active attempt owned by the requester and retains the original command receipt. */
    public AttemptView cancelDeviceFlow(long attemptId, long actorId, String requestId) {
        requireEnabled();
        requireText(requestId, 128, "requestId");
        positive(actorId);
        CheckinAuthAttempt brief = requireRow(attemptRow(positive(attemptId)));
        if (!Objects.equals(brief.getRequestedBy(), actorId)) {
            throw BusinessException.of("Authorization attempt not found");
        }
        return tx.execute(status -> {
            CheckinAccount accountHint = requireRow(accountRow(brief.getAccountId()));
            requireRow(sites.lock(accountHint.getSiteId()));
            CheckinAccount account = requireRow(accounts.lock(brief.getAccountId()));
            CheckinAuthAttempt attempt = requireRow(attempts.lock(attemptId));
            if (!Objects.equals(attempt.getRequestedBy(), actorId)) {
                throw BusinessException.of("Authorization attempt not found");
            }
            String hash = requestHash(RECEIPT_CANCEL, attemptId, actorId, requestId, null);
            JobCommandReceipt prior = findReceipt(RECEIPT_CANCEL, attemptId, requestId);
            if (prior != null) return replayReceipt(prior, actorId, account.getId(), attempt.getKind(), hash);
            LocalDateTime now = dbNow();
            if (ACTIVE_STATES.contains(attempt.getState())) {
                if (Objects.equals(account.getAuthGeneration(), attempt.getGeneration())) {
                    requireOne(jdbc.update(
                            "UPDATE checkin_account SET auth_generation=auth_generation+1, "
                                    + "refresh_owner=NULL, refresh_lease_until=NULL, refresh_epoch=refresh_epoch+1 "
                                    + "WHERE id=? AND auth_generation=?",
                            account.getId(),
                            attempt.getGeneration()));
                }
                requireOne(jdbc.update(
                        "UPDATE checkin_auth_attempt SET state='CANCELLED', failure_code=NULL, "
                                + "device_code_cipher=NULL, user_code_cipher=NULL, candidate_credentials_cipher=NULL, "
                                + "verification_uri=NULL, next_poll_at=NULL, lease_owner=NULL, lease_until=NULL "
                                + "WHERE id=? AND generation=? AND lease_epoch=?",
                        attempt.getId(),
                        attempt.getGeneration(),
                        attempt.getLeaseEpoch()));
                recordAudit(
                        "ADMIN",
                        actorId,
                        "AUTH_ATTEMPT",
                        attempt.getId(),
                        "DEVICE_FLOW_CANCELLED",
                        requestId,
                        Map.of("accountId", Long.toString(account.getId())));
            }
            insertReceipt(RECEIPT_CANCEL, attemptId, requestId, hash, actorId, attemptId, now);
            settleReceipts(account.getId(), now);
            return view(requireRow(attemptRow(attemptId)));
        });
    }

    /** On-demand single-flight refresh. expectedVersion is the account version. */
    public AttemptView refreshProviderGrant(long accountId, long actorId, String requestId, int expectedVersion) {
        requireEnabled();
        requireText(requestId, 128, "requestId");
        requireTransactionFree();
        positive(actorId);
        RefreshClaim claim = tx.execute(status -> claimRefresh(accountId, actorId, requestId, expectedVersion, false));
        if (claim.existing() != null) {
            return claim.existing();
        }
        return applyRefresh(claim.claimed(), actorId, requestId, true);
    }

    private StageOutcome stage(long accountId, long actorId, String requestId, Integer expectedVersion) {
        CheckinAccount brief = requireRow(accountRow(positive(accountId)));
        CheckinSite site = requireRow(sites.lock(brief.getSiteId()));
        CheckinAccount account = requireRow(accounts.lock(accountId));
        JobCommandReceipt prior = findReceipt(RECEIPT_START, accountId, requestId);
        if (prior != null) {
            return new StageOutcome(
                    null,
                    replayReceipt(
                            prior,
                            actorId,
                            accountId,
                            KIND_DEVICE,
                            requestHash(RECEIPT_START, accountId, actorId, requestId, expectedVersion)));
        }
        requireAdmission(accountId);
        requireVersion(account.getVersion(), expectedVersion);
        if (!KIND_DEVICE.equals(account.getAuthType())
                || account.getProviderId() == null
                || account.getArchivedAt() != null
                || site.getArchivedAt() != null) {
            throw BusinessException.of("Device flow unavailable for this account");
        }
        LocalDateTime now = dbNow();
        long generation = Math.incrementExact(account.getAuthGeneration());
        attempts.cancelSuperseded(accountId);
        requireOne(accounts.advanceAuthorization(accountId, generation, now));
        CheckinAuthAttempt attempt = new CheckinAuthAttempt();
        attempt.setAccountId(accountId);
        attempt.setGeneration(generation);
        attempt.setKind(KIND_DEVICE);
        attempt.setState("CREATED");
        attempt.setBaseCredentialVersion(account.getCredentialVersion());
        attempt.setRequestedBy(actorId);
        attempt.setLeaseEpoch(0L);
        attempt.setCreateTime(now);
        attempt.setExpiresAt(now.plus(STAGE_WINDOW));
        requireInsert(attempts.insert(attempt), attempt.getId());
        insertReceipt(
                RECEIPT_START,
                accountId,
                requestId,
                requestHash(RECEIPT_START, accountId, actorId, requestId, expectedVersion),
                actorId,
                attempt.getId(),
                now);
        recordAudit(
                "ADMIN",
                actorId,
                "ACCOUNT",
                accountId,
                "DEVICE_FLOW_STARTED",
                requestId,
                Map.of(
                        "attemptId", Long.toString(attempt.getId()),
                        "generation", Long.toString(generation)));
        settleReceipts(accountId, now);
        return new StageOutcome(new StagedStart(attempt.getId(), accountId, account.getProviderId(), actorId), null);
    }

    /**
     * Replays a prior receipt: identical retries return the original attempt view without reopening the
     * generation or calling the provider again; a different request body under the same requestId is rejected.
     */
    private AttemptView replayReceipt(
            JobCommandReceipt receipt, long actorId, long accountId, String kind, String requestHash) {
        return view(retainedReceiptAttempt(receipt, actorId, accountId, kind, requestHash));
    }

    private CheckinAuthAttempt retainedReceiptAttempt(
            JobCommandReceipt receipt, long actorId, long accountId, String kind, String requestHash) {
        if (!Objects.equals(receipt.getActorId(), actorId)) {
            throw BusinessException.of("Authorization attempt not found");
        }
        if (!Objects.equals(receipt.getRequestHash(), requestHash)) {
            throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
        }
        if ("TOMBSTONE".equals(receipt.getState())
                || receipt.getResultJson() == null
                || receipt.getResultJson().isBlank()) {
            throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
        }
        CheckinAuthAttempt attempt = attemptRow(receiptAttemptId(receipt));
        if (attempt == null) throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
        if (attempt.getAccountId() != accountId
                || !Objects.equals(attempt.getKind(), kind)
                || !Objects.equals(attempt.getRequestedBy(), actorId)) {
            throw BusinessException.of("Authorization attempt not found");
        }
        boolean protectedReceipt = "PENDING".equals(receipt.getState()) || ACTIVE_STATES.contains(attempt.getState());
        if (!protectedReceipt && receipt.getExpiresAt() != null && !dbNow().isBefore(receipt.getExpiresAt())) {
            throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
        }
        return attempt;
    }

    private AttemptView stagedResult(long attemptId, DeviceAuthorization authorization, String failureCode) {
        CheckinAuthAttempt brief = requireRow(attemptRow(attemptId));
        if (!"CREATED".equals(brief.getState())) {
            return view(brief);
        }
        CheckinAccount account = requireRow(accounts.lock(brief.getAccountId()));
        CheckinAuthAttempt attempt = requireRow(attempts.lock(attemptId));
        if (!"CREATED".equals(attempt.getState())) return view(attempt);
        if (!Objects.equals(account.getAuthGeneration(), attempt.getGeneration())) {
            requireOne(jdbc.update(
                    "UPDATE checkin_auth_attempt SET state='CANCELLED', failure_code='SUPERSEDED', "
                            + "device_code_cipher=NULL, user_code_cipher=NULL, candidate_credentials_cipher=NULL, "
                            + "verification_uri=NULL, next_poll_at=NULL "
                            + "WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='CREATED' AND generation=? "
                            + "AND lease_epoch=?",
                    attemptId,
                    attempt.getGeneration(),
                    attempt.getLeaseEpoch()));
            settleReceipts(account.getId(), dbNow());
            return view(requireRow(attemptRow(attemptId)));
        }
        LocalDateTime now = dbNow();
        if (failureCode != null) {
            requireOne(jdbc.update(
                    "UPDATE checkin_auth_attempt SET state='FAILED', failure_code=? WHERE id=? AND kind='" + KIND_DEVICE
                            + "' AND state='CREATED' AND generation=? AND lease_epoch=?",
                    failureCode,
                    attemptId,
                    attempt.getGeneration(),
                    attempt.getLeaseEpoch()));
        } else {
            long lifetime = Math.min(authorization.expiresInSeconds(), MAX_ATTEMPT_LIFETIME_SECONDS);
            long interval = Math.max(1, authorization.intervalSeconds());
            String deviceCipher = seal(attemptId, "device_code_cipher", 1, authorization.deviceCode());
            String userCipher = seal(attemptId, "user_code_cipher", 1, authorization.userCode());
            String completeCipher = authorization.verificationUriComplete() == null
                    ? null
                    : seal(
                            attemptId,
                            "candidate_credentials_cipher",
                            1,
                            completeJson(authorization.verificationUriComplete()));
            requireOne(jdbc.update(
                    "UPDATE checkin_auth_attempt SET state='PENDING', device_code_cipher=?, user_code_cipher=?, "
                            + "candidate_credentials_cipher=?, verification_uri=?, expires_at=?, next_poll_at=?, "
                            + "poll_interval_seconds=?, failure_code=NULL WHERE id=? AND kind='" + KIND_DEVICE
                            + "' AND state='CREATED' AND generation=? AND lease_epoch=?",
                    deviceCipher,
                    userCipher,
                    completeCipher,
                    authorization.verificationUri().toString(),
                    now.plusSeconds(lifetime),
                    now.plusSeconds(interval),
                    interval,
                    attemptId,
                    attempt.getGeneration(),
                    attempt.getLeaseEpoch()));
        }
        settleReceipts(account.getId(), now);
        return view(requireRow(attemptRow(attemptId)));
    }

    private void requireAdmission(long accountId) {
        DeviceFlowAdmission admission = checkinService.deviceFlowAdmission(accountId);
        // Enum.name() is the production admission contract; fixtures must supply a real constant.
        String availability = admission == null || admission.availability() == null
                ? ""
                : admission.availability().name();
        if (!AVAILABLE.equals(availability)) {
            throw BusinessException.of("Device flow unavailable: " + availability);
        }
    }

    private RefreshClaim claimRefresh(
            long accountId, Long actorId, String requestId, Integer expectedVersion, boolean dueOnly) {
        CheckinAccount brief = requireRow(accountRow(positive(accountId)));
        CheckinSite site = requireRow(sites.lock(brief.getSiteId()));
        CheckinAccount account = requireRow(accounts.lock(accountId));
        LocalDateTime now = dbNow();
        Long replayAttemptId = null;
        if (!dueOnly) {
            JobCommandReceipt prior = findReceipt(RECEIPT_REFRESH, accountId, requestId);
            if (prior != null) {
                CheckinAuthAttempt priorAttempt = retainedReceiptAttempt(
                        prior,
                        actorId,
                        accountId,
                        KIND_REFRESH,
                        requestHash(RECEIPT_REFRESH, accountId, actorId, requestId, expectedVersion));
                if (!"CREATED".equals(priorAttempt.getState())) {
                    return new RefreshClaim(null, view(priorAttempt));
                }
                if (!Objects.equals(priorAttempt.getGeneration(), account.getAuthGeneration())
                        || !Objects.equals(priorAttempt.getBaseCredentialVersion(), account.getCredentialVersion())) {
                    jdbc.update(
                            "UPDATE checkin_auth_attempt SET state='CANCELLED', failure_code='SUPERSEDED' "
                                    + "WHERE id=? AND state='CREATED'",
                            priorAttempt.getId());
                    settleReceipts(accountId, now);
                    return new RefreshClaim(null, view(requireRow(attemptRow(priorAttempt.getId()))));
                }
                replayAttemptId = priorAttempt.getId();
            }
        }
        requireAdmission(accountId);
        if (account.getArchivedAt() != null
                || site.getArchivedAt() != null
                || !KIND_DEVICE.equals(account.getAuthType())
                || account.getProviderId() == null) {
            throw BusinessException.of("Device flow unavailable for this account");
        }
        if (expectedVersion != null && replayAttemptId == null) requireVersion(account.getVersion(), expectedVersion);
        if (account.getRefreshTokenCipher() == null) {
            throw BusinessException.of("Refresh token unavailable for this account");
        }
        LocalDateTime lease = now.plus(REFRESH_LEASE);
        String claimSql =
                "UPDATE checkin_account SET refresh_owner=?, refresh_epoch=refresh_epoch+1, refresh_lease_until=? "
                        + "WHERE id=? AND auth_type='" + KIND_DEVICE + "' AND archived_at IS NULL "
                        + "AND refresh_token_cipher IS NOT NULL "
                        + "AND (refresh_lease_until IS NULL OR refresh_lease_until<=?)";
        int claimed;
        if (dueOnly) {
            claimSql = claimSql
                    + " AND next_refresh_at IS NOT NULL AND next_refresh_at<=? "
                    + "AND (session_health IS NULL OR session_health<>'AUTH_REQUIRED')";
            claimed = jdbc.update(claimSql, NODE, lease, accountId, now, now);
        } else {
            claimed = jdbc.update(claimSql, NODE, lease, accountId, now);
        }
        if (claimed != 1) {
            if (dueOnly) {
                return new RefreshClaim(null, null);
            }
            throw BusinessException.of("Token refresh already in progress");
        }
        if (replayAttemptId == null) {
            // One active attempt row per account: the account's previous grant attempt row must close before
            // a manual refresh can hold its own in-flight row.
            attempts.cancelSuperseded(accountId);
            // (account_id, generation) is globally unique across attempt kinds. A manual refresh advances
            // the account's authorization generation under the account lock and snapshots the new
            // generation, so refresh rows share the same monotonic positive domain as device-code attempts.
            long generation = Math.incrementExact(account.getAuthGeneration());
            requireOne(accounts.advanceAuthorization(accountId, generation, now));
            CheckinAuthAttempt attempt = new CheckinAuthAttempt();
            attempt.setAccountId(accountId);
            attempt.setGeneration(generation);
            attempt.setKind(KIND_REFRESH);
            attempt.setState("CREATED");
            attempt.setBaseCredentialVersion(account.getCredentialVersion());
            attempt.setRequestedBy(actorId == null ? 0L : actorId);
            attempt.setLeaseEpoch(0L);
            attempt.setCreateTime(now);
            requireInsert(attempts.insert(attempt), attempt.getId());
            if (!dueOnly) {
                insertReceipt(
                        RECEIPT_REFRESH,
                        accountId,
                        requestId,
                        requestHash(RECEIPT_REFRESH, accountId, actorId, requestId, expectedVersion),
                        actorId,
                        attempt.getId(),
                        now);
            }
            replayAttemptId = attempt.getId();
        }
        settleReceipts(accountId, now);
        CheckinAccount refreshed = requireRow(accountRow(accountId));
        return new RefreshClaim(
                new ClaimedRefresh(
                        accountId,
                        refreshed.getProviderId(),
                        refreshed.getAuthGeneration(),
                        refreshed.getCredentialVersion(),
                        refreshed.getRefreshEpoch(),
                        refreshed.getRefreshTokenCipher(),
                        replayAttemptId),
                null);
    }

    private AttemptView applyRefresh(ClaimedRefresh claimed, Long actorId, String requestId, boolean manual) {
        RefreshOutcome outcome;
        try {
            String refreshToken = open(claimed.accountId(), "refresh_token_cipher", claimed.refreshTokenCipher());
            if (refreshToken == null) {
                outcome = new RefreshOutcome(RefreshStatus.TRANSPORT_ERROR, null, "CREDENTIAL_UNAVAILABLE");
            } else {
                ResolvedAdapter resolved = resolve(claimed.providerId());
                outcome = resolved.adapter().refresh(resolved.context(), refreshToken, REFRESH_TIMEOUT);
            }
        } catch (CheckinHttpTransport.Failure ex) {
            outcome = new RefreshOutcome(RefreshStatus.TRANSPORT_ERROR, null, sanitize(ex.getMessage()));
        } catch (RuntimeException ex) {
            log.warn("Device flow refresh driver error type={}", ex.getClass().getSimpleName());
            outcome = new RefreshOutcome(RefreshStatus.TRANSPORT_ERROR, null, "PROVIDER_UNAVAILABLE");
        }
        final RefreshOutcome result = outcome;
        AttemptView staged = tx.execute(status -> stageRefreshOutcome(claimed, actorId, requestId, result, manual));
        if (staged != null && "EXCHANGING".equals(staged.state())) exchangeAttempt(claimed.attemptId());
        return view(requireRow(attemptRow(claimed.attemptId())));
    }

    private AttemptView stageRefreshOutcome(
            ClaimedRefresh claimed, Long actorId, String requestId, RefreshOutcome outcome, boolean manual) {
        CheckinAccount brief = requireRow(accountRow(claimed.accountId()));
        CheckinSite site = requireRow(sites.lock(brief.getSiteId()));
        CheckinAccount account = requireRow(accounts.lock(claimed.accountId()));
        CheckinAuthAttempt attempt = requireRow(attempts.lock(claimed.attemptId()));
        LocalDateTime now = dbNow();
        if (!"CREATED".equals(attempt.getState())
                || !Objects.equals(attempt.getGeneration(), claimed.generation())
                || !Objects.equals(account.getAuthGeneration(), claimed.generation())
                || !Objects.equals(account.getCredentialVersion(), claimed.baseCredentialVersion())
                || !Objects.equals(account.getRefreshEpoch(), claimed.refreshEpoch())
                || !Objects.equals(account.getRefreshOwner(), NODE)) {
            return view(attempt);
        }
        if (outcome.status() == RefreshStatus.REFRESHED
                && outcome.grant() != null
                && outcome.grant().accessToken() != null
                && !outcome.grant().accessToken().isBlank()) {
            ProviderGrant grant = outcome.grant();
            long nextVersion = Math.incrementExact(claimed.baseCredentialVersion());
            String accessCipher = seal(claimed.accountId(), "access_token_cipher", nextVersion, grant.accessToken());
            String refreshCipher = grant.refreshToken() == null
                    ? claimed.refreshTokenCipher()
                    : seal(claimed.accountId(), "refresh_token_cipher", nextVersion, grant.refreshToken());
            LocalDateTime tokenExpires =
                    grant.expiresInSeconds() == null ? null : now.plusSeconds(grant.expiresInSeconds());
            CheckinProvider provider = requireRow(providers.selectById(claimed.providerId()));
            long workflowId = site.getPublishedWorkflowId() == null ? 0L : site.getPublishedWorkflowId();
            String candidate = candidateJson(
                    accessCipher,
                    refreshCipher,
                    tokenExpires,
                    grant.expiresInSeconds(),
                    claimed.generation(),
                    claimed.baseCredentialVersion(),
                    account.getVersion(),
                    account.getSessionGeneration(),
                    claimed.refreshEpoch(),
                    site.getVersion(),
                    workflowId,
                    provider.getVersion(),
                    true);
            String cipher = seal(claimed.attemptId(), "candidate_credentials_cipher", 1, candidate);
            requireOne(jdbc.update(
                    "UPDATE checkin_auth_attempt SET state='EXCHANGING',failure_code=NULL,"
                            + "candidate_credentials_cipher=?,expires_at=?,lease_owner=NULL,lease_until=NULL "
                            + "WHERE id=? AND kind='" + KIND_REFRESH + "' AND state='CREATED' AND generation=?",
                    cipher,
                    now.plusSeconds(EXCHANGE_CANDIDATE_TTL_SECONDS),
                    claimed.attemptId(),
                    claimed.generation()));
            requireOne(jdbc.update(
                    "UPDATE checkin_account SET refresh_owner=NULL,refresh_lease_until=NULL "
                            + "WHERE id=? AND refresh_epoch=? AND refresh_owner=?",
                    claimed.accountId(),
                    claimed.refreshEpoch(),
                    NODE));
            recordAudit(
                    manual ? "ADMIN" : "SYSTEM",
                    actorId == null ? 0L : actorId,
                    "AUTH_ATTEMPT",
                    claimed.attemptId(),
                    "TOKEN_REFRESH_STAGED",
                    requestId,
                    Map.of("accountId", Long.toString(claimed.accountId())));
            return view(requireRow(attemptRow(claimed.attemptId())));
        }
        String failure = outcome.status() == RefreshStatus.AUTH_REQUIRED
                ? "AUTH_REQUIRED"
                : outcome.errorCode() == null ? "TRANSPORT_ERROR" : sanitize(outcome.errorCode());
        jdbc.update(
                "UPDATE checkin_account SET next_refresh_at=?,refresh_owner=NULL,refresh_lease_until=NULL "
                        + "WHERE id=? AND auth_generation=? AND credential_version=? AND refresh_epoch=? AND refresh_owner=?",
                outcome.status() == RefreshStatus.AUTH_REQUIRED ? null : now.plusSeconds(REFRESH_RETRY_BACKOFF_SECONDS),
                claimed.accountId(),
                claimed.generation(),
                claimed.baseCredentialVersion(),
                claimed.refreshEpoch(),
                NODE);
        requireOne(jdbc.update(
                "UPDATE checkin_auth_attempt SET state='FAILED',failure_code=? " + "WHERE id=? AND kind='"
                        + KIND_REFRESH + "' AND state='CREATED' AND generation=?",
                failure,
                claimed.attemptId(),
                claimed.generation()));
        recordAudit(
                manual ? "ADMIN" : "SYSTEM",
                actorId == null ? 0L : actorId,
                "AUTH_ATTEMPT",
                claimed.attemptId(),
                "TOKEN_REFRESH_FAILED",
                requestId,
                Map.of("accountId", Long.toString(claimed.accountId()), "reason", failure));
        settleReceipts(claimed.accountId(), now);
        return view(requireRow(attemptRow(claimed.attemptId())));
    }

    private String candidateJson(
            String accessCipher,
            String refreshCipher,
            LocalDateTime tokenExpiresAt,
            Long expiresInSeconds,
            long generation,
            long baseCredentialVersion,
            int accountVersion,
            long sessionGeneration,
            long refreshEpoch,
            int siteVersion,
            long workflowId,
            int providerVersion,
            boolean refresh) {
        ObjectNode node = JSON.createObjectNode();
        node.put("accessTokenCipher", accessCipher);
        if (refreshCipher != null) node.put("refreshTokenCipher", refreshCipher);
        if (tokenExpiresAt != null) node.put("tokenExpiresAt", tokenExpiresAt.toString());
        if (expiresInSeconds != null) node.put("expiresInSeconds", expiresInSeconds);
        node.put("generation", generation);
        node.put("baseCredentialVersion", baseCredentialVersion);
        node.put("accountVersion", accountVersion);
        node.put("sessionGeneration", sessionGeneration);
        node.put("refreshEpoch", refreshEpoch);
        node.put("siteVersion", siteVersion);
        node.put("workflowId", workflowId);
        node.put("providerVersion", providerVersion);
        node.put("refresh", refresh);
        return JSON.writeValueAsString(node);
    }

    private CandidateGrant parseCandidate(String ciphertext, long attemptId) {
        String plain = open(attemptId, "candidate_credentials_cipher", ciphertext);
        if (plain == null) throw new CheckinHttpTransport.Failure("CANDIDATE_UNAVAILABLE");
        try {
            JsonNode node = JSON.readTree(plain);
            if (!node.isObject()
                    || !node.path("accessTokenCipher").isString()
                    || node.path("accessTokenCipher").asString().isBlank()) {
                throw new IllegalArgumentException();
            }
            JsonNode expires = node.path("tokenExpiresAt");
            return new CandidateGrant(
                    node.path("accessTokenCipher").asString(),
                    node.path("refreshTokenCipher").isString()
                            ? node.path("refreshTokenCipher").asString()
                            : null,
                    expires.isString() ? LocalDateTime.parse(expires.asString()) : null,
                    node.path("expiresInSeconds").isNumber()
                            ? node.path("expiresInSeconds").longValue()
                            : null,
                    node.path("generation").longValue(),
                    node.path("baseCredentialVersion").longValue(),
                    node.path("accountVersion").intValue(),
                    node.path("sessionGeneration").longValue(),
                    node.path("refreshEpoch").longValue(),
                    node.path("siteVersion").intValue(),
                    node.path("workflowId").longValue(),
                    node.path("providerVersion").intValue(),
                    node.path("refresh").asBoolean());
        } catch (RuntimeException ex) {
            throw new CheckinHttpTransport.Failure("CANDIDATE_INVALID");
        }
    }

    private LocalDateTime nextRefreshAt(LocalDateTime tokenExpires, Long expiresInSeconds) {
        if (tokenExpires == null || expiresInSeconds == null) {
            return null;
        }
        long lead = Math.min(REFRESH_LEAD_CAP_SECONDS, Math.max(60, expiresInSeconds / 10));
        return tokenExpires
                .minusSeconds(lead)
                .minusSeconds(ThreadLocalRandom.current().nextLong(60));
    }

    private ClaimedPoll claimPoll(long attemptId) {
        CheckinAuthAttempt hint = requireRow(attemptRow(attemptId));
        CheckinAccount accountHint = requireRow(accountRow(hint.getAccountId()));
        requireRow(sites.lock(accountHint.getSiteId()));
        CheckinAccount account = requireRow(accounts.lock(accountHint.getId()));
        LocalDateTime now = dbNow();
        int claimed = jdbc.update(
                "UPDATE checkin_auth_attempt SET lease_owner=?, lease_epoch=lease_epoch+1, lease_until=? "
                        + "WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='PENDING' AND next_poll_at<=? "
                        + "AND (lease_until IS NULL OR lease_until<=?)",
                NODE,
                now.plus(POLL_LEASE),
                attemptId,
                now,
                now);
        if (claimed != 1) {
            return null;
        }
        CheckinAuthAttempt attempt = requireRow(attempts.lock(attemptId));
        if (!Objects.equals(account.getAuthGeneration(), attempt.getGeneration())
                || account.getArchivedAt() != null
                || !KIND_DEVICE.equals(account.getAuthType())
                || account.getProviderId() == null) {
            finishTerminal(attemptId, "CANCELLED", "SUPERSEDED", attempt.getLeaseEpoch());
            return null;
        }
        if (!now.isBefore(attempt.getExpiresAt())) {
            finishTerminal(attemptId, "EXPIRED", "DEVICE_CODE_EXPIRED", attempt.getLeaseEpoch());
            return null;
        }
        return new ClaimedPoll(
                attemptId,
                attempt.getAccountId(),
                attempt.getGeneration(),
                attempt.getBaseCredentialVersion(),
                account.getProviderId(),
                attempt.getDeviceCodeCipher(),
                attempt.getLeaseEpoch(),
                attempt.getPollIntervalSeconds() == null ? 5 : Math.max(1, attempt.getPollIntervalSeconds()));
    }

    private void pollAttempt(long attemptId) {
        ClaimedPoll claimed = tx.execute(status -> claimPoll(attemptId));
        if (claimed == null) {
            return;
        }
        PollOutcome outcome;
        try {
            String deviceCode = open(claimed.attemptId(), "device_code_cipher", claimed.deviceCodeCipher());
            if (deviceCode == null) {
                tx.execute(status -> {
                    finishTerminal(claimed.attemptId(), "FAILED", "CREDENTIAL_UNAVAILABLE", claimed.leaseEpoch());
                    return null;
                });
                return;
            }
            ResolvedAdapter resolved = resolve(claimed.providerId());
            outcome = resolved.adapter().poll(resolved.context(), deviceCode, POLL_TIMEOUT);
        } catch (CheckinHttpTransport.Failure ex) {
            outcome = new PollOutcome(PollStatus.TRANSPORT_ERROR, null, null, sanitize(ex.getMessage()));
        } catch (RuntimeException ex) {
            // A driver failure (disabled provider, vault outage) is transient: release the lease and retry later
            // instead of failing the attempt.
            log.warn(
                    "Device flow poll driver error code=DEVICE_FLOW_POLL_DRIVER type={}",
                    ex.getClass().getSimpleName());
            final long backoff = Math.min(claimed.intervalSeconds() * 2, MAX_TRANSPORT_BACKOFF_SECONDS);
            tx.execute(status -> {
                jdbc.update(
                        "UPDATE checkin_auth_attempt SET next_poll_at=?, poll_interval_seconds=?, lease_owner=NULL, "
                                + "lease_until=NULL WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='PENDING' "
                                + "AND lease_epoch=?",
                        dbNow().plusSeconds(backoff),
                        backoff,
                        claimed.attemptId(),
                        claimed.leaseEpoch());
                return null;
            });
            return;
        }
        final PollOutcome result = outcome;
        tx.execute(status -> {
            applyPollOutcome(claimed, result);
            return null;
        });
        exchangeAttempt(claimed.attemptId());
    }

    private void applyPollOutcome(ClaimedPoll claimed, PollOutcome outcome) {
        CheckinAccount brief = requireRow(accountRow(claimed.accountId()));
        requireRow(sites.lock(brief.getSiteId()));
        CheckinAccount account = requireRow(accounts.lock(claimed.accountId()));
        CheckinAuthAttempt attempt = requireRow(attempts.lock(claimed.attemptId()));
        if (!"PENDING".equals(attempt.getState())
                || !Objects.equals(attempt.getLeaseEpoch(), claimed.leaseEpoch())
                || !Objects.equals(attempt.getGeneration(), claimed.generation())) {
            return;
        }
        LocalDateTime now = dbNow();
        boolean attemptLive = now.isBefore(attempt.getExpiresAt());
        switch (outcome.status()) {
            case PENDING -> {
                if (!attemptLive) {
                    finishTerminal(claimed.attemptId(), "EXPIRED", "DEVICE_CODE_EXPIRED", claimed.leaseEpoch());
                    return;
                }
                requireOne(jdbc.update(
                        "UPDATE checkin_auth_attempt SET next_poll_at=?, lease_owner=NULL, lease_until=NULL "
                                + "WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='PENDING' AND lease_epoch=? "
                                + "AND lease_until>?",
                        now.plusSeconds(claimed.intervalSeconds()),
                        claimed.attemptId(),
                        claimed.leaseEpoch(),
                        now));
            }
            case SLOW_DOWN -> {
                long next = Math.min(
                        Math.max(
                                claimed.intervalSeconds() + SLOW_DOWN_STEP_SECONDS,
                                outcome.intervalSeconds() == null ? 0 : outcome.intervalSeconds()),
                        3_600L);
                requireOne(jdbc.update(
                        "UPDATE checkin_auth_attempt SET poll_interval_seconds=?, next_poll_at=?, "
                                + "lease_owner=NULL, lease_until=NULL WHERE id=? AND kind='" + KIND_DEVICE
                                + "' AND state='PENDING' AND lease_epoch=? AND lease_until>?",
                        next,
                        now.plusSeconds(next),
                        claimed.attemptId(),
                        claimed.leaseEpoch(),
                        now));
            }
            case ACCESS_DENIED -> finishTerminal(claimed.attemptId(), "DENIED", "ACCESS_DENIED", claimed.leaseEpoch());
            case EXPIRED_TOKEN ->
                finishTerminal(claimed.attemptId(), "EXPIRED", "DEVICE_CODE_EXPIRED", claimed.leaseEpoch());
            case TRANSPORT_ERROR -> {
                if (!attemptLive) {
                    finishTerminal(claimed.attemptId(), "EXPIRED", "DEVICE_CODE_EXPIRED", claimed.leaseEpoch());
                    return;
                }
                long backoff = Math.min(claimed.intervalSeconds() * 2, MAX_TRANSPORT_BACKOFF_SECONDS);
                requireOne(jdbc.update(
                        "UPDATE checkin_auth_attempt SET next_poll_at=?, poll_interval_seconds=?, lease_owner=NULL, "
                                + "lease_until=NULL WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='PENDING' "
                                + "AND lease_epoch=? AND lease_until>?",
                        now.plusSeconds(backoff),
                        backoff,
                        claimed.attemptId(),
                        claimed.leaseEpoch(),
                        now));
            }
            case GRANTED -> {
                ProviderGrant grant = outcome.grant();
                if (!attemptLive || !Objects.equals(account.getCredentialVersion(), claimed.baseCredentialVersion())) {
                    finishTerminal(claimed.attemptId(), "CANCELLED", "STALE_CREDENTIALS", claimed.leaseEpoch());
                    return;
                }
                if (grant.expiresInSeconds() != null && grant.expiresInSeconds() <= 0) {
                    finishTerminal(claimed.attemptId(), "FAILED", "INVALID_PROVIDER_GRANT", claimed.leaseEpoch());
                    return;
                }
                long nextVersion = Math.incrementExact(claimed.baseCredentialVersion());
                LocalDateTime tokenExpires =
                        grant.expiresInSeconds() == null ? null : now.plusSeconds(grant.expiresInSeconds());
                String accessCipher =
                        seal(claimed.accountId(), "access_token_cipher", nextVersion, grant.accessToken());
                String refreshCipher = grant.refreshToken() == null
                        ? null
                        : seal(claimed.accountId(), "refresh_token_cipher", nextVersion, grant.refreshToken());
                CheckinSite site = requireRow(sites.selectById(account.getSiteId()));
                CheckinProvider provider = requireRow(providers.selectById(claimed.providerId()));
                long workflowId = site.getPublishedWorkflowId() == null ? 0L : site.getPublishedWorkflowId();
                String candidate = candidateJson(
                        accessCipher,
                        refreshCipher,
                        tokenExpires,
                        grant.expiresInSeconds(),
                        claimed.generation(),
                        claimed.baseCredentialVersion(),
                        account.getVersion(),
                        account.getSessionGeneration(),
                        account.getRefreshEpoch(),
                        site.getVersion(),
                        workflowId,
                        provider.getVersion(),
                        false);
                String candidateCipher = seal(claimed.attemptId(), "candidate_credentials_cipher", 1, candidate);
                requireOne(jdbc.update(
                        "UPDATE checkin_auth_attempt SET state='EXCHANGING', failure_code=NULL, "
                                + "device_code_cipher=NULL, user_code_cipher=NULL, candidate_credentials_cipher=?, "
                                + "expires_at=?, next_poll_at=NULL, lease_owner=NULL, lease_until=NULL "
                                + "WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='PENDING' "
                                + "AND generation=? AND lease_epoch=? AND lease_owner=? AND lease_until>?",
                        candidateCipher,
                        now.plusSeconds(EXCHANGE_CANDIDATE_TTL_SECONDS),
                        claimed.attemptId(),
                        claimed.generation(),
                        claimed.leaseEpoch(),
                        NODE,
                        now));
                recordAudit(
                        "SYSTEM",
                        0L,
                        "AUTH_ATTEMPT",
                        claimed.attemptId(),
                        "PROVIDER_GRANT_STAGED",
                        null,
                        Map.of(
                                "accountId",
                                Long.toString(claimed.accountId()),
                                "baseCredentialVersion",
                                Long.toString(claimed.baseCredentialVersion())));
            }
            default -> log.warn("Unknown poll outcome code=DEVICE_FLOW_POLL_UNKNOWN");
        }
    }

    private void finishTerminal(long attemptId, String state, String failureCode, long leaseEpoch) {
        jdbc.update(
                "UPDATE checkin_auth_attempt SET state=?, failure_code=?, device_code_cipher=NULL, "
                        + "user_code_cipher=NULL, candidate_credentials_cipher=NULL, verification_uri=NULL, "
                        + "next_poll_at=NULL, lease_owner=NULL, lease_until=NULL "
                        + "WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='PENDING' AND lease_epoch=?",
                state,
                failureCode,
                attemptId,
                leaseEpoch);
        CheckinAuthAttempt attempt = attemptRow(attemptId);
        if (attempt != null) settleReceipts(attempt.getAccountId(), dbNow());
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void startWorker() {
        if (worker != null || draining) return;
        worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "checkin-device-flow-worker");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(this::sweep, 0, WORKER_SCAN_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    synchronized void stopWorker() {
        draining = true;
        if (worker == null) return;
        worker.shutdownNow();
        try {
            if (!worker.awaitTermination(30, TimeUnit.SECONDS)) {
                log.warn("Device flow worker did not stop within the shutdown budget");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void sweep() {
        try {
            if (!plugins.isEnabled(CheckinPlugin.ID)) {
                return;
            }
            LocalDateTime now = dbNow();
            List<Long> dueAttempts = jdbc.queryForList(
                    "SELECT id FROM checkin_auth_attempt WHERE kind='" + KIND_DEVICE + "' AND state='PENDING' "
                            + "AND next_poll_at<=? ORDER BY next_poll_at LIMIT ?",
                    Long.class,
                    now,
                    WORKER_BATCH);
            for (Long attemptId : dueAttempts) {
                try {
                    pollAttempt(attemptId);
                } catch (RuntimeException ex) {
                    log.warn(
                            "Device flow poll failed code=DEVICE_FLOW_POLL_ERROR target={} type={}",
                            attemptId,
                            ex.getClass().getSimpleName());
                }
            }
            List<Long> exchanging = jdbc.queryForList(
                    "SELECT id FROM checkin_auth_attempt WHERE state='EXCHANGING' "
                            + "AND (expires_at<=? OR lease_until IS NULL OR lease_until<=?) ORDER BY expires_at,id LIMIT ?",
                    Long.class,
                    now,
                    now,
                    WORKER_BATCH);
            for (Long attemptId : exchanging) {
                try {
                    exchangeAttempt(attemptId);
                } catch (RuntimeException ex) {
                    log.warn(
                            "Device flow exchange failed code=DEVICE_FLOW_EXCHANGE_ERROR target={} type={}",
                            attemptId,
                            ex.getClass().getSimpleName());
                }
            }
            List<Long> staleStaged = jdbc.queryForList(
                    "SELECT id FROM checkin_auth_attempt WHERE kind='" + KIND_DEVICE + "' AND state='CREATED' "
                            + "AND expires_at<=? ORDER BY expires_at LIMIT ?",
                    Long.class,
                    now,
                    WORKER_BATCH);
            for (Long attemptId : staleStaged) {
                try {
                    expireStaged(attemptId);
                } catch (RuntimeException ex) {
                    log.warn(
                            "Device flow staged sweep failed code=DEVICE_FLOW_STAGED_SWEEP_ERROR target={} type={}",
                            attemptId,
                            ex.getClass().getSimpleName());
                }
            }
            List<Long> dueAccounts = jdbc.queryForList(
                    "SELECT id FROM checkin_account WHERE auth_type='" + KIND_DEVICE + "' AND archived_at IS NULL "
                            + "AND enabled=TRUE AND refresh_token_cipher IS NOT NULL AND next_refresh_at IS NOT NULL "
                            + "AND next_refresh_at<=? AND (session_health IS NULL OR session_health<>'AUTH_REQUIRED') "
                            + "ORDER BY next_refresh_at LIMIT ?",
                    Long.class,
                    now,
                    WORKER_BATCH);
            for (Long accountId : dueAccounts) {
                try {
                    sweepRefresh(accountId);
                } catch (RuntimeException ex) {
                    log.warn(
                            "Device flow refresh failed code=DEVICE_FLOW_REFRESH_ERROR target={} type={}",
                            accountId,
                            ex.getClass().getSimpleName());
                }
            }
        } catch (RuntimeException ex) {
            // Only the outermost sweep boundary may log the throwable; nothing above it can carry provider text.
            log.warn("Device flow sweep failed code=DEVICE_FLOW_SWEEP_ERROR", ex);
        }
    }

    /** Crash residue: a staged attempt that never reached its provider begin within the stage window. */
    private void expireStaged(long attemptId) {
        tx.execute(status -> {
            CheckinAuthAttempt attempt = requireRow(attempts.lock(attemptId));
            if (KIND_DEVICE.equals(attempt.getKind()) && "CREATED".equals(attempt.getState())) {
                requireOne(jdbc.update(
                        "UPDATE checkin_auth_attempt SET state='EXPIRED', failure_code='STAGE_WINDOW_ELAPSED' "
                                + "WHERE id=? AND kind='" + KIND_DEVICE + "' AND state='CREATED' AND lease_epoch=?",
                        attemptId,
                        attempt.getLeaseEpoch()));
                settleReceipts(attempt.getAccountId(), dbNow());
            }
            return null;
        });
    }

    private void sweepRefresh(long accountId) {
        RefreshClaim claim = tx.execute(status -> claimRefresh(accountId, null, null, null, true));
        if (claim.claimed() == null) {
            return;
        }
        applyRefresh(claim.claimed(), null, null, false);
    }

    private void exchangeAttempt(long attemptId) {
        ExchangeClaim claim = tx.execute(status -> claimExchange(attemptId));
        if (claim == null) return;
        String subject = null;
        String failure = null;
        try {
            String access = open(
                    claim.accountId(), "access_token_cipher", claim.candidate().accessTokenCipher());
            if (access == null) throw new CheckinHttpTransport.Failure("CREDENTIAL_UNAVAILABLE");
            List<CheckinSiteSessionAdapter> adapters = siteSessionAdapters
                    .orderedStream()
                    .filter(adapter ->
                            Objects.equals(adapter.type(), claim.account().getSiteAdapterType())
                                    && adapter.supportsProvider(claim.provider().getAdapterType()))
                    .limit(2)
                    .toList();
            if (adapters.size() != 1) throw new CheckinHttpTransport.Failure("TARGET_BRIDGE_UNAVAILABLE");
            subject = adapters.getFirst()
                    .verifySubject(
                            claim.site(),
                            claim.account(),
                            claim.provider(),
                            access,
                            claim.route(),
                            () -> assertExchangeCurrent(claim),
                            Duration.ofSeconds(10));
            if (subject == null
                    || subject.isBlank()
                    || subject.length() > 512
                    || !Objects.equals(subject, claim.account().getExpectedSubject())) {
                failure = "SUBJECT_MISMATCH";
            }
        } catch (CheckinHttpTransport.Failure ex) {
            failure = sanitize(ex.getMessage());
            quarantineTransportFailure(claim, failure);
        } catch (RuntimeException ex) {
            log.warn(
                    "Check-in target identity probe failed type={}",
                    ex.getClass().getSimpleName());
            failure = "TARGET_IDENTITY_UNVERIFIED";
        }
        final String verified = subject;
        final String failed = failure;
        tx.execute(status -> {
            finishExchange(claim, verified, failed);
            return null;
        });
    }

    /** D2 remote fence: while a network step runs, this node must still own the exchange and the account snapshot. */
    private void assertExchangeCurrent(ExchangeClaim claim) {
        Map<String, Object> attemptLive = jdbc.queryForMap(
                "SELECT lease_owner,lease_epoch FROM checkin_auth_attempt WHERE id=? AND state='EXCHANGING'",
                claim.attemptId());
        Map<String, Object> accountLive =
                jdbc.queryForMap("SELECT version,auth_generation FROM checkin_account WHERE id=?", claim.accountId());
        if (!NODE.equals(attemptLive.get("lease_owner"))
                || !Objects.equals(((Number) attemptLive.get("lease_epoch")).longValue(), claim.leaseEpoch())
                || !Objects.equals(
                        ((Number) accountLive.get("version")).intValue(),
                        claim.account().getVersion())
                || !Objects.equals(((Number) accountLive.get("auth_generation")).longValue(), claim.generation())) {
            throw new CheckinHttpTransport.Failure("EXCHANGE_ATTEMPT_STALE");
        }
    }

    /** A transport-class failure through a pooled route makes the node suspect: isolate it (D3). */
    private void quarantineTransportFailure(ExchangeClaim claim, String failure) {
        if (claim.route().isDirect() || !TRANSPORT_FAILURE_CODES.contains(failure)) return;
        try {
            proxies.quarantine(claim.route());
            JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.quarantine", "reason", "exchange"));
        } catch (RuntimeException ex) {
            log.warn(
                    "Check-in exchange quarantine failed type={}", ex.getClass().getSimpleName());
        }
    }

    /** In-transaction route currency: the AUTH lease must still be ACTIVE on the frozen route (D3). */
    private boolean routeCurrent(ExchangeClaim claim) {
        try {
            proxies.fence(claim.route(), false);
            return true;
        } catch (CheckinProxyService.ProxyUnavailable invalidRoute) {
            return false;
        }
    }

    private ExchangeClaim claimExchange(long attemptId) {
        CheckinAuthAttempt attemptHint = requireRow(attemptRow(attemptId));
        CheckinAccount accountHint = requireRow(accountRow(attemptHint.getAccountId()));
        CheckinSite site = requireRow(sites.lock(accountHint.getSiteId()));
        CheckinAccount account = requireRow(accounts.lock(accountHint.getId()));
        CheckinAuthAttempt attempt = requireRow(attempts.lock(attemptId));
        LocalDateTime now = dbNow();
        if (!"EXCHANGING".equals(attempt.getState())) return null;
        CandidateGrant candidate;
        try {
            candidate = parseCandidate(attempt.getCandidateCredentialsCipher(), attemptId);
        } catch (RuntimeException ex) {
            finishExchangeFailure(attempt, account, now, "CANDIDATE_INVALID", "FAILED");
            return null;
        }
        CheckinProvider provider = requireRow(providers.selectById(account.getProviderId()));
        Integer lockedProviderVersion = jdbc.queryForObject(
                "SELECT version FROM checkin_provider WHERE id=? FOR UPDATE", Integer.class, account.getProviderId());
        if (!Objects.equals(lockedProviderVersion, provider.getVersion())) {
            finishExchangeFailure(attempt, account, now, "STALE_PROVIDER", "CANCELLED");
            return null;
        }
        if (candidate.tokenExpiresAt() != null && !now.isBefore(candidate.tokenExpiresAt())) {
            finishExchangeFailure(attempt, account, now, "TOKEN_EXPIRED", "EXPIRED");
            return null;
        }
        if (attempt.getExpiresAt() == null || !now.isBefore(attempt.getExpiresAt())) {
            finishExchangeFailure(attempt, account, now, "CANDIDATE_EXPIRED", "EXPIRED");
            return null;
        }
        if (!plugins.isEnabled(CheckinPlugin.ID)
                || account.getArchivedAt() != null
                || site.getArchivedAt() != null
                || !Boolean.TRUE.equals(account.getEnabled())
                || !Boolean.TRUE.equals(site.getEnabled())
                || !KIND_DEVICE.equals(account.getAuthType())
                || !Objects.equals(account.getAuthGeneration(), candidate.generation())
                || !Objects.equals(attempt.getGeneration(), candidate.generation())
                || !Objects.equals(account.getCredentialVersion(), candidate.baseCredentialVersion())
                || !Objects.equals(account.getVersion(), candidate.accountVersion())
                || !Objects.equals(account.getSessionGeneration(), candidate.sessionGeneration())
                || !Objects.equals(account.getRefreshEpoch(), candidate.refreshEpoch())
                || !Objects.equals(site.getVersion(), candidate.siteVersion())
                || !Objects.equals(site.getPublishedWorkflowId(), candidate.workflowId())
                || !Boolean.TRUE.equals(provider.getEnabled())
                || !Objects.equals(provider.getVersion(), candidate.providerVersion())) {
            finishExchangeFailure(attempt, account, now, "STALE_CREDENTIALS", "CANCELLED");
            return null;
        }
        int claimed = jdbc.update(
                "UPDATE checkin_auth_attempt SET lease_owner=?,lease_epoch=lease_epoch+1,lease_until=? "
                        + "WHERE id=? AND state='EXCHANGING' AND generation=? AND expires_at>? "
                        + "AND (lease_until IS NULL OR lease_until<=?)",
                NODE,
                now.plusSeconds(EXCHANGE_LEASE_SECONDS),
                attemptId,
                candidate.generation(),
                now,
                now);
        if (claimed != 1) return null;
        CheckinAuthAttempt leased = requireRow(attemptRow(attemptId));
        boolean pooled = Boolean.TRUE.equals(account.getUseProxyPool());
        ProxyRoute route = ProxyRoute.direct();
        if (pooled) {
            if (!proxies.available(account.getProxyGroupId())) {
                // Pool exhaustion keeps the encrypted candidate (the device code was single-use);
                // the attempt lease becomes a bounded backoff and the hard bound stays expires_at.
                requireOne(jdbc.update(
                        "UPDATE checkin_auth_attempt SET lease_until=? WHERE id=? AND lease_epoch=? AND lease_owner=?",
                        now.plusSeconds(EXCHANGE_POOL_RETRY_SECONDS),
                        attemptId,
                        leased.getLeaseEpoch(),
                        NODE));
                JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.unavailable", "kind", "pool"));
                return null;
            }
            try {
                route = proxies.acquire(
                        account.getId(), account.getProxyGroupId(), null, attemptId, account.getSessionGeneration());
            } catch (CheckinProxyService.ProxyUnavailable invalidRoute) {
                JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.unavailable", "kind", "gate"));
                finishExchangeFailure(attempt, account, now, "PROXY_ROUTE_INVALID", "CANCELLED");
                return null;
            }
            JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.acquire", "route", "pool"));
        }
        return new ExchangeClaim(
                attemptId,
                account.getId(),
                provider.getId(),
                candidate.generation(),
                candidate.baseCredentialVersion(),
                candidate.refreshEpoch(),
                leased.getLeaseEpoch(),
                site,
                account,
                provider,
                candidate,
                route,
                pooled);
    }

    private void finishExchange(ExchangeClaim claim, String subject, String failure) {
        CheckinAuthAttempt hint = requireRow(attemptRow(claim.attemptId()));
        CheckinAccount accountHint = requireRow(accountRow(claim.accountId()));
        CheckinSite site = requireRow(sites.lock(accountHint.getSiteId()));
        CheckinAccount account = requireRow(accounts.lock(claim.accountId()));
        CheckinAuthAttempt attempt = requireRow(attempts.lock(claim.attemptId()));
        LocalDateTime now = dbNow();
        if (!"EXCHANGING".equals(attempt.getState())
                || !Objects.equals(attempt.getLeaseOwner(), NODE)
                || !Objects.equals(attempt.getLeaseEpoch(), claim.leaseEpoch())
                || attempt.getLeaseUntil() == null
                || !now.isBefore(attempt.getLeaseUntil())) return;
        CandidateGrant candidate = claim.candidate();
        CheckinProvider provider = requireRow(providers.selectById(claim.providerId()));
        Integer lockedProviderVersion = jdbc.queryForObject(
                "SELECT version FROM checkin_provider WHERE id=? FOR UPDATE", Integer.class, claim.providerId());
        boolean current = plugins.isEnabled(CheckinPlugin.ID)
                && (candidate.tokenExpiresAt() == null || now.isBefore(candidate.tokenExpiresAt()))
                && Objects.equals(lockedProviderVersion, provider.getVersion())
                && attempt.getExpiresAt() != null
                && now.isBefore(attempt.getExpiresAt())
                && Objects.equals(attempt.getGeneration(), candidate.generation())
                && Objects.equals(account.getAuthGeneration(), candidate.generation())
                && Objects.equals(account.getCredentialVersion(), candidate.baseCredentialVersion())
                && Objects.equals(account.getVersion(), candidate.accountVersion())
                && Objects.equals(account.getSessionGeneration(), candidate.sessionGeneration())
                && Objects.equals(account.getRefreshEpoch(), candidate.refreshEpoch())
                && Objects.equals(site.getVersion(), candidate.siteVersion())
                && Objects.equals(site.getPublishedWorkflowId(), candidate.workflowId())
                && Objects.equals(provider.getVersion(), candidate.providerVersion())
                && Boolean.TRUE.equals(provider.getEnabled())
                && Boolean.TRUE.equals(site.getEnabled())
                && account.getArchivedAt() == null
                && site.getArchivedAt() == null
                && Boolean.TRUE.equals(account.getEnabled());
        if (!current) {
            finishExchangeFailure(attempt, account, now, "STALE_CREDENTIALS", "CANCELLED");
            return;
        }
        if (claim.pooled() && !routeCurrent(claim)) {
            finishExchangeFailure(attempt, account, now, "PROXY_ROUTE_INVALID", "CANCELLED");
            return;
        }
        if (failure != null || subject == null || !Objects.equals(subject, account.getExpectedSubject())) {
            String code = failure == null ? "SUBJECT_MISMATCH" : failure;
            finishExchangeFailure(attempt, account, now, code, "FAILED");
            return;
        }
        long nextVersion = Math.incrementExact(candidate.baseCredentialVersion());
        LocalDateTime nextRefresh = candidate.refreshTokenCipher() == null
                ? null
                : nextRefreshAt(candidate.tokenExpiresAt(), candidate.expiresInSeconds());
        int activated = jdbc.update(
                "UPDATE checkin_account SET access_token_cipher=?,refresh_token_cipher=?,"
                        + "token_expires_at=?,credential_version=?,version=version+1,session_generation=session_generation+1,"
                        + "auth_generation=?,refresh_epoch=refresh_epoch+1,refresh_owner=NULL,refresh_lease_until=NULL,"
                        + "next_refresh_at=?,session_health='VALID',last_verified_at=?,update_time=?,update_by=? "
                        + "WHERE id=? AND archived_at IS NULL AND auth_generation=? AND credential_version=? "
                        + "AND version=? AND session_generation=? AND refresh_epoch=?",
                candidate.accessTokenCipher(),
                candidate.refreshTokenCipher(),
                candidate.tokenExpiresAt(),
                nextVersion,
                candidate.generation(),
                nextRefresh,
                now,
                now,
                attempt.getRequestedBy(),
                claim.accountId(),
                candidate.generation(),
                candidate.baseCredentialVersion(),
                candidate.accountVersion(),
                candidate.sessionGeneration(),
                candidate.refreshEpoch());
        requireOne(activated);
        requireOne(jdbc.update(
                "UPDATE checkin_auth_attempt SET state='VERIFIED',failure_code=NULL,"
                        + "candidate_credentials_cipher=NULL,lease_owner=NULL,lease_until=NULL "
                        + "WHERE id=? AND state='EXCHANGING' AND generation=? AND lease_epoch=? AND lease_owner=?",
                claim.attemptId(),
                candidate.generation(),
                claim.leaseEpoch(),
                NODE));
        if (claim.pooled()) {
            // The account CAS above installs session_generation+1; the AUTH lease is promoted to the
            // session lease atomically inside this same transaction (lead ruling, 2026-11-20).
            proxies.promoteAuth(claim.route(), candidate.sessionGeneration() + 1);
            JobMetrics.committed(() -> JobMetrics.increment("checkin.proxy.promote", "kind", "exchange"));
        }
        recordAudit(
                attempt.getRequestedBy() == null || attempt.getRequestedBy() == 0 ? "SYSTEM" : "ADMIN",
                attempt.getRequestedBy() == null ? 0 : attempt.getRequestedBy(),
                "ACCOUNT",
                claim.accountId(),
                candidate.refresh() ? "TOKEN_REFRESH_VERIFIED" : "DEVICE_FLOW_VERIFIED",
                null,
                Map.of(
                        "attemptId",
                        Long.toString(claim.attemptId()),
                        "credentialVersion",
                        Long.toString(nextVersion),
                        "subjectVerified",
                        "true"));
        insertAuthorizationOutbox(site, account, attempt.getRequestedBy(), claim.attemptId(), nextVersion, now);
        settleReceipts(claim.accountId(), now);
    }

    private void finishExchangeFailure(
            CheckinAuthAttempt attempt,
            CheckinAccount account,
            LocalDateTime now,
            String reason,
            String terminalState) {
        int updated = jdbc.update(
                "UPDATE checkin_auth_attempt SET state=?,failure_code=?,"
                        + "candidate_credentials_cipher=NULL,lease_owner=NULL,lease_until=NULL "
                        + "WHERE id=? AND state='EXCHANGING' AND generation=?",
                terminalState,
                sanitize(reason),
                attempt.getId(),
                attempt.getGeneration());
        if (updated == 1) {
            if ("TOKEN_REFRESH".equals(attempt.getKind())) {
                jdbc.update(
                        "UPDATE checkin_account SET next_refresh_at=?,update_time=? WHERE id=? "
                                + "AND auth_generation=? AND credential_version=? AND refresh_epoch=?",
                        now.plusSeconds(REFRESH_RETRY_BACKOFF_SECONDS),
                        now,
                        account.getId(),
                        attempt.getGeneration(),
                        attempt.getBaseCredentialVersion(),
                        account.getRefreshEpoch());
            }
            recordAudit(
                    "SYSTEM",
                    0L,
                    "AUTH_ATTEMPT",
                    attempt.getId(),
                    "TARGET_SESSION_VERIFICATION_FAILED",
                    null,
                    Map.of("accountId", Long.toString(account.getId()), "reason", sanitize(reason)));
            settleReceipts(account.getId(), now);
        }
    }

    private void insertAuthorizationOutbox(
            CheckinSite site,
            CheckinAccount account,
            Long userId,
            long attemptId,
            long credentialVersion,
            LocalDateTime now) {
        JobOutbox event = new JobOutbox();
        event.setEventId(UUID.randomUUID().toString());
        event.setAggregateType("CHECKIN_ACCOUNT");
        event.setAggregateId(account.getId());
        event.setEventType(AUTHORIZATION_VERIFIED_EVENT);
        event.setOccurredAt(now);
        ZoneId zone = ZoneId.of(site.getBusinessTimezone());
        java.time.ZonedDateTime local = now.toInstant(ZoneOffset.UTC).atZone(zone);
        LocalDate businessDate = local.toLocalTime().isBefore(LocalTime.parse(site.getDayResetAt()))
                ? local.toLocalDate().minusDays(1)
                : local.toLocalDate();
        String subject = account.getExpectedSubject() == null ? "" : account.getExpectedSubject();
        event.setPayloadJson(JSON.writeValueAsString(Map.ofEntries(
                Map.entry("siteId", Long.toString(site.getId())),
                Map.entry("accountId", Long.toString(account.getId())),
                Map.entry("businessDate", businessDate.toString()),
                Map.entry("subject", subject),
                Map.entry("siteLabel", site.getName()),
                Map.entry("accountLabel", account.getLabel()),
                Map.entry("userId", Long.toString(userId == null ? 0 : userId)),
                Map.entry("result", "VERIFIED"),
                Map.entry("occurredAt", now.toString()),
                Map.entry("credentialVersion", Long.toString(credentialVersion)),
                Map.entry("detailUrl", "/admin/plugin/checkin/accounts/" + account.getId()))));
        event.setState("PENDING");
        event.setNextAttemptAt(now);
        event.setAttemptCount(0);
        event.setVersion(1);
        event.setCreateBy(0L);
        event.setUpdateBy(0L);
        requireInsert(outbox.insert(event), event.getId());
    }

    /** Requester-scoped view; callers must verify the requester identity before building it. */
    private AttemptView view(CheckinAuthAttempt attempt) {
        CheckinAccount account = accountRow(attempt.getAccountId());
        String providerId =
                account == null || account.getProviderId() == null ? null : Long.toString(account.getProviderId());
        String state = attempt.getState();
        boolean currentGeneration =
                account != null && Objects.equals(account.getAuthGeneration(), attempt.getGeneration());
        boolean expired = attempt.getExpiresAt() != null && !dbNow().isBefore(attempt.getExpiresAt());
        if (KIND_DEVICE.equals(attempt.getKind()) && POLLING_STATES.contains(state) && expired) {
            state = "EXPIRED";
        }
        Verification verification = KIND_DEVICE.equals(attempt.getKind())
                        && "PENDING".equals(attempt.getState())
                        && !expired
                        && currentGeneration
                ? verificationOf(attempt)
                : null;
        return new AttemptView(
                Long.toString(attempt.getId()),
                Long.toString(attempt.getAccountId()),
                attempt.getKind(),
                state,
                offset(attempt.getExpiresAt()),
                attempt.getFailureCode(),
                providerId,
                verification);
    }

    private Verification verificationOf(CheckinAuthAttempt attempt) {
        String userCode = open(attempt.getId(), "user_code_cipher", attempt.getUserCodeCipher());
        String complete = null;
        String candidate =
                open(attempt.getId(), "candidate_credentials_cipher", attempt.getCandidateCredentialsCipher());
        if (candidate != null) {
            try {
                JsonNode node = JSON.readTree(candidate);
                if (node.isObject() && node.hasNonNull("verificationUriComplete")) {
                    complete = node.path("verificationUriComplete").asString();
                }
            } catch (RuntimeException ex) {
                complete = null;
            }
        }
        return new Verification(
                userCode,
                attempt.getVerificationUri(),
                complete,
                attempt.getPollIntervalSeconds() == null
                        ? null
                        : attempt.getPollIntervalSeconds().longValue(),
                offset(attempt.getExpiresAt()));
    }

    private void validateAuthorization(DeviceAuthorization authorization, CheckinProvider provider) {
        Set<String> origins = new LinkedHashSet<>();
        if (provider.getIssuer() != null && !provider.getIssuer().isBlank()) {
            try {
                origins.add(CheckinAuthPolicy.originOf(CheckinAuthPolicy.httpsUri(provider.getIssuer())));
            } catch (RuntimeException ex) {
                // A malformed issuer does not widen the origin set; the endpoints still constrain it.
            }
        }
        origins.add(CheckinAuthPolicy.originOf(URI.create(provider.getDeviceEndpoint())));
        origins.add(CheckinAuthPolicy.originOf(URI.create(provider.getTokenEndpoint())));
        CheckinAuthPolicy.verificationUri(authorization.verificationUri().toString(), origins);
        if (authorization.verificationUriComplete() != null) {
            CheckinAuthPolicy.verificationUri(
                    authorization.verificationUriComplete().toString(), origins);
        }
    }

    private ResolvedAdapter resolve(long providerId) {
        CheckinProvider provider = requireRow(providers.selectById(providerId));
        if (!Boolean.TRUE.equals(provider.getEnabled())) {
            throw BusinessException.of("Provider is disabled");
        }
        List<CheckinDeviceProviderAdapter> matches = deviceFlowAdapters
                .orderedStream()
                .filter(impl -> Objects.equals(provider.getAdapterType(), impl.type()))
                .limit(2)
                .toList();
        if (matches.size() != 1) {
            throw BusinessException.of("Device flow transport unavailable");
        }
        String secret = provider.getClientSecretCipher() == null
                ? null
                : open(providerId, "client_secret_cipher", provider.getClientSecretCipher());
        DeviceProviderContext context = new DeviceProviderContext(
                provider.getAdapterType(),
                provider.getClientId(),
                secret,
                URI.create(provider.getDeviceEndpoint()),
                URI.create(provider.getTokenEndpoint()),
                provider.getRevokeEndpoint() == null ? null : URI.create(provider.getRevokeEndpoint()),
                scopes(provider));
        return new ResolvedAdapter(provider, matches.getFirst(), context);
    }

    private static List<String> scopes(CheckinProvider provider) {
        if (provider.getScopesJson() == null || provider.getScopesJson().isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = JSON.readTree(provider.getScopesJson());
            if (!node.isArray()) {
                return List.of();
            }
            List<String> scopes = new ArrayList<>();
            for (JsonNode entry : node) {
                if (entry.isString()
                        && !entry.asString().isBlank()
                        && entry.asString().length() <= 256
                        && scopes.size() < 16) {
                    scopes.add(entry.asString());
                }
            }
            return List.copyOf(scopes);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private String seal(long ownerId, String field, long secretRevision, String plaintext) {
        try {
            String cipher = vault.seal(CheckinPlugin.ID, ownerId, field, secretRevision, plaintext);
            if (cipher != null && !cipher.isBlank() && !cipher.equals(plaintext)) {
                return cipher;
            }
        } catch (RuntimeException ex) {
            // The vault exception could contain sensitive input. Do not attach it to the public failure.
        }
        throw BusinessException.of("Credential vault unavailable");
    }

    private String open(long ownerId, String field, String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        try {
            return vault.open(CheckinPlugin.ID, ownerId, field, stored);
        } catch (RuntimeException ex) {
            // Design 15.2: a missing key or verification failure only shows as credential unavailable.
            return null;
        }
    }

    private static String completeJson(URI complete) {
        ObjectNode root = JSON.createObjectNode();
        root.put("verificationUriComplete", complete.toString());
        return JSON.writeValueAsString(root);
    }

    /** JDBC writes must be followed by uncached reads, including within the same transaction. */
    private CheckinAuthAttempt attemptRow(long id) {
        List<CheckinAuthAttempt> rows = jdbc.query(
                "SELECT * FROM checkin_auth_attempt WHERE id=?",
                BeanPropertyRowMapper.newInstance(CheckinAuthAttempt.class),
                id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private CheckinAccount accountRow(long id) {
        List<CheckinAccount> rows = jdbc.query(
                "SELECT * FROM checkin_account WHERE id=?",
                BeanPropertyRowMapper.newInstance(CheckinAccount.class),
                id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private JobCommandReceipt findReceipt(String commandKind, long accountId, String requestId) {
        List<JobCommandReceipt> found = jdbc.query(
                "SELECT * FROM job_command_receipt WHERE namespace=? AND command_kind=? AND target_ref=? "
                        + "AND request_id=?",
                BeanPropertyRowMapper.newInstance(JobCommandReceipt.class),
                CheckinPlugin.ID,
                commandKind,
                Long.toString(accountId),
                requestId);
        return found.isEmpty() ? null : found.getFirst();
    }

    private void insertReceipt(
            String commandKind,
            long accountId,
            String requestId,
            String requestHash,
            Long actorId,
            long attemptId,
            LocalDateTime now) {
        JobCommandReceipt receipt = new JobCommandReceipt();
        receipt.setNamespace(CheckinPlugin.ID);
        receipt.setCommandKind(commandKind);
        receipt.setTargetRef(Long.toString(accountId));
        receipt.setRequestId(requestId);
        receipt.setRequestHash(requestHash);
        receipt.setActorId(actorId);
        receipt.setState("PENDING");
        ObjectNode payload = JSON.createObjectNode();
        payload.put("attemptId", attemptId);
        receipt.setResultJson(JSON.writeValueAsString(payload));
        receipt.setExpiresAt(null);
        receipt.setVersion(1);
        receipt.setCreateBy(actorId);
        receipt.setUpdateBy(actorId);
        requireInsert(receipts.insert(receipt), receipt.getId());
    }

    private void settleReceipts(long accountId, LocalDateTime now) {
        int days = JobPolicyRules.integer(settings.current().group("retention"), "dedupDays", 0, 3650);
        LocalDateTime expiresAt = days == 0 ? null : now.plusDays(days);
        jdbc.update(
                "UPDATE job_command_receipt r SET state='DONE', expires_at=?, version=r.version+1, update_time=? "
                        + "FROM checkin_auth_attempt a WHERE r.namespace=? AND r.state='PENDING' "
                        + "AND r.command_kind IN ('DEVICE_FLOW_START','TOKEN_REFRESH','AUTH_ATTEMPT_CANCEL') "
                        + "AND r.result_json::jsonb->>'attemptId'=a.id::text AND a.account_id=? "
                        + "AND a.state NOT IN ('CREATED','PENDING','PROVIDER_AUTHORIZED','EXCHANGING')",
                expiresAt,
                now,
                CheckinPlugin.ID,
                accountId);
    }

    private static long receiptAttemptId(JobCommandReceipt receipt) {
        try {
            JsonNode node = JSON.readTree(receipt.getResultJson());
            long attemptId = node.path("attemptId").asLong();
            if (attemptId < 1) {
                throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
            }
            return attemptId;
        } catch (RuntimeException ex) {
            throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
        }
    }

    private static String requestHash(
            String commandKind, long accountId, long actorId, String requestId, Integer expectedVersion) {
        String material = commandKind + "|" + accountId + "|" + actorId + "|" + requestId + "|"
                + (expectedVersion == null ? "" : expectedVersion);
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(material.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Receipt hashing unavailable", ex);
        }
    }

    private void recordAudit(
            String actorType,
            long actorId,
            String targetType,
            long targetId,
            String action,
            String requestId,
            Map<String, Object> changes) {
        JobAuditEvent audit = new JobAuditEvent();
        audit.setEventId(UUID.randomUUID().toString());
        audit.setActorType(actorType);
        audit.setActorId(Long.toString(actorId));
        audit.setNamespace(CheckinPlugin.ID);
        audit.setTargetType(targetType);
        audit.setTargetRef(Long.toString(targetId));
        audit.setAction(action);
        audit.setRequestId(requestId);
        audit.setChangeSummaryJson(JSON.writeValueAsString(changes));
        audit.setVersion(1);
        audit.setCreateBy(actorId);
        audit.setUpdateBy(actorId);
        requireInsert(audits.insert(audit), audit.getId());
    }

    private void requireEnabled() {
        if (!plugins.isEnabled(CheckinPlugin.ID)) {
            throw new IllegalStateException("Check-in plugin is disabled");
        }
    }

    private static void requireTransactionFree() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Device flow requires an independent transaction boundary");
        }
    }

    private static void requireVersion(Integer current, Integer expected) {
        if (expected == null || expected < 1 || !expected.equals(current)) {
            throw BusinessException.of("Version conflict, please refresh and retry");
        }
    }

    private static String requireText(String value, int limit, String field) {
        if (value == null || value.isBlank() || value.length() > limit) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }

    private static <T> T requireRow(T row) {
        if (row == null) {
            throw BusinessException.of("Target not found");
        }
        return row;
    }

    private static void requireInsert(int rows, Long id) {
        if (rows != 1 || id == null || id < 1) {
            throw new IllegalStateException("Insert failed");
        }
    }

    private static void requireOne(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("Concurrent update conflict");
        }
    }

    private static long positive(long id) {
        if (id < 1) {
            throw new IllegalArgumentException("Invalid identifier");
        }
        return id;
    }

    private static String sanitize(String code) {
        String value = code == null ? "" : code.toUpperCase(Locale.ROOT);
        return value.matches("[A-Z0-9_]{1,64}") ? value : "PROVIDER_UNAVAILABLE";
    }

    private static OffsetDateTime offset(LocalDateTime time) {
        return time == null ? null : OffsetDateTime.of(time, ZoneOffset.UTC);
    }

    private LocalDateTime dbNow() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    /** Requester-scoped view of an authorization attempt. Verification is present only while it is active. */
    public record AttemptView(
            String id,
            String accountId,
            String kind,
            String state,
            OffsetDateTime expiresAt,
            String failureCode,
            String providerId,
            Verification verification) {}

    /** Short-lived verification presentation; never contains the device code or any token. */
    public record Verification(
            String userCode,
            String verificationUri,
            String verificationUriComplete,
            Long intervalSeconds,
            OffsetDateTime expiresAt) {}

    private record StagedStart(long attemptId, long accountId, long providerId, long actorId) {}

    private record StageOutcome(StagedStart staged, AttemptView existing) {}

    private record RefreshClaim(ClaimedRefresh claimed, AttemptView existing) {}

    private record ClaimedPoll(
            long attemptId,
            long accountId,
            long generation,
            long baseCredentialVersion,
            long providerId,
            String deviceCodeCipher,
            long leaseEpoch,
            long intervalSeconds) {}

    private record ClaimedRefresh(
            long accountId,
            long providerId,
            long generation,
            long baseCredentialVersion,
            long refreshEpoch,
            String refreshTokenCipher,
            Long attemptId) {}

    private record CandidateGrant(
            String accessTokenCipher,
            String refreshTokenCipher,
            LocalDateTime tokenExpiresAt,
            Long expiresInSeconds,
            long generation,
            long baseCredentialVersion,
            int accountVersion,
            long sessionGeneration,
            long refreshEpoch,
            int siteVersion,
            long workflowId,
            int providerVersion,
            boolean refresh) {}

    private record ExchangeClaim(
            long attemptId,
            long accountId,
            long providerId,
            long generation,
            long baseCredentialVersion,
            long refreshEpoch,
            long leaseEpoch,
            CheckinSite site,
            CheckinAccount account,
            CheckinProvider provider,
            CandidateGrant candidate,
            ProxyRoute route,
            boolean pooled) {}

    private record ExchangeResult(ExchangeClaim claim, String verifiedSubject, String failureCode) {}

    private record ResolvedAdapter(
            CheckinProvider provider, CheckinDeviceProviderAdapter adapter, DeviceProviderContext context) {}
}
