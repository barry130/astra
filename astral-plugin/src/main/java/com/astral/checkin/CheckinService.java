package com.astral.checkin;

import com.astral.checkin.CheckinAuthPolicy.CookieCandidate;
import com.astral.checkin.CheckinDtos.AccountView;
import com.astral.checkin.CheckinDtos.ArchiveAccount;
import com.astral.checkin.CheckinDtos.ArchiveSite;
import com.astral.checkin.CheckinDtos.AuthAttemptView;
import com.astral.checkin.CheckinDtos.CookieEntry;
import com.astral.checkin.CheckinDtos.CookieImport;
import com.astral.checkin.CheckinDtos.CreateAccount;
import com.astral.checkin.CheckinDtos.CreateSite;
import com.astral.checkin.CheckinDtos.DeviceFlowAdmission;
import com.astral.checkin.CheckinDtos.ExecutorType;
import com.astral.checkin.CheckinDtos.PatchAccount;
import com.astral.checkin.CheckinDtos.PatchSite;
import com.astral.checkin.CheckinDtos.ProviderView;
import com.astral.checkin.CheckinDtos.SiteTemplate;
import com.astral.checkin.CheckinDtos.SiteView;
import com.astral.checkin.CheckinDtos.UpdateAccount;
import com.astral.checkin.CheckinDtos.UpdateSite;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttempt;
import com.astral.checkin.CheckinPersistence.CheckinAuthAttemptMapper;
import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinProviderMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.entity.JobResource;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobResourceMapper;
import com.astral.job.definition.JobDefinitionService;
import com.astral.plugin.api.PluginRegistry;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Check-in domain entry points for trusted callers. No controller or background consumer is registered here. */
@Service
public class CheckinService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_ORIGINS = 32;

    private final PluginRegistry plugins;
    private final CheckinSiteMapper sites;
    private final CheckinAccountMapper accounts;
    private final CheckinProviderMapper providers;
    private final CheckinAuthAttemptMapper attempts;
    private final JdbcTemplate jdbc;
    private final JobAuditEventMapper audits;
    private final JobResourceMapper resources;
    private final JobDefinitionService jobDefinitions;
    private final TransactionTemplate tx;
    private final ObjectProvider<CredentialVault> vaults;
    private final ObjectProvider<SiteSessionVerifier> verifiers;
    private final ObjectProvider<DeviceProviderCapability> deviceProviders;
    private final ObjectProvider<CheckinHttpTransport> transports;
    private final com.astral.checkin.proxy.CheckinProxyService proxies;
    private final JobOutboxMapper outbox;

    @Autowired(required = false)
    private ObjectProvider<com.astral.checkin.browser.CheckinBrowserAuthorizer> browserAuthorizers;

    @Autowired(required = false)
    private ObjectProvider<CheckinSiteSessionAdapter> siteSessionAdapters;

    CheckinService(
            PluginRegistry plugins,
            CheckinSiteMapper sites,
            CheckinAccountMapper accounts,
            CheckinProviderMapper providers,
            CheckinAuthAttemptMapper attempts,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            ObjectProvider<CredentialVault> vaults,
            ObjectProvider<SiteSessionVerifier> verifiers,
            ObjectProvider<DeviceProviderCapability> deviceProviders,
            ObjectProvider<CheckinHttpTransport> transports,
            com.astral.checkin.proxy.CheckinProxyService proxies,
            JobAuditEventMapper audits,
            JobResourceMapper resources,
            JobDefinitionService jobDefinitions,
            JobOutboxMapper outbox) {
        this.plugins = plugins;
        this.sites = sites;
        this.accounts = accounts;
        this.providers = providers;
        this.attempts = attempts;
        this.jdbc = jdbc;
        this.audits = audits;
        this.resources = resources;
        this.jobDefinitions = jobDefinitions;
        this.tx = new com.astral.job.database.JobTransactionTemplate(transactions);
        this.vaults = vaults;
        this.verifiers = verifiers;
        this.deviceProviders = deviceProviders;
        this.transports = transports;
        this.proxies = proxies;
        this.outbox = outbox;
    }

    @Autowired
    CheckinService(
            PluginRegistry plugins,
            CheckinSiteMapper sites,
            CheckinAccountMapper accounts,
            CheckinProviderMapper providers,
            CheckinAuthAttemptMapper attempts,
            JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            ObjectProvider<CredentialVault> vaults,
            ObjectProvider<SiteSessionVerifier> verifiers,
            ObjectProvider<DeviceProviderCapability> deviceProviders,
            ObjectProvider<CheckinHttpTransport> transports,
            ObjectProvider<CheckinSiteSessionAdapter> siteSessionAdapters,
            com.astral.checkin.proxy.CheckinProxyService proxies,
            JobAuditEventMapper audits,
            JobResourceMapper resources,
            JobDefinitionService jobDefinitions,
            JobOutboxMapper outbox) {
        this(
                plugins,
                sites,
                accounts,
                providers,
                attempts,
                jdbc,
                transactions,
                vaults,
                verifiers,
                deviceProviders,
                transports,
                proxies,
                audits,
                resources,
                jobDefinitions,
                outbox);
        this.siteSessionAdapters = siteSessionAdapters;
    }

    public SiteView createSite(long actorId, CreateSite input) {
        requireEnabled();
        positive(actorId);
        if (input == null || input.templateType() == null || input.executorType() == null) {
            throw new IllegalArgumentException("Missing site configuration");
        }
        CheckinSite site = siteConfiguration(
                input.name(),
                input.baseUrl(),
                input.allowedOrigins(),
                input.templateType(),
                input.executorType(),
                input.businessTimezone(),
                input.dayResetAt());
        site.setSiteCode(text(input.siteCode(), 96, "siteCode"));
        if (!site.getSiteCode().matches("[a-z0-9][a-z0-9_-]*")) {
            throw new IllegalArgumentException("Invalid siteCode");
        }
        site.setDefaultUseProxyPool(false);
        site.setEnabled(false);
        return tx.execute(status -> {
            LocalDateTime now = dbNow();
            site.initialize(now, actorId);
            requireInsert(sites.insert(site), site.getId());
            registerSiteResource(site.getId(), actorId, now);
            allowedOrigins(site).forEach(origin -> registerOriginResource(origin, actorId, now));
            recordAudit(
                    actorId,
                    "SITE",
                    site.getId(),
                    "CREATE",
                    null,
                    1,
                    null,
                    Map.of(
                            "fields",
                            List.of(
                                    "siteCode",
                                    "name",
                                    "baseUrl",
                                    "allowedOrigins",
                                    "templateType",
                                    "executorType",
                                    "businessTimezone",
                                    "dayResetAt")));
            return siteView(site);
        });
    }

    public SiteView updateSite(long actorId, long siteId, UpdateSite input) {
        requireEnabled();
        positive(actorId);
        positive(siteId);
        if (input == null || input.expectedVersion() == null || input.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        return tx.execute(status -> {
            CheckinSite current = requireRow(sites.lock(siteId));
            requireVersion(current.getVersion(), input.expectedVersion());
            if (current.getArchivedAt() != null) {
                throw BusinessException.of("Archived check-in sites cannot be edited");
            }
            List<String> origins = input.allowedOrigins();
            if (origins == null) {
                String previousOrigin = CheckinAuthPolicy.originOf(URI.create(current.getBaseUrl()));
                origins = allowedOrigins(current).stream()
                        .filter(origin -> !origin.equals(previousOrigin))
                        .toList();
            }
            CheckinSite proposed = siteConfiguration(
                    input.name(),
                    input.baseUrl(),
                    origins,
                    input.templateType(),
                    input.executorType(),
                    input.businessTimezone(),
                    input.dayResetAt());
            boolean routingChanged = !Objects.equals(current.getBaseUrl(), proposed.getBaseUrl())
                    || !allowedOrigins(current).equals(allowedOrigins(proposed))
                    || !Objects.equals(current.getExecutorType(), proposed.getExecutorType());
            if (routingChanged
                    && jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM checkin_account WHERE site_id = ? AND archived_at IS NULL",
                                    Integer.class,
                                    siteId)
                            > 0) {
                throw BusinessException.of("Archive or migrate site accounts before changing origins");
            }
            LocalDateTime now = dbNow();
            int rows = jdbc.update(
                    """
                    UPDATE checkin_site SET name = ?, base_url = ?, allowed_origins_json = ?, template_type = ?,
                      executor_type = ?, business_timezone = ?, day_reset_at = ?, version = version + 1,
                      update_by = ?, update_time = ? WHERE id = ? AND version = ? AND archived_at IS NULL
                    """,
                    proposed.getName(),
                    proposed.getBaseUrl(),
                    proposed.getAllowedOriginsJson(),
                    proposed.getTemplateType(),
                    proposed.getExecutorType(),
                    proposed.getBusinessTimezone(),
                    proposed.getDayResetAt(),
                    actorId,
                    now,
                    siteId,
                    input.expectedVersion());
            requireOne(rows);
            for (String origin : allowedOrigins(proposed)) {
                registerOriginResource(origin, actorId, now);
            }
            current.setName(proposed.getName());
            current.setBaseUrl(proposed.getBaseUrl());
            current.setAllowedOriginsJson(proposed.getAllowedOriginsJson());
            current.setTemplateType(proposed.getTemplateType());
            current.setExecutorType(proposed.getExecutorType());
            current.setBusinessTimezone(proposed.getBusinessTimezone());
            current.setDayResetAt(proposed.getDayResetAt());
            current.setVersion(current.getVersion() + 1);
            current.setUpdateBy(actorId);
            current.setUpdateTime(now);
            recordAudit(
                    actorId,
                    "SITE",
                    siteId,
                    "UPDATE",
                    input.expectedVersion(),
                    current.getVersion(),
                    null,
                    Map.of(
                            "fields",
                            List.of(
                                    "name",
                                    "baseUrl",
                                    "allowedOrigins",
                                    "templateType",
                                    "executorType",
                                    "businessTimezone",
                                    "dayResetAt")));
            return siteView(current);
        });
    }

    public SiteView patchSite(long actorId, long siteId, PatchSite input) {
        requireEnabled();
        positive(actorId);
        positive(siteId);
        if (input == null
                || input.expectedVersion() == null
                || input.expectedVersion() < 1
                || input.enabled() == null) {
            throw new IllegalArgumentException("expectedVersion and enabled are required");
        }
        return tx.execute(status -> {
            CheckinSite current = requireRow(sites.lock(siteId));
            requireVersion(current.getVersion(), input.expectedVersion());
            if (current.getArchivedAt() != null) {
                throw BusinessException.of("Archived check-in sites cannot be enabled");
            }
            if (input.enabled() && current.getPublishedWorkflowId() == null) {
                throw BusinessException.of("Publish a validated workflow before enabling the site");
            }
            LocalDateTime now = dbNow();
            requireOne(jdbc.update("""
                    UPDATE checkin_site SET enabled = ?, version = version + 1, update_by = ?, update_time = ?
                    WHERE id = ? AND version = ? AND archived_at IS NULL
                    """, input.enabled(), actorId, now, siteId, input.expectedVersion()));
            current.setEnabled(input.enabled());
            current.setVersion(current.getVersion() + 1);
            current.setUpdateBy(actorId);
            current.setUpdateTime(now);
            recordAudit(
                    actorId,
                    "SITE",
                    siteId,
                    "ENABLE",
                    input.expectedVersion(),
                    current.getVersion(),
                    null,
                    Map.of("enabled", input.enabled()));
            return siteView(current);
        });
    }

    public SiteView archiveSite(long actorId, long siteId, ArchiveSite input) {
        requireEnabled();
        positive(actorId);
        positive(siteId);
        if (input == null || input.expectedVersion() == null || input.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        String reason = text(input.reason(), 512, "reason");
        return tx.execute(status -> {
            CheckinSite current = requireRow(sites.lock(siteId));
            requireVersion(current.getVersion(), input.expectedVersion());
            if (current.getArchivedAt() != null) {
                return siteView(current);
            }
            LocalDateTime now = dbNow();
            requireOne(jdbc.update("""
                    UPDATE checkin_site SET enabled = FALSE, archived_at = ?, version = version + 1,
                      update_by = ?, update_time = ? WHERE id = ? AND version = ? AND archived_at IS NULL
                    """, now, actorId, now, siteId, input.expectedVersion()));
            jdbc.update("""
                    UPDATE checkin_account SET enabled = FALSE, update_by = ?, update_time = ?,
                      version = version + 1 WHERE site_id = ? AND archived_at IS NULL
                    """, actorId, now, siteId);
            attempts.cancelSite(siteId);
            current.setEnabled(false);
            current.setArchivedAt(now);
            current.setVersion(current.getVersion() + 1);
            current.setUpdateBy(actorId);
            current.setUpdateTime(now);
            recordAudit(
                    actorId,
                    "SITE",
                    siteId,
                    "ARCHIVE",
                    input.expectedVersion(),
                    current.getVersion(),
                    null,
                    Map.of("reason", reason));
            return siteView(current);
        });
    }

    private CheckinSite siteConfiguration(
            String name,
            String baseUrl,
            List<String> allowed,
            SiteTemplate template,
            ExecutorType executor,
            String timezone,
            String dayReset) {
        if (template == null || executor == null) {
            throw new IllegalArgumentException("Missing site configuration");
        }
        CheckinSite site = new CheckinSite();
        site.setName(text(name, 128, "name"));
        URI base = CheckinAuthPolicy.httpsUri(text(baseUrl, 1024, "baseUrl"));
        if (base.getRawQuery() != null) {
            throw new IllegalArgumentException("baseUrl must not include a query");
        }
        Set<String> origins = normalizeOrigins(base, allowed);
        site.setBaseUrl(base.toASCIIString());
        site.setAllowedOriginsJson(JSON.writeValueAsString(origins));
        site.setTemplateType(template.name());
        site.setExecutorType(executor.name());
        site.setBusinessTimezone(text(timezone, 64, "businessTimezone"));
        if (!ZoneId.getAvailableZoneIds().contains(site.getBusinessTimezone())) {
            throw new IllegalArgumentException("Invalid businessTimezone");
        }
        String resetAt = text(dayReset, 8, "dayResetAt");
        if (!resetAt.matches("[0-9]{2}:[0-9]{2}(:[0-9]{2})?")) {
            throw new IllegalArgumentException("日期划分时间应为 HH:mm 或 HH:mm:ss");
        }
        try {
            LocalTime.parse(resetAt);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("日期划分时间无效，请填写有效的时、分、秒");
        }
        site.setDayResetAt(resetAt.length() == 5 ? resetAt + ":00" : resetAt);
        return site;
    }

    private static void requireVersion(Integer current, Integer expected) {
        if (current == null || !current.equals(expected)) {
            throw BusinessException.of("Check-in version conflict");
        }
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Missing SHA-256 support", ex);
        }
    }

    private void registerSiteResource(long siteId, long actorId, LocalDateTime now) {
        JobResource resource = new JobResource();
        resource.setResourceKey("checkin:site:" + siteId);
        resource.setKind("SITE");
        resource.setEnabled(true);
        resource.setVersion(1);
        resource.setCreateBy(actorId);
        resource.setUpdateBy(actorId);
        resource.setCreateTime(now);
        resource.setUpdateTime(now);
        if (resources.insertIfAbsent(resource) == 0) {
            JobResource existing =
                    resources.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers.<JobResource>lambdaQuery()
                            .eq(JobResource::getResourceKey, resource.getResourceKey()));
            if (existing == null || !"SITE".equals(existing.getKind())) {
                throw new IllegalStateException("Check-in site resource key collision");
            }
        }
    }

    private void registerOriginResource(String origin, long actorId, LocalDateTime now) {
        JobResource resource = new JobResource();
        resource.setResourceKey("origin:" + sha256(origin));
        resource.setKind("ORIGIN");
        resource.setRateCapacity(60);
        resource.setRatePerMinute(60);
        resource.setTokens(java.math.BigDecimal.valueOf(60));
        resource.setRefilledAt(now);
        resource.setEnabled(true);
        resource.setVersion(1);
        resource.setCreateBy(actorId);
        resource.setUpdateBy(actorId);
        resource.setCreateTime(now);
        resource.setUpdateTime(now);
        if (resources.insertIfAbsent(resource) == 0) {
            JobResource existing =
                    resources.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers.<JobResource>lambdaQuery()
                            .eq(JobResource::getResourceKey, resource.getResourceKey()));
            if (existing == null || !"ORIGIN".equals(existing.getKind())) {
                throw new IllegalStateException("Check-in origin resource key collision");
            }
        }
    }

    private void recordAudit(
            long actorId,
            String targetType,
            long targetId,
            String action,
            Integer oldVersion,
            Integer newVersion,
            String requestId,
            Map<String, Object> changes) {
        JobAuditEvent audit = new JobAuditEvent();
        audit.setEventId(java.util.UUID.randomUUID().toString());
        audit.setActorType("ADMIN");
        audit.setActorId(Long.toString(actorId));
        audit.setNamespace(CheckinPlugin.ID);
        audit.setTargetType(targetType);
        audit.setTargetRef(Long.toString(targetId));
        audit.setAction(action);
        audit.setOldVersion(oldVersion == null ? null : oldVersion.longValue());
        audit.setNewVersion(newVersion == null ? null : newVersion.longValue());
        audit.setRequestId(requestId);
        audit.setChangeSummaryJson(JSON.writeValueAsString(changes));
        audit.setVersion(1);
        audit.setCreateBy(actorId);
        audit.setUpdateBy(actorId);
        requireInsert(audits.insert(audit), audit.getId());
    }

    public AccountView createAccount(long actorId, CreateAccount input) {
        requireEnabled();
        positive(actorId);
        if (input == null || input.expectedSiteVersion() == null || input.expectedSiteVersion() < 1) {
            throw new IllegalArgumentException("expectedSiteVersion is required");
        }
        long siteId = positive(Long.parseLong(text(input.siteId(), 19, "siteId")));
        String label = text(input.label(), 128, "label");
        String subject = text(input.expectedSubject(), 256, "expectedSubject");
        String authType = text(input.authType(), 32, "authType");
        String adapter = text(input.siteAdapterType(), 64, "siteAdapterType");
        boolean useProxy = Boolean.TRUE.equals(input.useProxyPool());
        Long proxyGroupId =
                !useProxy || input.proxyGroupId() == null ? null : positive(Long.parseLong(input.proxyGroupId()));
        String userAgent = input.userAgent() == null ? null : text(input.userAgent(), 512, "userAgent");
        if (!Set.of("COOKIE_IMPORT", "DEVICE_CODE").contains(authType)) {
            throw new IllegalArgumentException("Unsupported authType");
        }
        if (useProxy != (proxyGroupId != null)) {
            throw new IllegalArgumentException("proxyGroupId must match useProxyPool");
        }
        if ("COOKIE_IMPORT".equals(authType) && input.providerId() != null) {
            throw new IllegalArgumentException("COOKIE_IMPORT does not use a Provider");
        }
        Long providerId = input.providerId() == null ? null : positive(Long.parseLong(input.providerId()));
        if ("DEVICE_CODE".equals(authType) && providerId == null) {
            throw new IllegalArgumentException("DEVICE_CODE requires a Provider");
        }
        if (Boolean.TRUE.equals(input.enabled())) {
            throw BusinessException.of("A new account remains disabled until its session is verified");
        }
        return tx.execute(status -> {
            CheckinSite site = requireRow(sites.lock(siteId));
            requireVersion(site.getVersion(), input.expectedSiteVersion());
            if (site.getArchivedAt() != null) throw BusinessException.of("Cannot add accounts to an archived site");
            validateProxyGroup(useProxy, proxyGroupId);
            if (providerId != null) {
                CheckinProvider provider = requireRow(providers.selectById(providerId));
                if (!Boolean.TRUE.equals(provider.getEnabled())) throw BusinessException.of("Provider is disabled");
            }
            if ("COOKIE_IMPORT".equals(authType) && !supportsCookieAdapter(site, adapter)) {
                throw BusinessException.of("Site session verifier is unavailable");
            }
            LocalDateTime now = dbNow();
            CheckinAccount account = new CheckinAccount();
            account.setSiteId(siteId);
            account.setLabel(label);
            account.setExpectedSubject(subject);
            account.setAuthType(authType);
            account.setProviderId(providerId);
            account.setSiteAdapterType(adapter);
            account.setUseProxyPool(useProxy);
            account.setProxyGroupId(useProxy ? proxyGroupId : null);
            account.setUserAgent(userAgent);
            account.setCredentialVersion(0L);
            account.setSessionGeneration(0L);
            account.setAuthGeneration(0L);
            account.setSessionHealth("UNVERIFIED");
            account.setEnabled(false);
            account.setCreateTime(now);
            account.setUpdateTime(now);
            account.setCreateBy(actorId);
            account.setUpdateBy(actorId);
            account.setVersion(1);
            requireInsert(accounts.insert(account), account.getId());
            JobDefinition definition = jobDefinitions.createOwnedDraft(
                    CheckinPlugin.ID,
                    "account:" + account.getId(),
                    label,
                    "BROWSER".equals(site.getExecutorType()) ? "CHECKIN_BROWSER" : "CHECKIN",
                    Map.of("accountId", Long.toString(account.getId()), "workflowSelection", "FOLLOW_PUBLISHED"),
                    actorId);
            account.setJobDefinitionId(definition.getId());
            requireOne(accounts.update(
                    null,
                    com.baomidou.mybatisplus.core.toolkit.Wrappers.<CheckinAccount>lambdaUpdate()
                            .eq(CheckinAccount::getId, account.getId())
                            .isNull(CheckinAccount::getJobDefinitionId)
                            .set(CheckinAccount::getJobDefinitionId, definition.getId())));
            registerAccountResource(account.getId(), actorId, now);
            recordAudit(
                    actorId,
                    "ACCOUNT",
                    account.getId(),
                    "CREATE",
                    null,
                    1,
                    null,
                    Map.of(
                            "siteId",
                            Long.toString(siteId),
                            "jobDefinitionId",
                            Long.toString(definition.getId()),
                            "authType",
                            authType,
                            "session",
                            "UNVERIFIED"));
            return accountView(account);
        });
    }

    private void registerAccountResource(long accountId, long actorId, LocalDateTime now) {
        JobResource resource = new JobResource();
        resource.setResourceKey("checkin:account:" + accountId);
        resource.setKind("ACCOUNT");
        resource.setMaxConcurrent(1);
        resource.setEnabled(true);
        resource.setVersion(1);
        resource.setCreateBy(actorId);
        resource.setUpdateBy(actorId);
        resource.setCreateTime(now);
        resource.setUpdateTime(now);
        if (resources.insertIfAbsent(resource) == 0) {
            JobResource existing =
                    resources.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers.<JobResource>lambdaQuery()
                            .eq(JobResource::getResourceKey, resource.getResourceKey()));
            if (existing == null
                    || !"ACCOUNT".equals(existing.getKind())
                    || !Integer.valueOf(1).equals(existing.getMaxConcurrent())) {
                throw new IllegalStateException("Check-in account resource key collision");
            }
        }
    }

    public SiteView site(long siteId) {
        requireEnabled();
        return siteView(requireRow(sites.selectById(positive(siteId))));
    }

    public AccountView updateAccount(long actorId, long accountId, UpdateAccount input) {
        requireEnabled();
        positive(actorId);
        positive(accountId);
        if (input == null
                || input.expectedVersion() == null
                || input.expectedVersion() < 1
                || input.enabled() == null
                || input.useProxyPool() == null) {
            throw new IllegalArgumentException("expectedVersion, enabled and useProxyPool are required");
        }
        String label = text(input.label(), 128, "label");
        String subject = text(input.expectedSubject(), 256, "expectedSubject");
        String authType = text(input.authType(), 32, "authType");
        String adapter = text(input.siteAdapterType(), 64, "siteAdapterType");
        if (!Set.of("COOKIE_IMPORT", "DEVICE_CODE").contains(authType)) {
            throw new IllegalArgumentException("Unsupported authType");
        }
        Long providerId = input.providerId() == null ? null : positive(Long.parseLong(input.providerId()));
        boolean useProxy = input.useProxyPool();
        Long proxyGroup =
                useProxy && input.proxyGroupId() != null ? positive(Long.parseLong(input.proxyGroupId())) : null;
        if (useProxy && proxyGroup == null) throw new IllegalArgumentException("proxyGroupId is required");
        String userAgent = input.userAgent() == null ? null : text(input.userAgent(), 512, "userAgent");
        if ("COOKIE_IMPORT".equals(authType) && providerId != null) {
            throw new IllegalArgumentException("COOKIE_IMPORT does not use a Provider");
        }
        if ("DEVICE_CODE".equals(authType) && providerId == null) {
            throw new IllegalArgumentException("DEVICE_CODE requires a Provider");
        }
        return tx.execute(status -> {
            CheckinAccount hint = requireBoundAccount(accounts.selectById(accountId));
            jobDefinitions.lockOwnedLifecycle(hint.getJobDefinitionId(), "EDIT");
            LockedAccount locked = lockOwnedAccount(accountId, "EDIT");
            CheckinAccount account = locked.account();
            requireVersion(account.getVersion(), input.expectedVersion());
            if (account.getArchivedAt() != null) throw BusinessException.of("Archived accounts cannot be edited");
            if ("COOKIE_IMPORT".equals(authType) && !supportsCookieAdapter(locked.site(), adapter)) {
                throw new IllegalArgumentException("COOKIE_IMPORT requires an available site verifier");
            }
            boolean routeChanged = useProxy != Boolean.TRUE.equals(account.getUseProxyPool())
                    || !Objects.equals(proxyGroup, account.getProxyGroupId());
            if (routeChanged) requireRouteChange(account);
            if (routeChanged || input.enabled()) validateProxyGroup(useProxy, proxyGroup);
            if (providerId != null
                    && !Boolean.TRUE.equals(
                            requireRow(providers.selectById(providerId)).getEnabled())) {
                throw BusinessException.of("Provider is disabled");
            }
            boolean identityChanged = !Objects.equals(subject, account.getExpectedSubject())
                    || !Objects.equals(authType, account.getAuthType())
                    || !Objects.equals(providerId, account.getProviderId())
                    || !Objects.equals(adapter, account.getSiteAdapterType())
                    || !Objects.equals(userAgent, account.getUserAgent())
                    || useProxy != Boolean.TRUE.equals(account.getUseProxyPool())
                    || !Objects.equals(proxyGroup, account.getProxyGroupId());
            if (identityChanged) requireNoLiveAccountExecution(account);
            if (input.enabled()
                    && (identityChanged
                            || !Boolean.TRUE.equals(locked.site().getEnabled())
                            || locked.site().getPublishedWorkflowId() == null
                            || !hasVerifiedSession(account))) {
                throw BusinessException.of("Verify the final account identity before enabling it");
            }
            LocalDateTime now = dbNow();
            var update = com.baomidou.mybatisplus.core.toolkit.Wrappers.<CheckinAccount>lambdaUpdate()
                    .eq(CheckinAccount::getId, accountId)
                    .eq(CheckinAccount::getVersion, input.expectedVersion())
                    .isNull(CheckinAccount::getArchivedAt)
                    .set(CheckinAccount::getLabel, label)
                    .set(CheckinAccount::getExpectedSubject, subject)
                    .set(CheckinAccount::getAuthType, authType)
                    .set(CheckinAccount::getProviderId, providerId)
                    .set(CheckinAccount::getSiteAdapterType, adapter)
                    .set(CheckinAccount::getUseProxyPool, useProxy)
                    .set(CheckinAccount::getProxyGroupId, proxyGroup)
                    .set(CheckinAccount::getUserAgent, userAgent)
                    .set(CheckinAccount::getEnabled, input.enabled())
                    .set(CheckinAccount::getVersion, input.expectedVersion() + 1)
                    .set(CheckinAccount::getUpdateBy, actorId)
                    .set(CheckinAccount::getUpdateTime, now);
            if (identityChanged) {
                attempts.cancelSuperseded(accountId);
                update.set(CheckinAccount::getCookieJarCipher, null)
                        .set(CheckinAccount::getBrowserStorageCipher, null)
                        .set(CheckinAccount::getAccessTokenCipher, null)
                        .set(CheckinAccount::getRefreshTokenCipher, null)
                        .set(CheckinAccount::getExtraSecretsCipher, null)
                        .set(CheckinAccount::getTokenExpiresAt, null)
                        .set(CheckinAccount::getNextRefreshAt, null)
                        .set(CheckinAccount::getRefreshOwner, null)
                        .set(CheckinAccount::getRefreshLeaseUntil, null)
                        .set(CheckinAccount::getLastVerifiedAt, null)
                        .set(CheckinAccount::getRefreshEpoch, Math.incrementExact(account.getRefreshEpoch()))
                        .set(CheckinAccount::getAuthGeneration, Math.incrementExact(account.getAuthGeneration()))
                        .set(CheckinAccount::getCredentialVersion, Math.incrementExact(account.getCredentialVersion()))
                        .set(CheckinAccount::getSessionGeneration, Math.incrementExact(account.getSessionGeneration()))
                        .set(CheckinAccount::getSessionHealth, "UNVERIFIED");
            }
            requireOne(accounts.update(null, update));
            if (input.enabled() != Boolean.TRUE.equals(account.getEnabled())) {
                jobDefinitions.transitionOwned(
                        locked.definition().getId(),
                        locked.definition().getVersion(),
                        input.enabled() ? "ENABLE" : "PAUSE",
                        actorId);
            }
            recordAudit(
                    actorId,
                    "ACCOUNT",
                    accountId,
                    "UPDATE",
                    input.expectedVersion(),
                    input.expectedVersion() + 1,
                    null,
                    Map.of("credentials", identityChanged ? "invalidated" : "unchanged"));
            return accountView(requireRow(accounts.selectById(accountId)));
        });
    }

    private static boolean hasVerifiedSession(CheckinAccount account) {
        return "VALID".equals(account.getSessionHealth())
                && ("COOKIE_IMPORT".equals(account.getAuthType())
                        ? account.getCookieJarCipher() != null
                        : account.getAccessTokenCipher() != null);
    }

    private void requireNoLiveAccountExecution(CheckinAccount account) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_execution WHERE definition_id=? AND state IN "
                        + "('SCHEDULED','READY','RUNNING','RETRY_WAIT','WAITING_AUTH','BLOCKED','UNKNOWN')",
                Integer.class,
                account.getJobDefinitionId());
        if (count == null || count > 0) throw BusinessException.of("ACCOUNT_ROUTE_IN_USE");
        Integer routes = jdbc.queryForObject(
                "SELECT COUNT(*) FROM checkin_proxy_lease WHERE account_id=? "
                        + "AND state IN ('ACTIVE','QUARANTINED')",
                Integer.class,
                account.getId());
        if (routes == null || routes > 0) throw BusinessException.of("ACCOUNT_ROUTE_IN_USE");
    }

    public AccountView patchAccount(long actorId, long accountId, PatchAccount input) {
        requireEnabled();
        positive(actorId);
        positive(accountId);
        if (input == null
                || input.expectedVersion() == null
                || input.expectedVersion() < 1
                || input.enabled() == null && input.useProxyPool() == null && input.proxyGroupId() == null) {
            throw new IllegalArgumentException("A versioned account patch is required");
        }
        return tx.execute(status -> {
            CheckinAccount hint = requireBoundAccount(accounts.selectById(accountId));
            boolean lifecycleChange =
                    input.enabled() != null && !Objects.equals(input.enabled(), Boolean.TRUE.equals(hint.getEnabled()));
            jobDefinitions.lockOwnedLifecycle(hint.getJobDefinitionId(), "EDIT");
            LockedAccount locked = lockOwnedAccount(accountId, "EDIT");
            CheckinAccount account = locked.account();
            requireVersion(account.getVersion(), input.expectedVersion());
            if (account.getArchivedAt() != null) throw BusinessException.of("Archived accounts cannot be edited");
            boolean useProxy = input.useProxyPool() == null
                    ? Boolean.TRUE.equals(account.getUseProxyPool())
                    : input.useProxyPool();
            Long group = input.useProxyPool() != null && !input.useProxyPool()
                    ? null
                    : input.proxyGroupId() == null
                            ? account.getProxyGroupId()
                            : Long.valueOf(positive(Long.parseLong(input.proxyGroupId())));
            if (useProxy && group == null) throw BusinessException.of("A proxy group is required");
            boolean enabled = input.enabled() == null ? Boolean.TRUE.equals(account.getEnabled()) : input.enabled();
            boolean routeChanged = useProxy != Boolean.TRUE.equals(account.getUseProxyPool())
                    || !Objects.equals(useProxy ? group : null, account.getProxyGroupId());
            if (routeChanged) requireRouteChange(account);
            if (routeChanged || Boolean.TRUE.equals(input.enabled())) validateProxyGroup(useProxy, group);
            if (enabled
                    && (!Boolean.TRUE.equals(locked.site().getEnabled())
                            || locked.site().getPublishedWorkflowId() == null
                            || account.getCookieJarCipher() == null && account.getAccessTokenCipher() == null
                            || !"VALID".equals(account.getSessionHealth()))) {
                throw BusinessException.of("Verify the account session and publish a workflow before enabling it");
            }
            if (lifecycleChange) {
                jobDefinitions.transitionOwned(
                        locked.definition().getId(),
                        locked.definition().getVersion(),
                        enabled ? "ENABLE" : "PAUSE",
                        actorId);
            }
            LocalDateTime now = dbNow();
            requireOne(jdbc.update(
                    """
                    UPDATE checkin_account SET enabled=?, use_proxy_pool=?, proxy_group_id=?, version=version+1,
                      update_by=?, update_time=? WHERE id=? AND version=? AND archived_at IS NULL
                    """, enabled, useProxy, useProxy ? group : null, actorId, now, accountId, input.expectedVersion()));
            recordAudit(
                    actorId,
                    "ACCOUNT",
                    accountId,
                    "PATCH",
                    input.expectedVersion(),
                    input.expectedVersion() + 1,
                    null,
                    Map.of(
                            "enabled",
                            enabled,
                            "useProxyPool",
                            useProxy,
                            "proxyGroupId",
                            useProxy ? Long.toString(group) : "cleared"));
            return accountView(requireRow(accounts.selectById(accountId)));
        });
    }

    public AccountView archiveAccount(long actorId, long accountId, ArchiveAccount input) {
        requireEnabled();
        positive(actorId);
        positive(accountId);
        if (input == null || input.expectedVersion() == null || input.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        String reason = text(input.reason(), 512, "reason");
        return tx.execute(status -> {
            CheckinAccount hint = requireBoundAccount(accounts.selectById(accountId));
            jobDefinitions.lockOwnedLifecycle(hint.getJobDefinitionId(), "EDIT");
            LockedAccount locked = lockOwnedAccount(accountId, "EDIT");
            CheckinAccount account = locked.account();
            requireVersion(account.getVersion(), input.expectedVersion());
            if (account.getArchivedAt() != null) return accountView(account);
            requireRouteIdle(account);
            closeIdleRoutes(account);
            JobDefinition archived = jobDefinitions.transitionOwned(
                    locked.definition().getId(), locked.definition().getVersion(), "ARCHIVE", actorId);
            LocalDateTime now = dbNow();
            requireOne(jdbc.update("""
                    UPDATE checkin_account SET enabled=FALSE, archived_at=?, use_proxy_pool=FALSE,
                      proxy_group_id=NULL, cookie_jar_cipher=NULL,
                      browser_storage_cipher=NULL, access_token_cipher=NULL, refresh_token_cipher=NULL,
                      extra_secrets_cipher=NULL, credential_version=(1 + credential_version),
                      auth_generation=auth_generation+1, session_generation=session_generation+1, session_health='REVOKED',
                      token_expires_at=NULL, next_refresh_at=NULL, last_verified_at=NULL, refresh_owner=NULL,
                      refresh_epoch=refresh_epoch+1, refresh_lease_until=NULL, version=version+1, update_by=?, update_time=?
                    WHERE id=? AND version=? AND archived_at IS NULL
                    """, now, actorId, now, accountId, input.expectedVersion()));
            attempts.cancelSuperseded(accountId);
            recordAudit(
                    actorId,
                    "ACCOUNT",
                    accountId,
                    "ARCHIVE",
                    input.expectedVersion(),
                    input.expectedVersion() + 1,
                    null,
                    Map.of("reason", reason, "jobDefinitionStatus", archived.getStatus(), "credentials", "cleared"));
            return accountView(requireRow(accounts.selectById(accountId)));
        });
    }

    private LockedAccount lockOwnedAccount(long accountId, String action) {
        CheckinAccount hint = requireBoundAccount(accounts.selectById(accountId));
        if (hint.getJobDefinitionId() == null) throw new BusinessException("JOB_OWNER_MISMATCH");
        JobDefinition definition = jobDefinitions.lockOwned(hint.getJobDefinitionId(), action);
        CheckinSite site = requireRow(sites.lock(hint.getSiteId()));
        CheckinAccount account = requireBoundAccount(accounts.lock(accountId));
        if (!Objects.equals(account.getSiteId(), site.getId())
                || !Objects.equals(account.getJobDefinitionId(), definition.getId())) {
            throw new BusinessException("JOB_OWNER_MISMATCH");
        }
        return new LockedAccount(site, account, definition);
    }

    private void validateProxyGroup(boolean useProxy, Long groupId) {
        if (!useProxy) return;
        var groups = jdbc.queryForList(
                "SELECT enabled FROM checkin_proxy_group WHERE id=? AND archived_at IS NULL FOR UPDATE",
                Boolean.class,
                groupId);
        if (groups.isEmpty()
                || !Boolean.TRUE.equals(groups.getFirst())
                || !Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM checkin_proxy_node WHERE group_id=? AND enabled
                        AND archived_at IS NULL AND health_state='HEALTHY')
                    """, Boolean.class, groupId))) {
            throw BusinessException.of("PROXY_UNAVAILABLE");
        }
    }

    private void requireRouteChange(CheckinAccount account) {
        requireNoLiveAccountExecution(account);
        requireAuthorizationStopped(account);
        if (account.getCookieJarCipher() != null
                || account.getBrowserStorageCipher() != null
                || account.getAccessTokenCipher() != null
                || account.getRefreshTokenCipher() != null
                || account.getExtraSecretsCipher() != null) {
            throw BusinessException.of("ACCOUNT_ROUTE_IN_USE");
        }
        attempts.cancelSuperseded(account.getId());
    }

    private void requireAuthorizationStopped(CheckinAccount account) {
        if (account.getRefreshOwner() != null
                || Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM checkin_auth_attempt WHERE account_id=?
                    AND (state IN ('CREATED','EXCHANGING','UNKNOWN') OR lease_owner IS NOT NULL))
                """, Boolean.class, account.getId())))
            throw BusinessException.of("ACCOUNT_ROUTE_IN_USE");
    }

    private void requireRouteIdle(CheckinAccount account) {
        requireAuthorizationStopped(account);
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM job_execution WHERE definition_id=? AND (
                        state IN ('RUNNING','UNKNOWN') OR has_pending_effects OR reconcile_owner IS NOT NULL
                        OR (started_at IS NOT NULL AND stopped_at IS NULL))
                    UNION ALL SELECT 1 FROM checkin_operation WHERE account_id=? AND state IN ('PREPARED','SENT','UNKNOWN')
                    UNION ALL SELECT 1 FROM checkin_proxy_lease WHERE account_id=? AND state='QUARANTINED'
                    UNION ALL SELECT 1 FROM checkin_proxy_lease l JOIN job_execution e ON e.id=l.execution_id
                        WHERE l.account_id=? AND l.state='ACTIVE' AND e.state NOT IN
                            ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED')
                    )
                """, Boolean.class, account.getJobDefinitionId(), account.getId(), account.getId(), account.getId()))) {
            throw BusinessException.of("ACCOUNT_ROUTE_IN_USE");
        }
    }

    private void closeIdleRoutes(CheckinAccount account) {
        jdbc.queryForList("""
                SELECT id FROM checkin_proxy_group WHERE id IN
                    (SELECT group_id FROM checkin_proxy_lease WHERE account_id=? AND state='ACTIVE')
                ORDER BY id FOR UPDATE
                """, Long.class, account.getId());
        jdbc.queryForList("""
                SELECT id FROM checkin_proxy_node WHERE id IN
                    (SELECT node_id FROM checkin_proxy_lease WHERE account_id=? AND state='ACTIVE')
                ORDER BY id FOR UPDATE
                """, Long.class, account.getId());
        jdbc.update(
                "UPDATE checkin_proxy_lease SET state='RELEASED',expires_at=NULL WHERE account_id=? AND state='ACTIVE'",
                account.getId());
    }

    public AccountView revokeSession(long actorId, long accountId, RevokeSession input) {
        requireEnabled();
        positive(actorId);
        positive(accountId);
        if (input == null || input.expectedVersion() == null || input.expectedVersion() < 1) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        String requestId = text(input.requestId(), 128, "requestId");
        String reason = text(input.reason(), 512, "reason");
        return tx.execute(status -> {
            CheckinAccount hint = requireBoundAccount(accounts.selectById(accountId));
            jobDefinitions.lockOwnedLifecycle(hint.getJobDefinitionId(), "EDIT");
            LockedAccount locked = lockOwnedAccount(accountId, "EDIT");
            CheckinAccount account = locked.account();
            var prior = jdbc.query(
                    """
                    SELECT actor_id,old_version,change_summary_json::jsonb ->> 'reason' AS reason
                    FROM job_audit_event WHERE namespace='checkin' AND target_type='ACCOUNT' AND target_ref=?
                      AND action='SESSION_REVOKE' AND request_id=?
                    """,
                    (rs, row) -> Objects.equals(rs.getString("actor_id"), Long.toString(actorId))
                            && rs.getLong("old_version") == input.expectedVersion()
                            && Objects.equals(rs.getString("reason"), reason),
                    Long.toString(accountId),
                    requestId);
            if (!prior.isEmpty()) {
                if (!prior.getFirst()) throw BusinessException.of("REQUEST_ID_CONFLICT");
                return accountView(account);
            }
            requireVersion(account.getVersion(), input.expectedVersion());
            if (account.getArchivedAt() != null) throw BusinessException.of("Archived accounts cannot be edited");
            requireRouteIdle(account);
            closeIdleRoutes(account);
            attempts.cancelSuperseded(accountId);
            if (Boolean.TRUE.equals(account.getEnabled())) {
                jobDefinitions.transitionOwned(
                        locked.definition().getId(), locked.definition().getVersion(), "PAUSE", actorId);
            }
            requireOne(jdbc.update("""
                    UPDATE checkin_account SET enabled=FALSE,cookie_jar_cipher=NULL,browser_storage_cipher=NULL,
                        access_token_cipher=NULL,refresh_token_cipher=NULL,extra_secrets_cipher=NULL,token_expires_at=NULL,
                        next_refresh_at=NULL,last_verified_at=NULL,refresh_owner=NULL,refresh_lease_until=NULL,
                        refresh_epoch=refresh_epoch+1,auth_generation=auth_generation+1,session_generation=session_generation+1,
                        credential_version=credential_version+1,session_health='REVOKED',version=version+1,update_by=?,update_time=?
                    WHERE id=? AND version=? AND archived_at IS NULL
                    """, actorId, dbNow(), accountId, input.expectedVersion()));
            recordAudit(
                    actorId,
                    "ACCOUNT",
                    accountId,
                    "SESSION_REVOKE",
                    input.expectedVersion(),
                    input.expectedVersion() + 1,
                    requestId,
                    Map.of("reason", reason, "credentials", "cleared"));
            return accountView(requireRow(accounts.selectById(accountId)));
        });
    }

    public record RevokeSession(Integer expectedVersion, String requestId, String reason) {}

    public AccountView account(long accountId) {
        requireEnabled();
        return accountView(requireBoundAccount(accounts.selectById(positive(accountId))));
    }

    public ProviderView provider(long providerId) {
        requireEnabled();
        return providerView(requireRow(providers.selectById(positive(providerId))));
    }

    public AuthAttemptView authorization(long accountId, long attemptId, long actorId) {
        requireEnabled();
        positive(accountId);
        positive(actorId);
        CheckinAuthAttempt attempt = requireRow(attempts.selectById(positive(attemptId)));
        if (!Objects.equals(attempt.getAccountId(), accountId) || !Objects.equals(attempt.getRequestedBy(), actorId)) {
            throw BusinessException.of("Authorization attempt not found");
        }
        return attemptView(attempt);
    }

    /** Checks stored configuration and registered capabilities before allowing any future device flow I/O. */
    public DeviceFlowAdmission deviceFlowAdmission(long accountId) {
        requireEnabled();
        CheckinAccount account = requireBoundAccount(accounts.selectById(positive(accountId)));
        boolean configured = "DEVICE_CODE".equals(account.getAuthType()) && account.getProviderId() != null;
        CheckinProvider provider = configured ? providers.selectById(account.getProviderId()) : null;
        SiteSessionVerifier verifier = verifier(account.getSiteAdapterType());
        boolean enabled =
                provider != null && Boolean.TRUE.equals(provider.getEnabled()) && account.getArchivedAt() == null;
        boolean providerRegistered = enabled
                && deviceProviders
                                .orderedStream()
                                .filter(impl -> Objects.equals(impl.type(), provider.getAdapterType()))
                                .limit(2)
                                .count()
                        == 1;
        boolean deviceConfigured = enabled && validDeviceConfiguration(provider);
        boolean direct = providerRegistered
                && deviceConfigured
                && siteSessionAdapters != null
                && unique(siteSessionAdapters
                                .orderedStream()
                                .filter(impl -> Objects.equals(impl.type(), account.getSiteAdapterType())
                                        && impl.supportsProvider(provider.getAdapterType()))
                                .limit(2)
                                .toList())
                        != null;
        boolean exchange = providerRegistered
                && deviceConfigured
                && verifier != null
                && verifier.sessionExchange(provider.getAdapterType());
        boolean transportRegistered = transports.orderedStream().limit(2).count() == 1;
        return new DeviceFlowAdmission(CheckinAuthPolicy.deviceFlow(
                provider != null,
                enabled,
                providerRegistered,
                deviceConfigured,
                direct,
                exchange,
                Boolean.TRUE.equals(account.getUseProxyPool()),
                transportRegistered));
    }

    /** Synchronously probes a fenced candidate. The probe runs between two short transactions. */
    public AuthAttemptView importCandidate(long accountId, long actorId, CookieImport input) {
        requireEnabled();
        positive(accountId);
        positive(actorId);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Cookie import requires an independent transaction boundary");
        }
        CredentialVault vault = unique(vaults.orderedStream().limit(2).toList());
        if (vault == null) {
            throw BusinessException.of("Credential vault unavailable");
        }
        StagedCookie staged = tx.execute(status -> stage(accountId, actorId, input, vault));
        String failure = probe(staged);
        try {
            return tx.execute(status -> finish(staged, actorId, failure, vault));
        } finally {
            if (staged.browserRoute().get() != null) {
                if ("BROWSER".equals(staged.site().getExecutorType())) {
                    browserAuthorizer().release(staged.browserRoute().get());
                } else {
                    proxies.release(staged.browserRoute().get());
                }
            }
        }
    }

    private StagedCookie stage(long accountId, long actorId, CookieImport input, CredentialVault vault) {
        LockedAccount locked = lockAccount(accountId);
        CheckinAccount account = locked.account();
        CheckinSite site = locked.site();
        if (site.getArchivedAt() != null
                || account.getArchivedAt() != null
                || !"COOKIE_IMPORT".equals(account.getAuthType())
                || account.getExpectedSubject() == null
                || account.getExpectedSubject().isBlank()) {
            throw BusinessException.of("Cookie authorization unavailable for this account");
        }
        if (site.getPublishedWorkflowId() == null) {
            throw BusinessException.of("请先发布站点的操作流程，再导入 Cookie；会话校验需要流程中的身份检查");
        }
        boolean browser = "BROWSER".equals(site.getExecutorType());
        if (browser) browserAuthorizer();
        if (input != null && input.browserStorage() != null && !browser)
            throw new IllegalArgumentException("Browser storage requires browser executor");
        SiteSessionVerifier verifier = verifier(account.getSiteAdapterType());
        if (verifier == null && !browser) {
            throw BusinessException.of("Target site verifier unavailable");
        }
        LocalDateTime now = dbNow();
        CookieCandidate candidate =
                CheckinAuthPolicy.candidate(input, allowedOrigins(site), now.toInstant(ZoneOffset.UTC));
        JsonNode browserStorage = input.browserStorage() == null
                ? JSON.readTree("{\"origins\":[]}")
                : input.browserStorage().deepCopy();
        if (browser)
            com.astral.checkin.browser.CheckinBrowserCredentials.validateStorage(browserStorage, allowedOrigins(site));
        long generation = Math.incrementExact(account.getAuthGeneration());
        attempts.cancelSuperseded(accountId);
        requireOne(accounts.advanceAuthorization(accountId, generation, now));
        CheckinAuthAttempt attempt = new CheckinAuthAttempt();
        attempt.setAccountId(accountId);
        attempt.setGeneration(generation);
        attempt.setKind("COOKIE_IMPORT");
        attempt.setState("CREATED");
        attempt.setBaseCredentialVersion(account.getCredentialVersion());
        attempt.setRequestedBy(actorId);
        attempt.setLeaseEpoch(0L);
        attempt.setCreateTime(now);
        attempt.setExpiresAt(now.plus(PROBE_TIMEOUT.multipliedBy(3)));
        requireInsert(attempts.insert(attempt), attempt.getId());
        String candidateCipher = seal(
                vault,
                attempt.getId(),
                "candidate_credentials_cipher",
                1,
                (browser
                        ? JSON.writeValueAsString(Map.of(
                                "cookieJar", JSON.readTree(cookieJson(candidate)), "browserStorage", browserStorage))
                        : cookieJson(candidate)));
        requireOne(attempts.stageCookie(attempt.getId(), candidateCipher));
        return new StagedCookie(
                attempt.getId(),
                accountId,
                generation,
                account.getCredentialVersion(),
                account.getVersion(),
                site.getVersion(),
                account.getExpectedSubject(),
                site,
                verifier,
                candidate,
                browserStorage,
                account.getSessionGeneration(),
                account.getProxyGroupId(),
                new java.util.concurrent.atomic.AtomicReference<>());
    }

    private String probe(StagedCookie staged) {
        com.astral.checkin.proxy.ProxyRoute route = com.astral.checkin.proxy.ProxyRoute.direct();
        try {
            if ("BROWSER".equals(staged.site().getExecutorType())) {
                String subject = browserAuthorizer()
                        .verify(
                                staged.accountId(),
                                staged.attemptId(),
                                staged.generation(),
                                staged.baseVersion(),
                                staged.siteVersion(),
                                staged.accountVersion(),
                                staged.sessionGeneration(),
                                staged.proxyGroupId(),
                                staged.site().getId(),
                                staged.site().getBaseUrl(),
                                cookieJson(staged.candidate()),
                                staged.browserStorage(),
                                allowedOrigins(staged.site()),
                                Instant.now().plus(PROBE_TIMEOUT),
                                staged.browserRoute());
                return staged.expectedSubject().equals(subject) ? null : "SUBJECT_MISMATCH";
            }
            if (staged.proxyGroupId() != null) {
                route = proxies.acquire(
                        staged.accountId(),
                        staged.proxyGroupId(),
                        null,
                        staged.attemptId(),
                        staged.sessionGeneration());
                com.astral.job.metrics.JobMetrics.committed(
                        () -> com.astral.job.metrics.JobMetrics.increment("checkin.proxy.acquire", "route", "pool"));
            }
            final com.astral.checkin.proxy.ProxyRoute pooled = route;
            String subject = staged.verifier()
                    .verifySubject(
                            staged.site(),
                            URI.create(staged.candidate().origin()),
                            staged.candidate().entries(),
                            pooled,
                            () -> {
                                assertImportCurrent(staged);
                                if (!pooled.isDirect()) proxies.fence(pooled, true);
                            },
                            PROBE_TIMEOUT);
            return staged.expectedSubject().equals(subject) ? null : "SUBJECT_MISMATCH";
        } catch (com.astral.checkin.proxy.CheckinProxyService.ProxyUnavailable unavailable) {
            return "PROXY_UNAVAILABLE";
        } catch (RuntimeException ex) {
            return "TARGET_VERIFICATION_FAILED";
        } finally {
            if (!"BROWSER".equals(staged.site().getExecutorType()))
                staged.browserRoute().set(route);
        }
    }

    /** D2 remote fence: while the probe runs, the staged import must still own the attempt and account snapshot. */
    private void assertImportCurrent(StagedCookie staged) {
        java.util.Map<String, Object> attemptLive =
                jdbc.queryForMap("SELECT state,generation FROM checkin_auth_attempt WHERE id=?", staged.attemptId());
        java.util.Map<String, Object> accountLive = jdbc.queryForMap(
                "SELECT version,auth_generation,archived_at FROM checkin_account WHERE id=?", staged.accountId());
        if (!"PENDING".equals(attemptLive.get("state"))
                || !Objects.equals(((Number) attemptLive.get("generation")).longValue(), staged.generation())
                || accountLive.get("archived_at") != null
                || !Objects.equals(((Number) accountLive.get("version")).intValue(), staged.accountVersion())
                || !Objects.equals(((Number) accountLive.get("auth_generation")).longValue(), staged.generation())) {
            throw new CheckinHttpTransport.Failure("IMPORT_ATTEMPT_STALE");
        }
    }

    private AuthAttemptView finish(StagedCookie staged, long actorId, String failure, CredentialVault vault) {
        LockedAccount locked = lockAccount(staged.accountId());
        CheckinAccount account = locked.account();
        CheckinAuthAttempt attempt = requireRow(attempts.lock(staged.attemptId()));
        if (!"PENDING".equals(attempt.getState())) {
            return attemptView(attempt);
        }
        LocalDateTime now = dbNow();
        String state = "FAILED";
        if (!plugins.isEnabled(CheckinPlugin.ID)
                || !Objects.equals(account.getAuthGeneration(), staged.generation())
                || !Objects.equals(account.getCredentialVersion(), staged.baseVersion())
                || !Objects.equals(account.getVersion(), staged.accountVersion())
                || !Objects.equals(locked.site().getVersion(), staged.siteVersion())
                || account.getArchivedAt() != null
                || locked.site().getArchivedAt() != null
                || !Objects.equals(account.getProxyGroupId(), staged.proxyGroupId())
                || !Objects.equals(account.getSessionGeneration(), staged.sessionGeneration())
                || !"COOKIE_IMPORT".equals(account.getAuthType())) {
            state = "CANCELLED";
            failure = "STALE_AUTHORIZATION";
        } else if (!now.isBefore(attempt.getExpiresAt())) {
            state = "EXPIRED";
            failure = "CANDIDATE_EXPIRED";
        } else if (failure == null) {
            String cipher = seal(
                    vault,
                    staged.accountId(),
                    "cookie_jar_cipher",
                    Math.incrementExact(staged.baseVersion()),
                    cookieJson(staged.candidate()));
            requireOne(accounts.activateCookie(
                    staged.accountId(), staged.generation(), staged.baseVersion(), cipher, now, actorId));
            if ("BROWSER".equals(staged.site().getExecutorType())) {
                String storageCipher = seal(
                        vault,
                        staged.accountId(),
                        "browser_storage_cipher",
                        staged.baseVersion() + 1,
                        staged.browserStorage().toString());
                requireOne(jdbc.update(
                        "UPDATE checkin_account SET browser_storage_cipher=? WHERE id=? AND credential_version=? AND auth_generation=?",
                        storageCipher,
                        staged.accountId(),
                        staged.baseVersion() + 1,
                        staged.generation()));
                browserAuthorizer().promote(staged.browserRoute().get(), staged.sessionGeneration() + 1);
            } else if (staged.proxyGroupId() != null
                    && staged.browserRoute().get() != null
                    && !staged.browserRoute().get().isDirect()) {
                proxies.promoteAuth(staged.browserRoute().get(), staged.sessionGeneration() + 1);
            }
            state = "VERIFIED";
        }
        if ("VERIFIED".equals(state)) {
            recordAudit(
                    actorId,
                    "ACCOUNT",
                    staged.accountId(),
                    "COOKIE_ACTIVATED",
                    null,
                    null,
                    null,
                    Map.of("cookie", "changed", "credentialVersion", Long.toString(staged.baseVersion() + 1)));
            insertAuthorizationOutbox(locked.site(), account, actorId, Math.incrementExact(staged.baseVersion()), now);
        }
        requireOne(attempts.finishCookie(attempt.getId(), state, failure));
        attempt.setState(state);
        attempt.setFailureCode(failure);
        return attemptView(attempt);
    }

    /**
     * Same-transaction authorization-completed event: the kernel wake resolves WAITING_AUTH executions from
     * this payload, so the emission must commit with the credential CAS and the session promote.
     */
    private void insertAuthorizationOutbox(
            CheckinSite site, CheckinAccount account, long userId, long credentialVersion, LocalDateTime now) {
        JobOutbox event = new JobOutbox();
        event.setEventId(UUID.randomUUID().toString());
        event.setAggregateType("CHECKIN_ACCOUNT");
        event.setAggregateId(account.getId());
        event.setEventType("checkinAuthorizationCompleted");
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
                Map.entry("userId", Long.toString(userId)),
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

    private LockedAccount lockAccount(long accountId) {
        return lockOwnedAccount(accountId, "CREDENTIAL");
    }

    private com.astral.checkin.browser.CheckinBrowserAuthorizer browserAuthorizer() {
        var authorizer = browserAuthorizers == null
                ? null
                : unique(browserAuthorizers.orderedStream().limit(2).toList());
        if (authorizer == null) throw BusinessException.of("Browser authorization unavailable");
        return authorizer;
    }

    private SiteSessionVerifier verifier(String type) {
        return unique(verifiers
                .orderedStream()
                .filter(impl -> Objects.equals(type, impl.type()))
                .limit(2)
                .toList());
    }

    private boolean supportsCookieAdapter(CheckinSite site, String type) {
        return ("BROWSER".equals(site.getExecutorType()) && "BROWSER_COOKIE".equals(type)) || verifier(type) != null;
    }

    private static boolean validDeviceConfiguration(CheckinProvider provider) {
        try {
            CheckinAuthPolicy.httpsUri(provider.getDeviceEndpoint());
            CheckinAuthPolicy.httpsUri(provider.getTokenEndpoint());
            JsonNode deviceFlow = JSON.readTree(provider.getCapabilitiesJson()).path("deviceFlow");
            return provider.getClientId() != null
                    && !provider.getClientId().isBlank()
                    && deviceFlow.isBoolean()
                    && deviceFlow.asBoolean();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static String cookieJson(CookieCandidate candidate) {
        ObjectNode root = JSON.createObjectNode();
        root.put("origin", candidate.origin());
        ArrayNode entries = root.putArray("cookies");
        for (CookieEntry cookie : candidate.entries()) {
            ObjectNode row = entries.addObject();
            row.put("name", cookie.name())
                    .put("value", cookie.value())
                    .put("domain", cookie.domain())
                    .put("path", cookie.path())
                    .put("hostOnly", cookie.hostOnly())
                    .put("secure", cookie.secure())
                    .put("httpOnly", cookie.httpOnly());
            if (cookie.sameSite() != null) {
                row.put("sameSite", cookie.sameSite().name());
            }
            if (cookie.expiresAt() != null) {
                row.put("expiresAt", cookie.expiresAt().toString());
            }
        }
        return JSON.writeValueAsString(root);
    }

    private static String seal(CredentialVault vault, long ownerId, String field, long revision, String plaintext) {
        try {
            String cipher = vault.seal(CheckinPlugin.ID, ownerId, field, revision, plaintext);
            if (cipher != null && !cipher.isBlank() && !cipher.equals(plaintext)) {
                return cipher;
            }
        } catch (RuntimeException ex) {
            // The adapter exception could contain sensitive input. Do not attach it to the public failure.
        }
        throw BusinessException.of("Credential vault unavailable");
    }

    private LocalDateTime dbNow() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private void requireEnabled() {
        if (!plugins.isEnabled(CheckinPlugin.ID)) {
            throw BusinessException.of("Check-in plugin unavailable");
        }
    }

    private static CheckinAccount requireBoundAccount(CheckinAccount row) {
        CheckinAccount account = requireRow(row);
        if (account.getJobDefinitionId() == null || account.getJobDefinitionId() <= 0) {
            throw BusinessException.of("Account task binding unavailable");
        }
        return account;
    }

    private static Set<String> allowedOrigins(CheckinSite site) {
        JsonNode values = JSON.readTree(site.getAllowedOriginsJson());
        if (!values.isArray() || values.isEmpty() || values.size() > MAX_ORIGINS) {
            throw BusinessException.of("Invalid stored site origins");
        }
        Set<String> origins = new LinkedHashSet<>();
        for (JsonNode value : values) {
            if (!value.isString()) {
                throw BusinessException.of("Invalid stored site origins");
            }
            origins.add(CheckinAuthPolicy.origin(value.asString()));
        }
        return origins;
    }

    private static Set<String> normalizeOrigins(URI base, List<String> origins) {
        if (origins != null && origins.size() > MAX_ORIGINS) {
            throw new IllegalArgumentException("允许访问的来源最多为 " + MAX_ORIGINS + " 个（含站点自身来源）");
        }
        Set<String> normalized = new LinkedHashSet<>();
        normalized.add(CheckinAuthPolicy.originOf(base));
        if (origins != null) {
            for (String origin : origins) {
                try {
                    normalized.add(CheckinAuthPolicy.origin(origin));
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("额外来源必须为 HTTPS 域名，可带端口，不可包含路径、查询参数或账号信息");
                }
            }
        }
        if (normalized.size() > MAX_ORIGINS) {
            throw new IllegalArgumentException("允许访问的来源最多为 " + MAX_ORIGINS + " 个（含站点自身来源）");
        }
        return normalized;
    }

    static SiteView siteView(CheckinSite row) {
        return new SiteView(
                id(row.getId()),
                row.getSiteCode(),
                row.getName(),
                row.getBaseUrl(),
                List.copyOf(allowedOrigins(row)),
                row.getTemplateType(),
                row.getExecutorType(),
                row.getBusinessTimezone(),
                row.getDayResetAt(),
                id(row.getPublishedWorkflowId()),
                Boolean.TRUE.equals(row.getDefaultUseProxyPool()),
                id(row.getDefaultProxyGroupId()),
                Boolean.TRUE.equals(row.getEnabled()),
                row.getVersion());
    }

    static AccountView accountView(CheckinAccount row) {
        return new AccountView(
                id(row.getId()),
                id(row.getSiteId()),
                row.getLabel(),
                row.getExpectedSubject(),
                id(row.getJobDefinitionId()),
                row.getAuthType(),
                id(row.getProviderId()),
                row.getSiteAdapterType(),
                Boolean.TRUE.equals(row.getUseProxyPool()),
                id(row.getProxyGroupId()),
                Boolean.TRUE.equals(row.getEnabled()),
                row.getVersion(),
                id(row.getCredentialVersion()),
                row.getSessionHealth(),
                row.getCookieJarCipher() != null,
                row.getAccessTokenCipher() != null,
                row.getRefreshTokenCipher() != null,
                utc(row.getLastVerifiedAt()));
    }

    static ProviderView providerView(CheckinProvider row) {
        return new ProviderView(
                id(row.getId()),
                row.getProviderCode(),
                row.getName(),
                row.getAdapterType(),
                Boolean.TRUE.equals(row.getEnabled()),
                row.getClientSecretCipher() != null,
                row.getVersion());
    }

    static AuthAttemptView attemptView(CheckinAuthAttempt row) {
        return new AuthAttemptView(
                id(row.getId()),
                id(row.getAccountId()),
                row.getKind(),
                row.getState(),
                utc(row.getExpiresAt()),
                row.getFailureCode());
    }

    private static String id(Long value) {
        return value == null ? null : value.toString();
    }

    private static OffsetDateTime utc(LocalDateTime value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static long positive(long id) {
        if (id <= 0) {
            throw new IllegalArgumentException("ID must be positive");
        }
        return id;
    }

    private static String text(String value, int limit, String field) {
        if (value == null
                || value.isBlank()
                || value.length() > limit
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value;
    }

    private static <T> T requireRow(T row) {
        if (row == null) {
            throw BusinessException.of("Check-in record not found");
        }
        return row;
    }

    private static <T> T unique(List<T> values) {
        return values.size() == 1 ? values.getFirst() : null;
    }

    private static void requireInsert(int rows, Long id) {
        requireOne(rows);
        if (id == null || id <= 0) {
            throw new IllegalStateException("Check-in sequence ID was not filled");
        }
    }

    private static void requireOne(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("Unexpected check-in row count");
        }
    }

    /** Deployment-backed, authenticated envelope encryption with AAD bound to the specified owner and field. */
    public interface CredentialVault {
        String seal(String namespace, long ownerId, String field, long secretRevision, String plaintext);
    }

    /** Only register production adapters that enforce deadline, read-only behavior and the complete egress policy. */
    public interface SiteSessionVerifier {
        String type();

        String verifySubject(
                CheckinSite site,
                URI targetOrigin,
                List<CookieEntry> candidate,
                com.astral.checkin.proxy.ProxyRoute route,
                Runnable beforeNetwork,
                Duration timeout);

        default boolean directTargetApi(String providerType) {
            return false;
        }

        default boolean sessionExchange(String providerType) {
            return false;
        }
    }

    /** Registration marker for an installed Device Flow adapter. No transport is currently started by the service. */
    public interface DeviceProviderCapability {
        String type();
    }

    private record LockedAccount(CheckinSite site, CheckinAccount account, JobDefinition definition) {}

    private record StagedCookie(
            long attemptId,
            long accountId,
            long generation,
            long baseVersion,
            int accountVersion,
            int siteVersion,
            String expectedSubject,
            CheckinSite site,
            SiteSessionVerifier verifier,
            CookieCandidate candidate,
            JsonNode browserStorage,
            long sessionGeneration,
            Long proxyGroupId,
            java.util.concurrent.atomic.AtomicReference<com.astral.checkin.proxy.ProxyRoute> browserRoute) {
        @Override
        public String toString() {
            return "StagedCookie[redacted]";
        }
    }
}
