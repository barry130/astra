package com.astral.job.execution;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobAttempt;
import com.astral.dao.entity.JobDedup;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.entity.JobPermit;
import com.astral.dao.entity.JobTrigger;
import com.astral.dao.mapper.JobAttemptMapper;
import com.astral.dao.mapper.JobDedupMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobPermitMapper;
import com.astral.dao.mapper.JobRunLogMapper;
import com.astral.job.api.JobCircuitScope;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobContext.EffectHandle;
import com.astral.job.api.JobContext.EffectKind;
import com.astral.job.api.JobContext.EffectOutcome;
import com.astral.job.api.JobContext.PendingEffect;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.api.JobResult;
import com.astral.job.circuit.JobCircuitService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.delivery.JobAlertService;
import com.astral.job.metrics.JobMetrics;
import com.astral.job.schedule.JobScheduleService;
import com.astral.job.schedule.MisfirePolicy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** PostgreSQL transaction boundary for dispatch, execution leases and the external-effect journal. */
@Service
public final class JobExecutionKernel implements org.springframework.beans.factory.DisposableBean {
    private static final String DEFINITION_LOCK_SQL = "SELECT * FROM job_definition WHERE id = ? FOR UPDATE";
    private static final String EXECUTION_LOCK_SQL = "SELECT * FROM job_execution WHERE id = ? FOR UPDATE";
    private static final String DEFINITION_LOCK_NOWAIT_SQL =
            "SELECT * FROM job_definition WHERE id = ? FOR UPDATE NOWAIT";
    private static final String EXECUTION_LOCK_SKIP_SQL =
            "SELECT * FROM job_execution WHERE id = ? FOR UPDATE SKIP LOCKED";
    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {};
    private static final TypeReference<List<Long>> JSON_IDS = new TypeReference<>() {};
    private static final TypeReference<List<EffectEntry>> JSON_EFFECTS = new TypeReference<>() {};

    /** Internal immutable projection of a journal entry; never contains credential material. */
    private record EffectEntry(
            String effectId,
            String stepId,
            String kind,
            String status,
            Map<String, Object> journalReference,
            Map<String, Object> evidence) {
        private EffectEntry {
            Objects.requireNonNull(effectId, "effectId");
            Objects.requireNonNull(stepId, "stepId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(status, "status");
            journalReference = journalReference == null ? Map.of() : Map.copyOf(journalReference);
            evidence = evidence == null ? Map.of() : Map.copyOf(evidence);
        }
    }

    private record Resource(
            long id,
            String key,
            Integer maxConcurrent,
            boolean enabled,
            Integer rateCapacity,
            Integer ratePerMinute,
            BigDecimal tokens,
            LocalDateTime refilledAt) {}

    private final ScheduledExecutorService queryDeadline = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("job-query-deadline-", 1).factory());
    private final Map<String, Set<AutoCloseable>> managedResources = new ConcurrentHashMap<>();
    private final java.util.concurrent.ThreadPoolExecutor queryClosers = new java.util.concurrent.ThreadPoolExecutor(
            2,
            2,
            0,
            TimeUnit.MILLISECONDS,
            new java.util.concurrent.SynchronousQueue<>(),
            Thread.ofPlatform().daemon().name("job-query-close-", 1).factory(),
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private final Map<Long, Lease> activeQueries = new ConcurrentHashMap<>();

    @Override
    public void destroy() {
        for (Lease lease : activeQueries.values()) expireReconcile(lease);
        queryDeadline.shutdownNow();
        queryClosers.shutdownNow();
        logBuffer.close();
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate dispatch;
    private final TransactionTemplate worker;
    private final JsonMapper json;
    private final JobHandlerRegistry handlers;
    private final Map<String, JobOwnerPolicy> policies;
    private final JobDefinitionMapper definitions;
    private final JobExecutionMapper executions;
    private final JobDedupMapper dedup;
    private final JobAttemptMapper attempts;
    private final JobPermitMapper permits;
    private final JobLogBuffer logBuffer;
    private final JobOutboxMapper outbox;
    private final JobSettingsService settings;
    private final JobScheduleService schedules;
    private final JobCircuitService circuits;
    private final JobAlertService alerts;

    public JobExecutionKernel(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactions,
            JsonMapper json,
            JobHandlerRegistry handlers,
            Collection<JobOwnerPolicy> policies,
            JobDefinitionMapper definitions,
            JobExecutionMapper executions,
            JobDedupMapper dedup,
            JobAttemptMapper attempts,
            JobPermitMapper permits,
            JobRunLogMapper logs,
            JobOutboxMapper outbox,
            JobSettingsService settings,
            JobScheduleService schedules,
            JobCircuitService circuits,
            JobAlertService alerts) {
        this.jdbc = jdbc;
        this.dispatch = new JobTransactionTemplate(transactions);
        this.worker = new JobTransactionTemplate(transactions);
        this.worker.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
        this.handlers = handlers;
        Map<String, JobOwnerPolicy> indexed = new HashMap<>();
        for (JobOwnerPolicy policy : policies) {
            if (indexed.putIfAbsent(policy.namespace(), policy) != null) {
                throw new IllegalStateException("Duplicate owner policy: " + policy.namespace());
            }
        }
        this.policies = Map.copyOf(indexed);
        this.definitions = definitions;
        this.executions = executions;
        this.dedup = dedup;
        this.attempts = attempts;
        this.permits = permits;
        this.logBuffer = new JobLogBuffer(jdbc, transactions, logs, json);
        this.outbox = outbox;
        this.settings = settings;
        this.schedules = schedules;
        this.circuits = circuits;
        this.alerts = alerts;
    }

    public Receipt enqueue(long definitionId, ManualRequest request) {
        Objects.requireNonNull(request, "request");
        return dispatch.execute(tx -> {
            JobDefinition definition = schedules.lockManualDispatchParents(definitionId);
            LocalDateTime now = now();
            String identity = "MANUAL:" + definitionId + ":" + request.requestId();
            String hash = requestHash(definitionId, request);
            JobDedup previous = one(JobDedup.class, """
                    SELECT * FROM job_dedup WHERE request_identity = ?
                    ORDER BY create_time DESC, id DESC LIMIT 1
                    """, identity);
            if (previous != null) {
                JobExecution prior =
                        previous.getExecutionId() == null ? null : executions.selectById(previous.getExecutionId());
                boolean inWindow = previous.getWindowExpiresAt() == null || now.isBefore(previous.getWindowExpiresAt());
                boolean protectedGeneration =
                        !inWindow && prior != null && !state(prior).terminal();
                if (inWindow || protectedGeneration) {
                    if (!previous.getRequestHash().equals(hash)) {
                        throw new BusinessException(
                                protectedGeneration ? "JOB_REQUEST_ID_ACTIVE" : "JOB_REQUEST_ID_CONFLICT");
                    }
                    return receipt(previous, prior, true, protectedGeneration);
                }
            }
            if (!Objects.equals(definition.getVersion(), request.expectedVersion())) {
                throw new BusinessException("JOB_VERSION_CONFLICT");
            }
            if (!"ACTIVE".equals(definition.getStatus())) {
                throw new BusinessException("JOB_DEFINITION_INACTIVE");
            }
            String generation = UUID.randomUUID().toString();
            JobExecution e = materialize(
                    definition,
                    definitionId,
                    now,
                    now,
                    null,
                    identity + ":" + generation,
                    "MANUAL",
                    request.parameters(),
                    request.policy());
            JobDedup d = new JobDedup();
            d.setKind("MANUAL");
            d.setRequestIdentity(identity);
            d.setRequestHash(hash);
            d.setDedupGeneration(generation);
            d.setExecutionId(e.getId());
            d.setExecutionRef(e.getId().toString());
            d.setExecutionKey(e.getExecutionKey());
            d.setWindowExpiresAt(expiry(now, intValue(object(e.getRetentionSnapshotJson()), "dedupDays", 30, 0, 3650)));
            d.setSummaryJson(write(Map.of("state", e.getState())));
            dedup.insert(d);
            return receipt(d, e, false, false);
        });
    }

    /** A rerun is a fresh manual generation whose immutable business identity comes from the source. */
    Receipt enqueueRetry(long sourceId, RetryRequest request) {
        Objects.requireNonNull(request, "request");
        return dispatch.execute(tx -> {
            JobExecution hint = executions.selectById(sourceId);
            if (hint == null) throw new BusinessException("JOB_EXECUTION_NOT_FOUND");
            JobDefinition definition = schedules.lockManualDispatchParents(hint.getDefinitionId());
            String identity = "MANUAL:" + definition.getId() + ":" + request.requestId();
            String hash = sha256(write(canonicalJson(Map.of(
                    "operation",
                    "RERUN",
                    "definitionId",
                    definition.getId(),
                    "expectedVersion",
                    request.expectedVersion(),
                    "sourceExecutionId",
                    sourceId,
                    "snapshotMode",
                    "SOURCE",
                    "parameters",
                    Map.of(),
                    "policy",
                    Map.of()))));
            LocalDateTime now = now();
            Integer sameIdentity = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM job_dedup WHERE execution_ref=? AND request_identity=?",
                    Integer.class,
                    Long.toString(sourceId),
                    identity);
            String sourceKey = hint.getExecutionKey();
            int generationSeparator = sourceKey.lastIndexOf(':');
            boolean sourceIdentity =
                    generationSeparator > 0 && identity.equals(sourceKey.substring(0, generationSeparator));
            if (sourceIdentity || sameIdentity != null && sameIdentity > 0)
                throw new BusinessException("NEW_REQUEST_ID_REQUIRED");
            JobDedup previous = one(JobDedup.class, """
                    SELECT * FROM job_dedup WHERE request_identity=?
                    ORDER BY create_time DESC,id DESC LIMIT 1
                    """, identity);
            if (previous != null) {
                JobExecution prior =
                        previous.getExecutionId() == null ? null : executions.selectById(previous.getExecutionId());
                boolean inWindow = previous.getWindowExpiresAt() == null || now.isBefore(previous.getWindowExpiresAt());
                boolean protectedGeneration =
                        !inWindow && prior != null && !state(prior).terminal();
                if (inWindow || protectedGeneration) {
                    if (!previous.getRequestHash().equals(hash))
                        throw new BusinessException(
                                protectedGeneration ? "JOB_REQUEST_ID_ACTIVE" : "JOB_REQUEST_ID_CONFLICT");
                    return receipt(previous, prior, true, protectedGeneration);
                }
            }
            JobOwnerPolicy owner = ownerPolicy(definition);
            if (owner != null) owner.lockExecutionParents(identityContext(hint));
            JobExecution source = one(JobExecution.class, EXECUTION_LOCK_SQL, sourceId);
            if (source == null) throw new BusinessException("JOB_EXECUTION_NOT_FOUND");
            if (!Objects.equals(source.getDefinitionId(), definition.getId()))
                throw new BusinessException("JOB_VERSION_CONFLICT");
            if (!Objects.equals(source.getVersion(), request.expectedVersion()))
                throw new BusinessException("JOB_VERSION_CONFLICT");
            if (!Set.of("FAILED", "TIMED_OUT", "CANCELLED", "SKIPPED").contains(source.getState())
                    || Boolean.TRUE.equals(source.getHasPendingEffects()))
                throw new BusinessException("JOB_EXECUTION_NOT_RETRYABLE");
            if (!"ACTIVE".equals(definition.getStatus())) throw new BusinessException("JOB_DEFINITION_INACTIVE");
            if (owner != null && !owner.isAvailable()) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
            Map<String, Object> frozen = object(source.getSnapshotJson());
            handlers.require(handlerType(source)).validate(object(frozen.get("parameters")));
            LocalDateTime deadline = now.plusSeconds(
                    intValue(object(policy(source).get("timeout")), "executionTtlSeconds", 3600, 1, 604800));
            Object businessEnd = frozen.get("businessRunBefore");
            // Older snapshots have no explicit business boundary; their original deadline remains a safe ceiling.
            LocalDateTime boundary = businessEnd == null
                    ? (source.getBusinessDate() == null ? null : source.getDeadlineAt())
                    : dbTime(Instant.parse(businessEnd.toString()));
            if (boundary != null) {
                if (!boundary.isAfter(now)) throw new BusinessException("EXECUTION_EXPIRED");
                deadline = min(deadline, boundary);
            }
            String generation = UUID.randomUUID().toString();
            JobExecution child = new JobExecution();
            child.setDefinitionId(source.getDefinitionId());
            child.setRetryOfExecutionId(sourceId);
            child.setExecutionKey(identity + ":" + generation);
            child.setDedupKind("MANUAL");
            child.setSource("MANUAL");
            child.setBusinessKey(source.getBusinessKey());
            child.setBusinessDate(source.getBusinessDate());
            child.setDefinitionVersion(source.getDefinitionVersion());
            child.setSnapshotJson(source.getSnapshotJson());
            child.setRetentionSnapshotJson(source.getRetentionSnapshotJson());
            child.setPriority(source.getPriority());
            child.setEffectivePriority(source.getPriority());
            child.setScheduledFor(now);
            child.setAvailableAt(now);
            child.setDeadlineAt(deadline);
            persistMaterialized(definition, child, now);
            JobDedup receipt = new JobDedup();
            receipt.setKind("MANUAL");
            receipt.setRequestIdentity(identity);
            receipt.setRequestHash(hash);
            receipt.setDedupGeneration(generation);
            receipt.setExecutionId(child.getId());
            receipt.setExecutionRef(child.getId().toString());
            receipt.setExecutionKey(child.getExecutionKey());
            receipt.setWindowExpiresAt(
                    expiry(now, intValue(object(child.getRetentionSnapshotJson()), "dedupDays", 30, 0, 3650)));
            receipt.setSummaryJson(write(Map.of("state", child.getState())));
            dedup.insert(receipt);
            return receipt(receipt, child, false, false);
        });
    }

    private JobExecution materialize(
            JobDefinition definition,
            long definitionId,
            LocalDateTime scheduledFor,
            LocalDateTime availableAt,
            ScheduleRef trigger,
            String key,
            String source,
            Map<String, Object> override,
            Map<String, Object> policyOverride) {
        LocalDateTime now = now();
        JobOwnerPolicy owner = ownerPolicy(definition);
        if (owner != null && !owner.isAvailable()) {
            throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        }
        JobHandler handler = handlers.require(definition.getHandlerType());
        Map<String, Object> params = merged(object(definition.getParamsJson()), override);
        Map<String, Object> storedPolicy = object(definition.getPolicyJson());
        JobPolicyRules.validatePatch(storedPolicy, false);
        JobPolicyRules.validatePatch(policyOverride, false);
        Map<String, Object> effectivePolicy =
                settings.effectivePolicy(JobPolicyRules.merge(storedPolicy, policyOverride));
        handler.validate(params);
        if (owner != null) {
            owner.validateParameters(params);
        }
        JobOwnerPolicy.Snapshot business = owner == null
                ? new JobOwnerPolicy.Snapshot(Map.of(), null, null, null)
                : owner.freeze(new JobOwnerPolicy.SnapshotRequest(
                        definitionId, definition.getJobCode(), definition.getVersion(), instant(scheduledFor), params));
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.putAll(business.data());
        snapshot.put("definitionId", Long.toString(definitionId));
        snapshot.put("definitionVersion", definition.getVersion());
        snapshot.put("definitionName", definition.getName());
        snapshot.put("jobCode", definition.getJobCode());
        snapshot.put("ownerNamespace", definition.getOwnerNamespace());
        snapshot.put("handlerType", definition.getHandlerType());
        snapshot.put("parameters", params);
        snapshot.put("policy", effectivePolicy);
        if (business.runBefore() != null)
            snapshot.put("businessRunBefore", business.runBefore().toString());
        LocalDateTime deadline = scheduledFor.plusSeconds(
                intValue(object(effectivePolicy.get("timeout")), "executionTtlSeconds", 3600, 1, 604800));
        if (business.runBefore() != null && dbTime(business.runBefore()).isBefore(deadline)) {
            deadline = dbTime(business.runBefore());
        }
        JobExecution e = new JobExecution();
        e.setDefinitionId(definitionId);
        if (trigger != null) {
            e.setTriggerId(trigger.id());
            e.setScheduleVersion(trigger.scheduleVersion());
            e.setCalendarVersion(trigger.calendarVersion());
        }
        e.setExecutionKey(key);
        e.setDedupKind(source);
        e.setSource(source);
        e.setBusinessKey(business.businessKey());
        e.setBusinessDate(business.businessDate());
        e.setDefinitionVersion(definition.getVersion());
        e.setSnapshotJson(write(snapshot));
        e.setRetentionSnapshotJson(write(retention(effectivePolicy)));
        e.setPriority(definition.getPriority());
        e.setEffectivePriority(definition.getPriority());
        e.setScheduledFor(scheduledFor);
        e.setAvailableAt(availableAt);
        e.setDeadlineAt(deadline);
        return persistMaterialized(definition, e, now);
    }

    private JobExecution persistMaterialized(JobDefinition definition, JobExecution e, LocalDateTime now) {
        long definitionId = definition.getId();
        LocalDateTime deadline = e.getDeadlineAt();
        LocalDateTime availableAt = e.getAvailableAt();
        boolean delayed = availableAt.isAfter(now);
        e.setState(delayed ? "SCHEDULED" : "READY");
        e.setWaitKind(delayed ? "SCHEDULE" : "NONE");
        e.setAgingEligible(!delayed && e.getPriority() < 9);
        if (!delayed) {
            e.setReadySince(now);
            if (Boolean.TRUE.equals(e.getAgingEligible())) {
                e.setNextAgeAt(now.plusSeconds(engineInt("agingSeconds", 10, 3600)));
            }
        }
        List<Long> predecessors = List.of();
        if (!deadline.isAfter(now) || !availableAt.isBefore(deadline)) {
            skipped(e, now, "EXPIRED");
        } else if ("SKIP_IF_RUNNING".equals(definition.getConcurrencyPolicy())
                && !activeIds(definitionId).isEmpty()) {
            skipped(e, now, "CONCURRENCY");
        } else if ("REPLACE".equals(definition.getConcurrencyPolicy())) {
            predecessors = cancellationPredecessors(definitionId, now);
            e.setReplacesExecutionIds(write(predecessors));
        }
        executions.insert(e);
        LocalDateTime scheduledFor = e.getScheduledFor();
        JobMetrics.committed(() -> {
            JobMetrics.increment("execution.materialized");
            JobMetrics.interval("dispatch.delay", scheduledFor, now);
        });
        appendLog(e.getId(), null, "DISPATCH", "INFO", "EXECUTION_CREATED", Map.of("state", e.getState()), now);
        if (state(e).terminal()) {
            terminalOutbox(e, e.getState(), "SKIPPED", e.getReasonCode(), now);
        }
        return e;
    }

    public enum ExecutionClass {
        ANY,
        STANDARD,
        BROWSER
    }

    public Optional<Lease> claim(String ownerId) {
        return claim(ownerId, ExecutionClass.ANY);
    }

    public Optional<Lease> claim(String ownerId, ExecutionClass executionClass) {
        Objects.requireNonNull(executionClass, "executionClass");
        bounded(ownerId, "ownerId", 64);
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM job_execution
                WHERE state = 'READY' AND available_at <= CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                 ORDER BY effective_priority DESC, scheduled_for, id LIMIT 100
                """, Long.class);
        for (long id : ids) {
            try {
                Lease claimed = shortTx(() -> claimCandidate(id, ownerId, executionClass));
                if (claimed != null) {
                    return Optional.of(claimed);
                }
            } catch (PessimisticLockingFailureException busy) {
                // A hot parent is not grounds to block unrelated candidates.
            }
        }
        return Optional.empty();
    }

    private Lease claimCandidate(long id, String ownerId, ExecutionClass executionClass) {
        JobExecution candidate = executions.selectById(id);
        if (candidate == null) {
            return null;
        }
        JobDefinition definition = one(JobDefinition.class, DEFINITION_LOCK_NOWAIT_SQL, candidate.getDefinitionId());
        if (definition == null) return null;
        LocalDateTime now = now();
        if (!eligible(candidate, now)) {
            return null;
        }
        if (!"ACTIVE".equals(definition.getStatus())) {
            blockCandidate(id, now, "DEFINITION_PAUSED", false);
            return null;
        }
        JobOwnerPolicy policy = policies.get(definition.getOwnerNamespace());
        if (policy == null && !"system".equals(definition.getOwnerNamespace())
                || policy != null && !policy.isAvailable()) {
            blockCandidate(id, now, "OWNER_UNAVAILABLE", false);
            return null;
        }
        JobHandler handler;
        try {
            handler = handlers.require(handlerType(candidate));
        } catch (JobHandlerRegistry.HandlerUnavailableException unavailable) {
            blockCandidate(id, now, "HANDLER_UNAVAILABLE", false);
            return null;
        }
        boolean browser = handler.capabilities().contains(JobHandler.Capability.BROWSER);
        if (executionClass == ExecutionClass.BROWSER && !browser
                || executionClass == ExecutionClass.STANDARD && browser) return null;
        if (!concurrencyAllows(definition, candidate)) {
            return null;
        }
        LocalDateTime attemptDeadline = min(
                candidate.getDeadlineAt(),
                now.plusSeconds(intValue(object(policy(candidate).get("timeout")), "attemptSeconds", 180, 1, 3600)));
        long epoch = candidate.getOwnerEpoch() + 1;
        var preContext = context(candidate, new Lease(id, 1, ownerId, epoch, instant(attemptDeadline)), false);
        if (policy != null) {
            policy.lockExecutionParents(preContext);
            try {
                policy.checkBeforeExternalAction(preContext);
            } catch (JobGateException gate) {
                blockCandidate(id, now, gate.reasonCode(), false);
                if (gate.authorizationRequired())
                    jdbc.update(
                            "UPDATE job_execution SET state='WAITING_AUTH',next_check_at=? WHERE id=? AND state='BLOCKED'",
                            now.plusSeconds(60),
                            id);
                return null;
            }
        }
        JobCircuitService.Binding circuit = circuitBinding(candidate, definition, preContext);
        List<Resource> resources;
        try {
            resources = lockResources(candidate, handler, false, circuit.probeResourceKey());
        } catch (JobGateException unavailable) {
            blockCandidate(id, now, unavailable.reasonCode(), true);
            return null;
        }
        JobCircuitService.Admission circuitAdmission = circuits.admit(circuit);
        JobExecution current = one(JobExecution.class, EXECUTION_LOCK_SKIP_SQL, id);
        if (!eligible(current, now)) {
            return null;
        }
        if (!circuitAdmission.allowed()) {
            markBlocked(current, now, "CIRCUIT_OPEN", false);
            jdbc.update(
                    "UPDATE job_execution SET next_check_at=? WHERE id=?",
                    circuitAdmission.nextProbeAt() == null ? now.plusSeconds(30) : circuitAdmission.nextProbeAt(),
                    id);
            return null;
        }
        if (!circuitAdmission.probe())
            resources = resources.stream()
                    .filter(resource -> !resource.key().equals(circuit.probeResourceKey()))
                    .toList();
        if (!resourcesAvailable(resources, now)) {
            markBlocked(current, now, "RESOURCE_BUSY", true);
            return null;
        }
        LocalDateTime leaseUntil = now.plusSeconds(engineInt("leaseSeconds", 30, 600));
        int nextAttempt = current.getAttemptCount() + 1;
        JobAttempt a = new JobAttempt();
        a.setExecutionId(id);
        a.setAttemptNo(nextAttempt);
        a.setKind("EXECUTE");
        a.setOwnerId(ownerId);
        a.setOwnerEpoch(epoch);
        a.setState("RUNNING");
        a.setStartedAt(now);
        a.setAttemptDeadlineAt(attemptDeadline);
        a.setCheckpointJson(write(
                Map.of("journalVersion", 1, "pendingEffects", List.of(), "circuit", circuitAdmission.checkpoint())));
        attempts.insert(a);
        jdbc.update("""
                UPDATE job_execution SET state = 'RUNNING', owner_id = ?, owner_epoch = ?, lease_until = ?, heartbeat_at = ?,
                attempt_count = ?, started_at = COALESCE(started_at, ?), next_check_at = NULL, aging_eligible = false,
                next_age_at = NULL, reason_code = NULL, version = version + 1, update_time = ? WHERE id = ?
                """, ownerId, epoch, leaseUntil, now, nextAttempt, now, now, id);
        allocate(resources, id, a.getId(), epoch, leaseUntil, now);
        appendLog(id, a.getId(), "EXECUTION", "INFO", "ATTEMPT_CLAIMED", Map.of("ownerEpoch", epoch), now);
        LocalDateTime readySince = current.getReadySince();
        String metricHandler = handlerType(current);
        JobMetrics.committed(() -> {
            JobMetrics.increment("execution.started", "handlerType", metricHandler);
            JobMetrics.increment("attempts", "family", "EXECUTE");
            JobMetrics.interval("queue.wait", readySince, now, "handlerType", metricHandler);
            if (nextAttempt > 1) JobMetrics.increment("execution.retries", "handlerType", metricHandler);
        });
        return new Lease(id, a.getId(), ownerId, epoch, instant(attemptDeadline));
    }

    private static boolean eligible(JobExecution e, LocalDateTime now) {
        return e != null
                && "READY".equals(e.getState())
                && !e.getAvailableAt().isAfter(now)
                && e.getDeadlineAt().isAfter(now)
                && e.getCancelRequestedAt() == null;
    }

    private boolean concurrencyAllows(JobDefinition definition, JobExecution e) {
        return switch (definition.getConcurrencyPolicy()) {
            case "SERIAL", "SKIP_IF_RUNNING" -> {
                List<Long> head = activeIds(definition.getId());
                yield !head.isEmpty() && head.getFirst().equals(e.getId());
            }
            case "PARALLEL" ->
                jdbc.queryForObject("""
                    SELECT COUNT(*) FROM job_execution WHERE definition_id = ? AND state IN ('RUNNING','UNKNOWN')
                    """, Integer.class, definition.getId()) < definition.getMaxParallel();
            case "REPLACE" ->
                json.readValue(e.getReplacesExecutionIds(), JSON_IDS).stream().allMatch(id -> {
                    JobExecution predecessor = executions.selectById(id);
                    return predecessor == null
                            || state(predecessor).terminal()
                                    && predecessor.getStoppedAt() != null
                                    && !Boolean.TRUE.equals(predecessor.getHasPendingEffects());
                });
            default -> throw new IllegalStateException("Unsupported concurrency policy");
        };
    }

    private List<Long> activeIds(long definitionId) {
        return jdbc.queryForList("""
                SELECT id FROM job_execution
                WHERE definition_id = ?
                  AND state IN ('SCHEDULED','READY','RUNNING','RETRY_WAIT','WAITING_AUTH','BLOCKED','UNKNOWN')
                ORDER BY scheduled_for,id LIMIT 1001
                """, Long.class, definitionId);
    }

    private List<Long> cancellationPredecessors(long definitionId, LocalDateTime now) {
        List<Long> active = activeIds(definitionId);
        if (active.size() > 1_000) {
            throw new BusinessException("JOB_QUEUE_LIMIT");
        }
        var pending = new ArrayList<Long>();
        for (long id : active.stream().sorted().toList()) {
            JobExecution e = one(JobExecution.class, EXECUTION_LOCK_SQL, id);
            if (e == null || state(e).terminal()) {
                continue;
            }
            if ("RUNNING".equals(e.getState()) || "UNKNOWN".equals(e.getState())) {
                jdbc.update("""
                        UPDATE job_execution SET cancel_requested_at = COALESCE(cancel_requested_at, ?),
                        version = version + 1, update_time = ? WHERE id = ?
                        """, now, now, id);
                pending.add(id);
            } else {
                finishUnclaimed(e, "CANCELLED", "REPLACED", now);
            }
        }
        return List.copyOf(pending);
    }

    private void blockCandidate(long id, LocalDateTime now, String reason, boolean aging) {
        JobExecution e = one(JobExecution.class, EXECUTION_LOCK_SKIP_SQL, id);
        if (eligible(e, now)) {
            markBlocked(e, now, reason, aging);
        }
    }

    private void markBlocked(JobExecution e, LocalDateTime now, String reason, boolean aging) {
        jdbc.update(
                """
                UPDATE job_execution SET state = 'BLOCKED', reason_code = ?, next_check_at = ?,
                ready_since = ?, next_age_at = ?, aging_eligible = ?, version = version + 1, update_time = ? WHERE id = ?
                """,
                reason,
                now.plusSeconds(30),
                aging ? e.getReadySince() : null,
                aging ? e.getNextAgeAt() : null,
                aging && Boolean.TRUE.equals(e.getAgingEligible()),
                now,
                e.getId());
    }

    // Lease, effect-journal and maintenance operations share the same transaction and lock helpers below.

    private JobDefinition requireDefinition(long id, boolean lock) {
        JobDefinition definition =
                lock ? one(JobDefinition.class, DEFINITION_LOCK_SQL, id) : definitions.selectById(id);
        if (definition == null) {
            throw new BusinessException(JobError.DEFINITION_NOT_FOUND.code());
        }
        return definition;
    }

    private JobOwnerPolicy ownerPolicy(JobDefinition definition) {
        return policies.get(definition.getOwnerNamespace());
    }

    private void authorize(JobDefinition definition, String action) {
        JobOwnerPolicy policy = ownerPolicy(definition);
        if (policy != null) {
            policy.authorize(action, definition.getId());
        } else if (!"system".equals(definition.getOwnerNamespace())) {
            throw new BusinessException(JobError.OWNER_UNAVAILABLE.code());
        }
    }

    private static ExecutionState state(JobExecution execution) {
        try {
            return ExecutionState.valueOf(execution.getState());
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("Invalid execution state", invalid);
        }
    }

    private String handlerType(JobExecution execution) {
        String type = object(execution.getSnapshotJson()).get("handlerType").toString();
        return type;
    }

    private Map<String, Object> policy(JobExecution execution) {
        return object(object(execution.getSnapshotJson()).get("policy"));
    }

    private Map<String, Object> retention(Map<String, Object> policy) {
        return object(policy.get("retention"));
    }

    private int engineInt(String key, int min, int max) {
        return JobPolicyRules.integer(settings.current().group("engine"), key, min, max);
    }

    private JobContext context(JobExecution execution, Lease lease, boolean reconciliation) {
        Map<String, Object> snapshot = object(execution.getSnapshotJson());
        Map<String, Object> parameters = object(snapshot.get("parameters"));
        return new JobContext(
                execution.getId(),
                lease.attemptId(),
                lease.epoch(),
                lease.deadline(),
                parameters,
                snapshot,
                reconciliation,
                new KernelControl(lease, reconciliation));
    }

    private JobResult resultFor(JobResult result) {
        return result;
    }

    private static int intValue(Map<String, Object> values, String key, int fallback, int min, int max) {
        Object value = values.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Number number)) throw new BusinessException("JOB_CONFIGURATION_FIELD");
        int parsed = number.intValue();
        if (parsed < min || parsed > max) throw new BusinessException("JOB_CONFIGURATION_RANGE");
        return parsed;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> object(String jsonValue) {
        if (jsonValue == null || jsonValue.isBlank()) return Map.of();
        try {
            return object(json.readValue(jsonValue, JSON_OBJECT));
        } catch (RuntimeException invalid) {
            throw new BusinessException("JOB_CONFIGURATION_JSON");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> object(Object value) {
        if (value == null) return Map.of();
        if (!(value instanceof Map<?, ?> map)) throw new BusinessException("JOB_CONFIGURATION_JSON");
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private Map<String, Object> merged(Map<String, Object> first, Map<String, Object> second) {
        Map<String, Object> result = new LinkedHashMap<>(first == null ? Map.of() : first);
        if (second != null) result.putAll(second);
        return Map.copyOf(result);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value == null ? Map.of() : value);
        } catch (RuntimeException failure) {
            throw new BusinessException("JOB_CONFIGURATION_JSON");
        }
    }

    private LocalDateTime now() {
        LocalDateTime result = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        return Objects.requireNonNull(result, "database clock");
    }

    private static Instant instant(LocalDateTime value) {
        return value.toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime dbTime(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static LocalDateTime min(LocalDateTime left, LocalDateTime right) {
        return left.isBefore(right) ? left : right;
    }

    private static LocalDateTime expiry(LocalDateTime now, int days) {
        return days == 0 ? null : now.plusDays(days);
    }

    private String requestHash(long definitionId, ManualRequest request) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("operation", "MANUAL");
        canonical.put("definitionId", definitionId);
        canonical.put("expectedVersion", request.expectedVersion());
        canonical.put("parameters", request.parameters() == null ? Map.of() : new TreeMap<>(request.parameters()));
        canonical.put("policy", request.policy() == null ? Map.of() : new TreeMap<>(request.policy()));
        return sha256(write(canonicalJson(canonical)));
    }

    private static Object canonicalJson(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, entry) -> sorted.put(String.valueOf(key), canonicalJson(entry)));
            return sorted;
        }
        if (value instanceof Collection<?> list)
            return list.stream().map(JobExecutionKernel::canonicalJson).toList();
        if (value instanceof Number number) return new BigDecimal(number.toString()).stripTrailingZeros();
        return value;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Receipt receipt(JobDedup dedup, JobExecution execution, boolean duplicate, boolean protectedGeneration) {
        ExecutionState retainedState = execution == null
                ? ExecutionState.valueOf(
                        String.valueOf(object(dedup.getSummaryJson()).get("state")))
                : state(execution);
        return new Receipt(
                dedup.getExecutionRef(),
                dedup.getExecutionKey(),
                dedup.getDedupGeneration(),
                dedup.getWindowExpiresAt() == null ? null : instant(dedup.getWindowExpiresAt()),
                protectedGeneration,
                execution != null,
                duplicate,
                retainedState);
    }

    private <T> T one(Class<T> type, String sql, Object... args) {
        List<T> values = jdbc.query(sql, BeanPropertyRowMapper.newInstance(type), args);
        return values.isEmpty() ? null : values.getFirst();
    }

    private <T> T shortTx(Supplier<T> action) {
        try {
            return worker.execute(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '50ms'");
                jdbc.execute("SET LOCAL statement_timeout = '500ms'");
                return action.get();
            });
        } catch (DataAccessException failure) {
            // Spring's fallback translator can leave PostgreSQL lock_not_available uncategorized.
            // Preserve the shared scanner contract only for that SQL state; other failures remain visible.
            if (failure.getMostSpecificCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                throw new CannotAcquireLockException("Job parent lock is busy", failure);
            }
            throw failure;
        }
    }

    private static void bounded(String value, String name, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new IllegalArgumentException(name + " is invalid");
        }
    }

    public boolean materializeDependency(
            String eventId, long triggerId, int subscriptionVersion, Map<String, Object> parameters) {
        return dispatch.execute(tx -> {
            JobTrigger trigger = schedules.lockedTrigger(triggerId);
            if (!"DEPENDENCY".equals(trigger.getType())
                    || !"ACTIVE".equals(trigger.getStatus())
                    || trigger.getSubscriptionVersion() != subscriptionVersion) return false;
            JobDefinition definition = requireDefinition(trigger.getDefinitionId(), true);
            LocalDateTime now = now();
            String key = "DEPENDENCY:" + triggerId + ":" + subscriptionVersion + ":" + eventId;
            if (!jdbc.queryForList("SELECT id FROM job_execution WHERE execution_key=?", Long.class, key)
                    .isEmpty()) return true;
            JobExecution execution = materialize(
                    definition,
                    definition.getId(),
                    now,
                    now,
                    new ScheduleRef(triggerId, trigger.getScheduleVersion(), trigger.getCalendarVersion()),
                    key,
                    "DEPENDENCY",
                    parameters,
                    null);
            JobDedup receipt = new JobDedup();
            receipt.setKind("DEPENDENCY");
            receipt.setRequestIdentity(key);
            receipt.setRequestHash(sha256(key));
            receipt.setDedupGeneration(Integer.toString(subscriptionVersion));
            receipt.setExecutionId(execution.getId());
            receipt.setExecutionRef(execution.getId().toString());
            receipt.setExecutionKey(key);
            receipt.setSummaryJson(write(Map.of("state", execution.getState())));
            dedup.insert(receipt);
            return true;
        });
    }

    public int materializeDue(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid trigger scan batch");
        List<Long> candidates = jdbc.queryForList("""
                SELECT t.id FROM job_trigger t JOIN job_definition d ON d.id=t.definition_id
                WHERE (t.status='ACTIVE' AND d.status='ACTIVE'
                       AND t.next_fire_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                   OR (t.type='FIXED_DELAY' AND t.delay_pending=TRUE AND t.status IN ('ACTIVE','PAUSED')
                       AND EXISTS(SELECT 1 FROM job_execution e
                                  WHERE e.id::text=t.last_execution_ref
                                    AND e.state IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED')))
                ORDER BY t.next_fire_at NULLS FIRST,t.id LIMIT ?
                """, Long.class, limit);
        int total = 0;
        for (long id : candidates) {
            try {
                total += shortTx(() -> materializeTrigger(id));
            } catch (PessimisticLockingFailureException busy) {
                /* A busy parent never stalls another trigger. */
            }
        }
        return total;
    }

    private int materializeTrigger(long id) {
        JobTrigger hint = schedules.requireTrigger(id);
        JobDefinition definitionHint = definitions.selectById(hint.getDefinitionId());
        if (definitionHint == null) return 0;
        schedules.graphLock(definitionHint.getOwnerNamespace(), false);
        if (hint.getCalendarId() != null) schedules.calendarLock(hint.getCalendarId(), false);
        JobDefinition definition = requireDefinition(hint.getDefinitionId(), true);
        JobTrigger trigger = schedules.lockedTrigger(id);
        if (!Objects.equals(hint.getCalendarId(), trigger.getCalendarId()))
            throw new IllegalStateException("Schedule reference changed; retry parent locks");
        if (trigger.getCalendarId() != null) {
            if (!Boolean.TRUE.equals(
                    schedules.requireCalendar(trigger.getCalendarId()).getEnabled())) return 0;
            jdbc.queryForList("SELECT id FROM job_calendar WHERE id=? FOR SHARE", Long.class, trigger.getCalendarId());
        }
        if (Boolean.TRUE.equals(trigger.getDelayPending())) {
            if (trigger.getLastExecutionRef() == null) return 0;
            JobExecution previous = executions.selectById(Long.parseLong(trigger.getLastExecutionRef()));
            if (previous != null && state(previous).terminal()) schedules.executionTerminal(previous);
            return 0;
        }
        LocalDateTime now = now();
        if (!"ACTIVE".equals(definition.getStatus())
                || !"ACTIVE".equals(trigger.getStatus())
                || trigger.getNextFireAt() == null
                || trigger.getNextFireAt().isAfter(now)) return 0;
        JobOwnerPolicy owner = ownerPolicy(definition);
        if (owner != null && !owner.isAvailable()) return 0;
        if (owner == null && !"system".equals(definition.getOwnerNamespace())) return 0;
        if ("DEPENDENCY".equals(trigger.getType())) return 0;
        List<LocalDateTime> due = new ArrayList<>();
        LocalDateTime cursor = trigger.getNextFireAt();
        int excluded = 0;
        int scanned = 0;
        while (cursor != null && !cursor.isAfter(now) && scanned++ < 1000) {
            if (trigger.getStartAt() != null && cursor.isBefore(trigger.getStartAt())) {
                cursor = schedules.next(trigger, cursor);
                continue;
            }
            if (trigger.getEndAt() != null && cursor.isAfter(trigger.getEndAt())) {
                cursor = null;
                break;
            }
            boolean allowed = schedules.allowed(trigger.getCalendarId(), cursor);
            if (allowed || "ONCE".equals(trigger.getType())) due.add(cursor);
            else excluded++;
            if ("FIXED_DELAY".equals(trigger.getType())) {
                if (!allowed) {
                    cursor = schedules.legalNext(trigger, cursor);
                    if (cursor != null && !cursor.isAfter(now)) due.add(cursor);
                }
                break;
            }
            cursor = schedules.next(trigger, cursor);
        }
        var plan = new com.astral.job.schedule.JobTriggerPlanner()
                .applyMisfire(
                        due.stream().map(JobExecutionKernel::instant).toList(),
                        instant(now),
                        Duration.ofSeconds(trigger.getMisfireGraceSeconds()),
                        MisfirePolicy.valueOf(trigger.getMisfirePolicy()),
                        trigger.getCatchUpLimit(),
                        Duration.ofSeconds(trigger.getCatchUpAgeSeconds()));
        List<Instant> selected = new ArrayList<>(plan.materialize());
        boolean forceMisfire = selected.isEmpty()
                && !due.isEmpty()
                && ("ONCE".equals(trigger.getType()) || "FIXED_DELAY".equals(trigger.getType()));
        if (forceMisfire) selected.add(instant(due.getFirst()));
        int created = 0;
        for (Instant scheduled : selected) {
            String key = "SCHEDULE:" + id + ":" + trigger.getScheduleVersion() + ":" + scheduled;
            List<Long> existing =
                    jdbc.queryForList("SELECT id FROM job_execution WHERE execution_key=?", Long.class, key);
            if (!existing.isEmpty()) continue;
            LocalDateTime planned = dbTime(scheduled);
            LocalDateTime available = planned.plusSeconds(
                    trigger.getJitterSeconds() == 0
                            ? 0
                            : java.util.concurrent.ThreadLocalRandom.current()
                                    .nextLong(trigger.getJitterSeconds() + 1L));
            LocalDateTime nextPoint = "FIXED_DELAY".equals(trigger.getType()) ? null : schedules.next(trigger, planned);
            if (nextPoint != null && !available.isBefore(nextPoint)) available = nextPoint.minusNanos(1000);
            JobExecution execution = materialize(
                    definition,
                    definition.getId(),
                    planned,
                    available,
                    new ScheduleRef(id, trigger.getScheduleVersion(), trigger.getCalendarVersion()),
                    key,
                    "SCHEDULE",
                    null,
                    null);
            JobDedup receipt = new JobDedup();
            receipt.setKind("SCHEDULE");
            receipt.setRequestIdentity(key);
            receipt.setRequestHash(sha256(key));
            receipt.setDedupGeneration(trigger.getScheduleVersion().toString());
            receipt.setExecutionId(execution.getId());
            receipt.setExecutionRef(execution.getId().toString());
            receipt.setExecutionKey(key);
            receipt.setSummaryJson(write(Map.of("state", execution.getState())));
            dedup.insert(receipt);
            boolean calendarExcluded = !schedules.allowed(trigger.getCalendarId(), planned);
            if ((forceMisfire || calendarExcluded) && !state(execution).terminal()) {
                finishUnclaimed(execution, "SKIPPED", calendarExcluded ? "CALENDAR_EXCLUDED" : "MISFIRE", now);
                execution.setState("SKIPPED");
                execution.setFinishedAt(now);
            }
            if ("FIXED_DELAY".equals(trigger.getType())) {
                jdbc.update(
                        "UPDATE job_trigger SET last_execution_ref=?,delay_pending=TRUE,next_fire_at=NULL,last_materialized_at=?,version=version+1,update_time=? WHERE id=?",
                        execution.getId().toString(),
                        now,
                        now,
                        id);
                if (state(execution).terminal()) schedules.executionTerminal(execution);
            }
            created++;
        }
        if (!"FIXED_DELAY".equals(trigger.getType())) {
            boolean complete = "ONCE".equals(trigger.getType()) || cursor == null;
            jdbc.update(
                    "UPDATE job_trigger SET next_fire_at=?,status=?,last_materialized_at=?,misfire_summary_json=?,version=version+1,update_time=? WHERE id=?",
                    complete ? null : cursor,
                    complete ? "COMPLETED" : trigger.getStatus(),
                    now,
                    write(Map.of(
                            "skippedCount",
                            plan.skippedCount(),
                            "calendarExcluded",
                            excluded,
                            "materialized",
                            created,
                            "scanLimited",
                            scanned >= 1000)),
                    now,
                    id);
        } else if (selected.isEmpty()) {
            jdbc.update(
                    "UPDATE job_trigger SET next_fire_at=?,misfire_summary_json=?,version=version+1,update_time=? WHERE id=?",
                    cursor,
                    write(Map.of("calendarExcluded", excluded, "materialized", created)),
                    now,
                    id);
        }
        return created;
    }

    /** Persistent maintenance is independent from the business worker queue. A scan never submits network I/O. */
    public int maintain(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Maintenance batch must be in [1,1000]");
        List<Long> ids = jdbc.queryForList("""
                SELECT e.id FROM job_execution e
                WHERE (e.state='RUNNING'
                       AND (e.lease_until<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            OR e.deadline_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            OR EXISTS(SELECT 1 FROM job_attempt a
                                      WHERE a.execution_id=e.id AND a.state='RUNNING'
                                        AND a.attempt_deadline_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')))
                   OR (e.state IN ('SCHEDULED','RETRY_WAIT','BLOCKED','WAITING_AUTH','READY')
                       AND (e.deadline_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            OR e.cancel_requested_at IS NOT NULL
                            OR (e.state IN ('SCHEDULED','RETRY_WAIT')
                                AND e.available_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                            OR (e.state IN ('BLOCKED','WAITING_AUTH')
                                AND e.next_check_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')))
                   OR (e.aging_eligible=TRUE AND e.next_age_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                ORDER BY e.id LIMIT ?
                """, Long.class, limit);
        int processed = 0;
        for (long id : ids) {
            try {
                if (Boolean.TRUE.equals(shortTx(() -> maintainCandidate(id)))) processed++;
            } catch (PessimisticLockingFailureException busy) {
                // The next independent candidate can progress while this parent is busy.
            }
        }
        return processed + logBuffer.expireOpenTerminal(limit);
    }

    private boolean maintainCandidate(long id) {
        JobExecution observed = executions.selectById(id);
        if (observed == null) return false;
        JobDefinition definition = requireDefinition(observed.getDefinitionId(), true);
        JobOwnerPolicy owner = ownerPolicy(definition);
        if (owner != null)
            owner.lockExecutionParents(context(
                    observed,
                    new Lease(
                            id,
                            1,
                            "maintenance",
                            Math.max(1, observed.getOwnerEpoch()),
                            instant(observed.getDeadlineAt())),
                    false));
        JobCircuitService.Binding maintenanceCircuit = null;
        if ("RUNNING".equals(observed.getState())) {
            maintenanceCircuit = circuitBinding(observed, definition, identityContext(observed));
            circuits.lockProbeResource(maintenanceCircuit);
            circuits.lock(maintenanceCircuit);
        }
        JobExecution current = one(JobExecution.class, EXECUTION_LOCK_SKIP_SQL, id);
        if (current == null || state(current).terminal() || "UNKNOWN".equals(current.getState())) return false;
        LocalDateTime now = now();
        if ("RUNNING".equals(current.getState())) {
            JobAttempt attempt = one(
                    JobAttempt.class,
                    "SELECT * FROM job_attempt WHERE execution_id = ? AND kind='EXECUTE' AND state='RUNNING' ORDER BY attempt_no DESC LIMIT 1 FOR UPDATE",
                    id);
            boolean expired = current.getLeaseUntil() == null
                    || !current.getLeaseUntil().isAfter(now)
                    || !current.getDeadlineAt().isAfter(now)
                    || attempt != null && !attempt.getAttemptDeadlineAt().isAfter(now);
            if (!expired) return false;
            if (attempt != null && maintenanceCircuit != null)
                circuits.probeOwnerLost(maintenanceCircuit, object(attempt.getCheckpointJson()));
            boolean pending = Boolean.TRUE.equals(current.getHasPendingEffects())
                    || attempt != null
                            && parseEffects(attempt.getCheckpointJson()).stream()
                                    .anyMatch(effect -> !isConfirmed(effect.status()));
            jdbc.update(
                    """
                    UPDATE job_execution SET state='UNKNOWN', reason_code=?, owner_epoch=owner_epoch+1,
                    owner_id=NULL, lease_until=NULL, heartbeat_at=NULL, aging_eligible=FALSE, next_age_at=NULL,
                    reconcile_mode='AUTO', next_reconcile_at=?, reconcile_deadline_at=COALESCE(reconcile_deadline_at,?),
                    log_state='INCOMPLETE', version=version+1, update_time=? WHERE id=?
                    """,
                    pending ? "EFFECT_UNKNOWN" : "STOP_UNCONFIRMED",
                    now.plusSeconds(30),
                    now.plusHours(engineInt("reconcileWindowHours", 1, 168)),
                    now,
                    id);
            if (attempt != null)
                jdbc.update(
                        "UPDATE job_attempt SET state=?,finished_at=?,error_code=?,version=version+1,update_time=? WHERE id=?",
                        pending ? "UNKNOWN" : "LOST",
                        now,
                        pending ? "EFFECT_UNKNOWN" : "STOP_UNCONFIRMED",
                        now,
                        attempt.getId());
            jdbc.update("""
                    UPDATE job_permit
                    SET state='QUARANTINED',reason='STOP_UNCONFIRMED',version=version+1,update_time=?
                    WHERE execution_id=? AND state='ACTIVE'
                    """, now, id);
            appendLog(
                    id,
                    null,
                    "RECOVERY",
                    "WARN",
                    "LOG_GAP",
                    Map.of("lostCount", "unknown", "reason", "OWNER_LOST"),
                    now);
            return true;
        }
        if (current.getCancelRequestedAt() != null || !current.getDeadlineAt().isAfter(now)) {
            finishUnclaimed(
                    current,
                    current.getCancelRequestedAt() != null ? "CANCELLED" : "SKIPPED",
                    current.getCancelRequestedAt() != null ? "CANCEL_REQUESTED" : "EXPIRED",
                    now);
            return true;
        }
        String gate = null;
        if (!"ACTIVE".equals(definition.getStatus())) gate = "DEFINITION_PAUSED";
        else if (owner == null && !"system".equals(definition.getOwnerNamespace())
                || owner != null && !owner.isAvailable()) gate = "OWNER_UNAVAILABLE";
        else {
            try {
                handlers.require(handlerType(current));
                if (owner != null)
                    owner.checkBeforeExternalAction(context(
                            current,
                            new Lease(
                                    id,
                                    1,
                                    "maintenance",
                                    Math.max(1, current.getOwnerEpoch()),
                                    instant(current.getDeadlineAt())),
                            false));
            } catch (JobHandlerRegistry.HandlerUnavailableException unavailable) {
                gate = "HANDLER_UNAVAILABLE";
            } catch (JobGateException unavailable) {
                gate = unavailable.reasonCode();
            }
        }
        if (gate != null) {
            if ("WAITING_AUTH".equals(current.getState())) {
                // The state machine has no WAITING_AUTH -> BLOCKED edge: an execution waiting for
                // authorization keeps waiting while any gate is unmet, maintenance reschedules the local
                // check, and only authorization completion (restore) or expiry (SKIPPED) ends the wait.
                jdbc.update("""
                        UPDATE job_execution
                        SET next_check_at=?, version=version+1, update_time=?
                        WHERE id=? AND state='WAITING_AUTH' AND version=?
                        """, now.plusSeconds(60), now, current.getId(), current.getVersion());
                return true;
            }
            markBlocked(current, now, gate, false);
            return true;
        }
        boolean future = current.getAvailableAt().isAfter(now);
        String next = future ? "RETRY".equals(current.getWaitKind()) ? "RETRY_WAIT" : "SCHEDULED" : "READY";
        LocalDateTime readySince = future ? null : current.getReadySince() == null ? now : current.getReadySince();
        int effective = future
                ? current.getPriority()
                : Math.min(
                        9,
                        current.getPriority()
                                + (int) Math.max(
                                        0,
                                        Duration.between(readySince, now).toSeconds()
                                                / engineInt("agingSeconds", 10, 3600)));
        jdbc.update(
                """
                UPDATE job_execution SET state=?, reason_code=NULL, next_check_at=NULL, ready_since=?,
                effective_priority=?, aging_eligible=?, next_age_at=?, version=version+1,update_time=? WHERE id=?
                """,
                next,
                readySince,
                effective,
                !future && effective < 9,
                !future && effective < 9
                        ? readySince.plusSeconds(
                                (effective - current.getPriority() + 1L) * engineInt("agingSeconds", 10, 3600))
                        : null,
                now,
                id);
        return true;
    }

    /** Runs an already claimed capability. The caller must keep heartbeat alive while this method is in flight. */
    /** Frozen identity only; this capability cannot pass a live execution fence. */
    public void lockCommandCoordination(JobExecution execution) {
        schedules.lockExecutionCoordination(execution);
    }

    public void lockCommandTrigger(JobExecution execution) {
        schedules.lockExecutionTrigger(execution);
    }

    public void cancelWaitingInTransaction(long id) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Cancellation requires parent transaction");
        JobExecution execution = one(JobExecution.class, EXECUTION_LOCK_SQL, id);
        if (execution == null) throw new BusinessException(JobError.EXECUTION_NOT_FOUND.code());
        if (state(execution).terminal()) return;
        if ("RUNNING".equals(execution.getState())
                || "UNKNOWN".equals(execution.getState())
                || Boolean.TRUE.equals(execution.getHasPendingEffects()))
            throw new IllegalStateException("An in-flight or unresolved execution cannot be directly terminalized");
        LocalDateTime now = now();
        jdbc.update("UPDATE job_execution SET cancel_requested_at=COALESCE(cancel_requested_at,?) WHERE id=?", now, id);
        finishUnclaimed(execution, "CANCELLED", "CANCEL_REQUESTED", now);
    }

    public JobContext identityContext(JobExecution execution) {
        return context(
                execution,
                new Lease(
                        execution.getId(),
                        1,
                        "identity-only",
                        Math.max(1, execution.getOwnerEpoch()),
                        instant(execution.getDeadlineAt())),
                false);
    }

    /** Called only after an admin command has acquired Definition/domain/Execution locks. */
    public void resolveInTransaction(long id, String resolution, List<String> evidenceRefs) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Resolution requires command transaction");
        JobExecution execution = one(JobExecution.class, EXECUTION_LOCK_SQL, id);
        if (execution == null) throw new BusinessException(JobError.EXECUTION_NOT_FOUND.code());
        LocalDateTime now = now();
        if (!"UNKNOWN".equals(execution.getState()) || execution.getStoppedAt() == null)
            throw new BusinessException("JOB_STOP_PROOF_REQUIRED");
        if (execution.getReconcileLeaseUntil() != null
                && execution.getReconcileLeaseUntil().isAfter(now)) throw new BusinessException("JOB_RECONCILE_BUSY");
        if (!List.of("CONFIRMED_SUCCESS", "CONFIRMED_NOT_DONE").contains(resolution)
                || evidenceRefs == null
                || evidenceRefs.isEmpty()) throw new IllegalArgumentException("Resolution evidence required");
        List<JobAttempt> sources = jdbc.query(
                "SELECT * FROM job_attempt WHERE execution_id=? ORDER BY id LIMIT 1001 FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobAttempt.class),
                id);
        if (sources.size() > 1000) throw new IllegalStateException("Resolution journal budget exceeded");
        for (JobAttempt source : sources)
            if ("RECONCILE".equals(source.getKind())
                    && ("RUNNING".equals(source.getState())
                            || "RECONCILER_STOP_UNCONFIRMED".equals(source.getErrorCode())
                                    && "UNKNOWN".equals(source.getState())))
                throw new BusinessException("JOB_RECONCILE_BUSY");
        Integer queryPermits = jdbc.queryForObject("""
                SELECT COUNT(*) FROM job_permit p JOIN job_attempt a ON a.id=p.attempt_id
                WHERE p.execution_id=? AND a.kind='RECONCILE' AND p.state IN ('ACTIVE','QUARANTINED')
                """, Integer.class, id);
        if (queryPermits != null && queryPermits > 0) throw new BusinessException("JOB_RECONCILE_BUSY");
        boolean success = "CONFIRMED_SUCCESS".equals(resolution);
        Map<String, Object> evidence = Map.of(
                "resolution",
                resolution,
                "evidenceRefs",
                List.copyOf(evidenceRefs),
                "stopConfirmedAt",
                instant(execution.getStoppedAt()).toString());
        for (JobAttempt source : sources)
            if ("EXECUTE".equals(source.getKind())) {
                List<EffectEntry> entries = parseEffects(source.getCheckpointJson()).stream()
                        .map(effect -> isConfirmed(effect.status())
                                ? effect
                                : new EffectEntry(
                                        effect.effectId(),
                                        effect.stepId(),
                                        effect.kind(),
                                        success ? "CONFIRMED_SUCCESS" : "CONFIRMED_FAILURE",
                                        effect.journalReference(),
                                        evidence))
                        .toList();
                Map<String, Object> checkpoint = new LinkedHashMap<>(object(source.getCheckpointJson()));
                checkpoint.put("pendingEffects", entries);
                jdbc.update(
                        "UPDATE job_attempt SET checkpoint_json=?,update_time=?,version=version+1 WHERE id=?",
                        write(checkpoint),
                        now,
                        source.getId());
            }
        JobAttempt attempt = new JobAttempt();
        attempt.setExecutionId(id);
        attempt.setAttemptNo(execution.getAttemptCount() + 1);
        attempt.setKind("RECONCILE");
        attempt.setOwnerId("manual-resolution");
        attempt.setOwnerEpoch(execution.getReconcileEpoch() + 1);
        attempt.setState("SUCCEEDED");
        attempt.setStartedAt(now);
        attempt.setFinishedAt(now);
        attempt.setAttemptDeadlineAt(now);
        attempt.setErrorCode(resolution);
        attempt.setCheckpointJson(write(Map.of("evidence", evidence)));
        attempts.insert(attempt);
        JobResult result = new JobResult(
                success ? JobResult.Outcome.SUCCESS : JobResult.Outcome.FINAL_FAILURE,
                resolution,
                null,
                null,
                Map.of(),
                evidence);
        handlers.require(handlerType(execution))
                .persistResolution(
                        context(
                                execution,
                                new Lease(
                                        id,
                                        attempt.getId(),
                                        attempt.getOwnerId(),
                                        attempt.getOwnerEpoch(),
                                        instant(now)),
                                true),
                        result);
        String next = success
                ? "SUCCEEDED"
                : execution.getCancelRequestedAt() != null
                        ? "CANCELLED"
                        : !execution.getDeadlineAt().isAfter(now) ? "TIMED_OUT" : "FAILED";
        jdbc.update("""
                UPDATE job_execution
                SET state=?,outcome=?,reason_code=?,result_json=?,has_pending_effects=FALSE,finished_at=?,
                    reconcile_owner=NULL,reconcile_lease_until=NULL,reconcile_epoch=reconcile_epoch+1,
                    reconcile_mode='NONE',next_reconcile_at=NULL,attempt_count=attempt_count+1,
                    version=version+1,update_time=?
                WHERE id=?
                """, next, success ? "SUCCESS" : next, resolution, write(evidence), now, now, id);
        jdbc.update(
                "UPDATE job_permit SET state='RELEASED',released_at=?,reason=?,version=version+1,update_time=? WHERE execution_id=? AND state IN ('ACTIVE','QUARANTINED')",
                now,
                resolution,
                now,
                id);
        appendLog(
                id,
                attempt.getId(),
                "RESOLUTION",
                "WARN",
                "MANUAL_RESOLUTION",
                Map.of("resolution", resolution, "evidenceRefs", evidenceRefs),
                now);
        terminalOutbox(execution, next, result.outcome().name(), resolution, now);
    }

    public JobContext contextFor(Lease lease) {
        return owned(lease, false, current -> context(current, lease, false));
    }

    public JobResult execute(Lease lease) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("A worker cannot execute external I/O inside a transaction");
        }
        JobExecution execution = executions.selectById(lease.executionId());
        if (execution == null) throw new BusinessException(JobError.EXECUTION_NOT_FOUND.code());
        JobContext context = context(execution, lease, false);
        JobResult result;
        try {
            context.checkActive();
            result = handlers.require(handlerType(execution)).execute(context);
        } catch (Exception failure) {
            boolean unknown = !context.pendingEffects().isEmpty();
            result = new JobResult(
                    unknown
                            ? JobResult.Outcome.UNKNOWN
                            : failure instanceof JobGateException gate
                                    ? gate.authorizationRequired()
                                            ? JobResult.Outcome.AUTH_REQUIRED
                                            : JobResult.Outcome.BLOCKED
                                    : failure instanceof org.springframework.dao.TransientDataAccessException
                                            ? JobResult.Outcome.RETRYABLE_FAILURE
                                            : JobResult.Outcome.FINAL_FAILURE,
                    unknown
                            ? "EFFECT_UNKNOWN"
                            : failure instanceof JobGateException gate
                                    ? gate.reasonCode()
                                    : failure instanceof org.springframework.dao.TransientDataAccessException
                                            ? "DATABASE_BUSY"
                                            : "HANDLER_EXCEPTION",
                    failure instanceof org.springframework.dao.TransientDataAccessException ? "DATABASE" : "HANDLER",
                    null,
                    Map.of(),
                    Map.of(
                            "classified",
                            unknown
                                    ? "UNKNOWN"
                                    : failure instanceof org.springframework.dao.TransientDataAccessException
                                            ? "DATABASE_BUSY"
                                            : "HANDLER_EXCEPTION"));
        }
        complete(lease, result);
        return result;
    }

    public Optional<JobResult> runOnce(String ownerId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("A worker cannot execute external I/O inside a transaction");
        }
        return claim(ownerId).map(this::execute);
    }

    /** Revokes this node's ability after its shutdown budget; does not assert physical stop. */
    public void abandon(Lease lease) {
        shortTx(() -> {
            jdbc.update("""
                    UPDATE job_execution
                    SET lease_until=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',version=version+1,
                        update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE id=? AND owner_id=? AND owner_epoch=? AND state='RUNNING'
                    """, lease.executionId(), lease.ownerId(), lease.epoch());
            return null;
        });
        shortTx(() -> maintainCandidate(lease.executionId()));
    }

    public void heartbeat(Lease lease) {
        shortTx(() -> {
            LocalDateTime now = now();
            int changed = jdbc.update(
                    """
                    UPDATE job_execution
                    SET lease_until = ?, heartbeat_at = ?, version = version + 1, update_time = ?
                    WHERE id = ? AND state = 'RUNNING' AND owner_id = ? AND owner_epoch = ?
                      AND lease_until > CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    """,
                    now.plusSeconds(engineInt("leaseSeconds", 30, 600)),
                    now,
                    now,
                    lease.executionId(),
                    lease.ownerId(),
                    lease.epoch());
            if (changed != 1) throw new BusinessException(JobError.LEASE_LOST.code());
            int attemptChanged = jdbc.update(
                    "UPDATE job_attempt SET update_time = ? WHERE id = ? AND execution_id = ? AND owner_id = ? AND owner_epoch = ? AND state = 'RUNNING'",
                    now,
                    lease.attemptId(),
                    lease.executionId(),
                    lease.ownerId(),
                    lease.epoch());
            if (attemptChanged != 1) throw new BusinessException(JobError.LEASE_LOST.code());
            jdbc.update(
                    """
                    UPDATE job_permit
                    SET lease_until = ?, update_time = ?, version = version + 1
                    WHERE execution_id = ? AND attempt_id = ? AND owner_epoch = ? AND state = 'ACTIVE'
                    """,
                    now.plusSeconds(engineInt("leaseSeconds", 30, 600)),
                    now,
                    lease.executionId(),
                    lease.attemptId(),
                    lease.epoch());
            return null;
        });
    }

    public void complete(Lease lease, JobResult result) {
        Objects.requireNonNull(result, "result");
        owned(lease, false, execution -> {
            LocalDateTime now = now();
            JobAttempt attempt = attempts.selectById(lease.attemptId());
            List<EffectEntry> journal = parseEffects(attempt.getCheckpointJson());
            boolean pending = journal.stream().anyMatch(effect -> !isConfirmed(effect.status()));
            boolean unknown = pending || result.outcome() == JobResult.Outcome.UNKNOWN;
            JobResult effective = unknown && result.outcome() != JobResult.Outcome.UNKNOWN
                    ? new JobResult(
                            JobResult.Outcome.UNKNOWN,
                            "EFFECT_UNKNOWN",
                            "EFFECT_UNKNOWN",
                            null,
                            result.checkpoint(),
                            result.evidence())
                    : result;
            String next = switch (effective.outcome()) {
                case SUCCESS, ALREADY_DONE -> "SUCCEEDED";
                case RETRYABLE_FAILURE -> "RETRY_WAIT";
                case AUTH_REQUIRED -> "WAITING_AUTH";
                case BLOCKED -> "BLOCKED";
                case YIELD -> "SCHEDULED";
                case FINAL_FAILURE -> "FAILED";
                case UNKNOWN -> "UNKNOWN";
            };
            LocalDateTime available = execution.getAvailableAt();
            int retries = execution.getRetryCount();
            if (!unknown && !"SUCCEEDED".equals(next)) {
                if (execution.getCancelRequestedAt() != null) next = "CANCELLED";
                else if (!execution.getDeadlineAt().isAfter(now)) next = "TIMED_OUT";
                else if ("RETRY_WAIT".equals(next)) {
                    Map<String, Object> retry = object(policy(execution).get("retry"));
                    int maxAttempts = intValue(retry, "maxAttempts", 3, 1, 10);
                    int base = intValue(retry, "baseSeconds", 30, 1, 86400);
                    int ceiling = intValue(retry, "maxSeconds", 600, base, 86400);
                    String strategy = String.valueOf(retry.getOrDefault("strategy", "EXPONENTIAL"));
                    long delay = switch (strategy) {
                        case "FIXED" -> base;
                        case "LINEAR" -> (long) base * (retries + 1);
                        case "EXPONENTIAL" -> (long) base * (1L << Math.min(retries, 20));
                        default -> throw new IllegalStateException("Invalid retry strategy");
                    };
                    available = now.plusSeconds(Math.min(delay, ceiling));
                    if (effective.availableAt() != null
                            && dbTime(effective.availableAt()).isAfter(available)) {
                        available = dbTime(effective.availableAt());
                    }
                    if (retries >= maxAttempts - 1) next = "FAILED";
                    else if (!available.isBefore(execution.getDeadlineAt())) next = "TIMED_OUT";
                    else retries++;
                } else if ("SCHEDULED".equals(next)) {
                    available = dbTime(Objects.requireNonNull(effective.availableAt(), "yield availableAt"));
                    if (!available.isAfter(now) || !available.isBefore(execution.getDeadlineAt())) next = "TIMED_OUT";
                }
            }
            boolean terminal = ExecutionState.valueOf(next).terminal();
            JobDefinition definition = requireDefinition(execution.getDefinitionId(), false);
            JobCircuitService.Binding circuit = circuitBinding(execution, definition, context(execution, lease, false));
            circuits.recordResult(
                    circuit,
                    object(attempt.getCheckpointJson()),
                    effective,
                    "TIMED_OUT".equals(next),
                    "CANCELLED".equals(next));
            if (!unknown) {
                handlers.require(handlerType(execution)).persistResult(context(execution, lease, false), effective);
            }
            Map<String, Object> checkpoint = new LinkedHashMap<>(object(attempt.getCheckpointJson()));
            checkpoint.put("handler", effective.checkpoint());
            checkpoint.put("journalVersion", 1);
            checkpoint.put("pendingEffects", journal);
            String attemptState = unknown
                    ? "UNKNOWN"
                    : switch (next) {
                        case "SUCCEEDED", "SCHEDULED" -> "SUCCEEDED";
                        case "CANCELLED", "BLOCKED", "WAITING_AUTH" -> "CANCELLED";
                        case "TIMED_OUT" -> "TIMED_OUT";
                        default -> "FAILED";
                    };
            jdbc.update(
                    """
                    UPDATE job_attempt SET state = ?, finished_at = ?, duration_ms = ?, error_category = ?,
                    error_code = ?, summary = ?, checkpoint_json = ?, version = version + 1, update_time = ? WHERE id = ?
                    """,
                    attemptState,
                    now,
                    Math.max(0, Duration.between(attempt.getStartedAt(), now).toMillis()),
                    effective.errorCategory(),
                    effective.reasonCode(),
                    effective.reasonCode(),
                    write(checkpoint),
                    now,
                    lease.attemptId());
            jdbc.update(
                    """
                    UPDATE job_execution SET state = ?, outcome = ?, reason_code = ?, result_json = ?,
                    has_pending_effects = ?, owner_id = NULL, lease_until = NULL, heartbeat_at = NULL,
                    stopped_at = ?, finished_at = ?, available_at = ?, retry_count = ?, wait_kind = ?,
                    next_check_at = ?, reconcile_mode = ?, next_reconcile_at = ?, reconcile_deadline_at = ?,
                    version = version + 1, update_time = ? WHERE id = ? AND owner_id = ? AND owner_epoch = ?
                    """,
                    next,
                    effective.outcome().name(),
                    effective.reasonCode(),
                    write(effective.evidence()),
                    pending,
                    now,
                    terminal ? now : null,
                    available,
                    retries,
                    "RETRY_WAIT".equals(next) ? "RETRY" : "NONE",
                    "BLOCKED".equals(next)
                            ? now.plusSeconds(30)
                            : "WAITING_AUTH".equals(next) ? now.plusSeconds(60) : null,
                    unknown ? "AUTO" : "NONE",
                    unknown ? now.plusSeconds(30) : null,
                    unknown ? now.plusHours(engineInt("reconcileWindowHours", 1, 168)) : null,
                    now,
                    execution.getId(),
                    lease.ownerId(),
                    lease.epoch());
            jdbc.update(
                    """
                    UPDATE job_permit SET state = ?, released_at = ?, reason = ?, update_time = ?, version = version + 1
                    WHERE execution_id = ? AND attempt_id = ? AND state = 'ACTIVE'
                    """,
                    unknown ? "QUARANTINED" : "RELEASED",
                    unknown ? null : now,
                    effective.reasonCode(),
                    now,
                    execution.getId(),
                    attempt.getId());
            appendLog(
                    execution.getId(),
                    attempt.getId(),
                    "EXECUTION",
                    unknown ? "WARN" : "INFO",
                    unknown ? "EFFECT_UNKNOWN" : "EXECUTION_COMPLETED",
                    Map.of("outcome", effective.outcome().name()),
                    now);
            String metricOutcome = effective.outcome().name();
            JobMetrics.committed(() -> {
                JobMetrics.increment("attempt.completed", "outcome", metricOutcome);
                if (unknown) JobMetrics.increment("execution.unknown");
            });
            if (terminal) terminalOutbox(execution, next, effective.outcome().name(), effective.reasonCode(), now);
            return null;
        });
    }

    /** Claims at most one query-only attempt without advancing the business execution state from UNKNOWN. */
    public Optional<Lease> claimReconcile(long id, String ownerId) {
        return claimReconcile(id, ownerId, ExecutionClass.ANY);
    }

    public Optional<Lease> claimReconcile(long id, String ownerId, ExecutionClass executionClass) {
        bounded(ownerId, "ownerId", 64);
        return Optional.ofNullable(shortTx(() -> {
            JobExecution hint = executions.selectById(id);
            if (hint == null) return null;
            JobDefinition definition = requireDefinition(hint.getDefinitionId(), true);
            JobOwnerPolicy owner = ownerPolicy(definition);
            LocalDateTime now = now();
            Lease initial = new Lease(id, 1, ownerId, hint.getReconcileEpoch() + 1, instant(now.plusSeconds(30)));
            if (owner != null) {
                owner.lockExecutionParents(context(hint, initial, true));
                if (!owner.isAvailable()) return null;
                try {
                    owner.checkBeforeReconciliation(context(hint, initial, true));
                } catch (JobGateException unavailable) {
                    return null;
                }
            }
            JobHandler handler;
            try {
                handler = handlers.require(handlerType(hint));
            } catch (JobHandlerRegistry.HandlerUnavailableException missing) {
                return null;
            }
            boolean browser = handler.capabilities().contains(JobHandler.Capability.BROWSER);
            if (executionClass == ExecutionClass.BROWSER && !browser
                    || executionClass == ExecutionClass.STANDARD && browser) return null;
            List<Resource> resources;
            try {
                resources = lockResources(hint, handler, true);
            } catch (JobGateException unavailable) {
                return null;
            }
            JobExecution current = one(JobExecution.class, EXECUTION_LOCK_SKIP_SQL, id);
            if (current == null
                    || !"UNKNOWN".equals(current.getState())
                    || !"AUTO".equals(current.getReconcileMode())
                    || current.getNextReconcileAt() == null
                    || current.getNextReconcileAt().isAfter(now)
                    || current.getReconcileLeaseUntil() != null
                            && current.getReconcileLeaseUntil().isAfter(now)) return null;
            if (!handler.capabilities().contains(JobHandler.Capability.RECONCILABLE)) {
                jdbc.update("""
                        UPDATE job_execution
                        SET reconcile_mode='MANUAL',reconcile_reason='HANDLER_NOT_RECONCILABLE',
                            next_reconcile_at=NULL,version=version+1,update_time=?
                        WHERE id=? AND state='UNKNOWN'
                        """, now, id);
                return null;
            }
            boolean manualRequest = "MANUAL_REQUEST".equals(current.getReconcileReason());
            if (!manualRequest
                    && (current.getReconcileAttempts() >= engineInt("reconcileMaxAttempts", 1, 100)
                            || current.getReconcileDeadlineAt() != null
                                    && !current.getReconcileDeadlineAt().isAfter(now))) {
                jdbc.update("""
                        UPDATE job_execution
                        SET reconcile_mode='MANUAL',reconcile_reason='NEEDS_MANUAL_REVIEW',
                            next_reconcile_at=NULL,version=version+1,update_time=?
                        WHERE id=?
                        """, now, id);
                return null;
            }
            List<Resource> physical = resources.stream()
                    .filter(resource -> resource.key().startsWith("global:reconcile:"))
                    .toList();
            if (!resourcesAvailable(physical, now)) return null;
            // An expired query lease does not authorize a second possibly-live browser/request context.
            Integer stale = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM job_attempt WHERE execution_id=? AND kind='RECONCILE' AND state='RUNNING'",
                    Integer.class,
                    id);
            if (stale != null && stale > 0) {
                jdbc.update("""
                        UPDATE job_execution
                        SET reconcile_mode='MANUAL',reconcile_reason='RECONCILER_STOP_UNCONFIRMED',
                            next_reconcile_at=NULL,version=version+1,update_time=?
                        WHERE id=?
                        """, now, id);
                jdbc.update("""
                        UPDATE job_permit
                        SET state='QUARANTINED',reason='RECONCILER_STOP_UNCONFIRMED',
                            update_time=?,version=version+1
                        WHERE execution_id=? AND state='ACTIVE'
                        """, now, id);
                return null;
            }
            long epoch = current.getReconcileEpoch() + 1;
            JobAttempt attempt = new JobAttempt();
            attempt.setExecutionId(id);
            attempt.setAttemptNo(current.getAttemptCount() + 1);
            attempt.setKind("RECONCILE");
            attempt.setOwnerId(ownerId);
            attempt.setOwnerEpoch(epoch);
            attempt.setState("RUNNING");
            attempt.setStartedAt(now);
            attempt.setAttemptDeadlineAt(now.plusSeconds(30));
            attempt.setCheckpointJson("{}");
            attempts.insert(attempt);
            JobMetrics.committed(() -> JobMetrics.increment("attempts", "family", "RECONCILE"));
            jdbc.update("""
                    UPDATE job_execution
                    SET reconcile_owner=?,reconcile_epoch=?,reconcile_lease_until=?,
                        reconcile_attempts=reconcile_attempts+?,attempt_count=attempt_count+1,
                        version=version+1,update_time=?
                    WHERE id=?
                    """, ownerId, epoch, now.plusSeconds(60), manualRequest ? 0 : 1, now, id);
            allocate(physical, id, attempt.getId(), epoch, now.plusSeconds(60), now);
            appendLog(
                    id,
                    attempt.getId(),
                    "RECONCILE",
                    "INFO",
                    "RECONCILE_CLAIMED",
                    Map.of("reconcileEpoch", epoch),
                    now);
            return new Lease(id, attempt.getId(), ownerId, epoch, instant(now.plusSeconds(30)));
        }));
    }

    public boolean reconcileOne(String ownerId, ExecutionClass executionClass) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Reconcile requires no transaction");
        List<Long> candidates = jdbc.queryForList("""
                SELECT id FROM job_execution
                WHERE state='UNKNOWN' AND reconcile_mode='AUTO'
                  AND next_reconcile_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                ORDER BY next_reconcile_at,id LIMIT 100
                """, Long.class);
        for (long id : candidates) {
            try {
                var claimed = claimReconcile(id, ownerId, executionClass);
                if (claimed.isPresent()) {
                    runReconcile(claimed.get());
                    return true;
                }
            } catch (PessimisticLockingFailureException busy) {
                /* Move to an independent candidate. */
            }
        }
        return false;
    }

    public int reconcileDue(String ownerId, int limit) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Reconcile requires no ambient transaction");
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Invalid reconcile batch");
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM job_execution
                WHERE state='UNKNOWN' AND reconcile_mode='AUTO'
                  AND next_reconcile_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                ORDER BY next_reconcile_at,id LIMIT ?
                """, Long.class, limit);
        int completed = 0;
        for (long id : ids) {
            Optional<Lease> lease;
            try {
                lease = claimReconcile(id, ownerId);
            } catch (PessimisticLockingFailureException busy) {
                continue;
            }
            if (lease.isEmpty()) continue;
            runReconcile(lease.get());
            completed++;
        }
        return completed;
    }

    public JobResult runReconcile(Lease lease) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Reconcile requires no transaction");
        JobExecution execution = executions.selectById(lease.executionId());
        if (execution == null) throw new BusinessException(JobError.EXECUTION_NOT_FOUND.code());
        JobContext context = context(execution, lease, true);
        context.checkActive();
        activeQueries.put(lease.executionId(), lease);
        var timeout = queryDeadline.schedule(
                () -> {
                    expireReconcile(lease);
                    try {
                        queryClosers.execute(() -> closeManaged(lease, true));
                    } catch (java.util.concurrent.RejectedExecutionException full) {
                        /* Quarantine remains until a physical stop is acknowledged. */
                    }
                },
                Math.max(0, Duration.between(Instant.now(), lease.deadline()).toMillis()),
                TimeUnit.MILLISECONDS);
        try {
            JobResult result;
            try {
                result = handlers.require(handlerType(execution)).reconcile(context);
            } catch (Exception failed) {
                result = new JobResult(
                        JobResult.Outcome.UNKNOWN, "RECONCILE_QUERY_FAILED", "NETWORK", null, Map.of(), Map.of());
            }
            boolean stopped = closeManaged(lease, true);
            if (!stopped) {
                expireReconcile(lease);
                return new JobResult(
                        JobResult.Outcome.UNKNOWN, "RECONCILER_STOP_UNCONFIRMED", null, null, Map.of(), Map.of());
            }
            finishReconcile(lease, result);
            return result;
        } finally {
            timeout.cancel(false);
            if (closeManaged(lease, true)) acknowledgeQueryStop(lease);
            activeQueries.remove(lease.executionId(), lease);
        }
    }

    private static String resourceScope(Lease lease, boolean reconciliation) {
        return lease.executionId() + ":" + lease.attemptId() + ":" + lease.epoch() + ":" + reconciliation;
    }

    private boolean closeManaged(Lease lease, boolean reconciliation) {
        String key = resourceScope(lease, reconciliation);
        Set<AutoCloseable> resources = managedResources.get(key);
        if (resources == null) return true;
        boolean stopped = true;
        for (AutoCloseable resource : List.copyOf(resources)) {
            try {
                resource.close();
                resources.remove(resource);
            } catch (Exception failed) {
                stopped = false;
            }
        }
        if (resources.isEmpty()) managedResources.remove(key, resources);
        return stopped;
    }

    private void expireReconcile(Lease lease) {
        try {
            shortTx(() -> {
                JobExecution hint = executions.selectById(lease.executionId());
                if (hint == null) return null;
                requireDefinition(hint.getDefinitionId(), true);
                JobExecution execution = one(JobExecution.class, EXECUTION_LOCK_SQL, lease.executionId());
                if (!"UNKNOWN".equals(execution.getState())
                        || execution.getReconcileEpoch() != lease.epoch()
                        || !lease.ownerId().equals(execution.getReconcileOwner())) return null;
                jdbc.update("""
                        UPDATE job_execution
                        SET reconcile_epoch=reconcile_epoch+1,reconcile_owner=NULL,reconcile_lease_until=NULL,
                            reconcile_mode='MANUAL',next_reconcile_at=NULL,
                            reconcile_reason='RECONCILER_STOP_UNCONFIRMED',version=version+1,
                            update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=?
                        """, execution.getId());
                jdbc.update("""
                        UPDATE job_attempt
                        SET state='UNKNOWN',error_code='RECONCILER_STOP_UNCONFIRMED',version=version+1,
                            update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=? AND state='RUNNING'
                        """, lease.attemptId());
                jdbc.update("""
                        UPDATE job_permit
                        SET state='QUARANTINED',reason='RECONCILER_STOP_UNCONFIRMED',version=version+1,
                            update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE attempt_id=? AND state='ACTIVE'
                        """, lease.attemptId());
                return null;
            });
        } catch (RuntimeException unavailable) {
            /* Durable lease expiry and the next recovery scan remain authoritative. */
        }
    }

    private void acknowledgeQueryStop(Lease lease) {
        try {
            shortTx(() -> {
                JobExecution hint = executions.selectById(lease.executionId());
                if (hint == null) return null;
                requireDefinition(hint.getDefinitionId(), true);
                JobExecution execution = one(JobExecution.class, EXECUTION_LOCK_SQL, lease.executionId());
                JobAttempt attempt =
                        one(JobAttempt.class, "SELECT * FROM job_attempt WHERE id=? FOR UPDATE", lease.attemptId());
                if (attempt == null
                        || !lease.ownerId().equals(attempt.getOwnerId())
                        || attempt.getOwnerEpoch() != lease.epoch()
                        || !"UNKNOWN".equals(attempt.getState())
                        || !"RECONCILER_STOP_UNCONFIRMED".equals(attempt.getErrorCode())) return null;
                jdbc.update("""
                        UPDATE job_attempt
                        SET state='TIMED_OUT',finished_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                            version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=?
                        """, lease.attemptId());
                jdbc.update("""
                        UPDATE job_permit
                        SET state='RELEASED',released_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                            version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE attempt_id=? AND state='QUARANTINED'
                        """, lease.attemptId());
                if ("UNKNOWN".equals(execution.getState())
                        && execution.getReconcileEpoch() == lease.epoch() + 1
                        && "RECONCILER_STOP_UNCONFIRMED".equals(execution.getReconcileReason()))
                    jdbc.update("""
                            UPDATE job_execution
                            SET reconcile_mode='AUTO',next_reconcile_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                                reconcile_reason='QUERY_STOP_CONFIRMED',version=version+1,
                                update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            WHERE id=?
                            """, execution.getId());
                return null;
            });
        } catch (RuntimeException unavailable) {
            /* Never release a permit in memory when its stop acknowledgment cannot commit. */
        }
    }

    private List<PendingEffect> unresolvedEffects(long executionId) {
        List<JobAttempt> sources = jdbc.query(
                "SELECT * FROM job_attempt WHERE execution_id=? AND kind='EXECUTE' ORDER BY id LIMIT 1001",
                BeanPropertyRowMapper.newInstance(JobAttempt.class),
                executionId);
        if (sources.size() > 1000) throw new IllegalStateException("Effect journal requires manual bounded review");
        List<PendingEffect> effects = new ArrayList<>();
        for (JobAttempt source : sources)
            for (EffectEntry effect : parseEffects(source.getCheckpointJson())) {
                if (!isConfirmed(effect.status()))
                    effects.add(new PendingEffect(
                            new EffectHandle(effect.effectId(), executionId, source.getId(), source.getOwnerEpoch()),
                            effect.stepId(),
                            EffectKind.valueOf(effect.kind()),
                            effect.journalReference()));
            }
        return List.copyOf(effects);
    }

    private void finishReconcile(Lease lease, JobResult result) {
        owned(lease, true, false, false, execution -> {
            LocalDateTime now = now();
            boolean pending = !unresolvedEffects(execution.getId()).isEmpty();
            boolean success = (result.outcome() == JobResult.Outcome.SUCCESS
                            || result.outcome() == JobResult.Outcome.ALREADY_DONE)
                    && !pending
                    && execution.getStoppedAt() != null;
            if (success)
                handlers.require(handlerType(execution)).persistResult(context(execution, lease, true), result);
            jdbc.update(
                    """
                    UPDATE job_attempt
                    SET state=?,finished_at=?,error_code=?,error_category=?,checkpoint_json=?,
                        version=version+1,update_time=?
                    WHERE id=?
                    """,
                    switch (result.outcome()) {
                        case SUCCESS, ALREADY_DONE, YIELD -> "SUCCEEDED";
                        case AUTH_REQUIRED, BLOCKED -> "CANCELLED";
                        case RETRYABLE_FAILURE, FINAL_FAILURE -> "FAILED";
                        case UNKNOWN -> "UNKNOWN";
                    },
                    now,
                    result.reasonCode(),
                    result.errorCategory(),
                    write(Map.of("handler", result.checkpoint(), "evidence", result.evidence())),
                    now,
                    lease.attemptId());
            int count = execution.getReconcileAttempts();
            boolean exhausted = count >= engineInt("reconcileMaxAttempts", 1, 100)
                    || execution.getReconcileDeadlineAt() != null
                            && !execution.getReconcileDeadlineAt().isAfter(now);
            boolean authRequired = result.outcome() == JobResult.Outcome.AUTH_REQUIRED;
            String reason = success
                    ? result.reasonCode()
                    : execution.getStoppedAt() == null
                            ? "STOP_UNCONFIRMED"
                            : pending ? "EFFECT_UNKNOWN" : result.reasonCode();
            jdbc.update(
                    """
                    UPDATE job_execution SET state=?,outcome=?,reason_code=?,result_json=?,has_pending_effects=?,
                    reconcile_owner=NULL,reconcile_lease_until=NULL,reconcile_mode=?,next_reconcile_at=?,reconcile_reason=?,
                    finished_at=?,version=version+1,update_time=? WHERE id=? AND reconcile_epoch=?
                    """,
                    success ? "SUCCEEDED" : "UNKNOWN",
                    success ? result.outcome().name() : "UNKNOWN",
                    reason,
                    write(result.evidence()),
                    pending,
                    success ? "NONE" : exhausted || authRequired ? "MANUAL" : "AUTO",
                    success || exhausted || authRequired
                            ? null
                            : now.plusSeconds(Math.min(30L << (Math.min(count - 1, 20)), 1800)),
                    authRequired ? "AUTH_REQUIRED" : exhausted ? "NEEDS_MANUAL_REVIEW" : reason,
                    success ? now : null,
                    now,
                    execution.getId(),
                    lease.epoch());
            jdbc.update(
                    "UPDATE job_permit SET state='RELEASED',released_at=?,update_time=?,version=version+1 WHERE attempt_id=? AND state='ACTIVE'",
                    now,
                    now,
                    lease.attemptId());
            if (success) {
                List<JobAttempt> original = jdbc.query(
                        "SELECT * FROM job_attempt WHERE execution_id=? AND kind='EXECUTE' ORDER BY attempt_no DESC LIMIT 1",
                        BeanPropertyRowMapper.newInstance(JobAttempt.class),
                        execution.getId());
                if (!original.isEmpty()) {
                    JobDefinition definition = requireDefinition(execution.getDefinitionId(), false);
                    JobCircuitService.Binding binding =
                            circuitBinding(execution, definition, context(execution, lease, true));
                    circuits.recordResult(
                            binding, object(original.getFirst().getCheckpointJson()), result, false, false);
                }
                jdbc.update("""
                        UPDATE job_permit
                        SET state='RELEASED',released_at=?,reason='RECONCILED_SUCCESS',
                            update_time=?,version=version+1
                        WHERE execution_id=? AND state='QUARANTINED'
                        """, now, now, execution.getId());
                terminalOutbox(execution, "SUCCEEDED", result.outcome().name(), reason, now);
            }
            appendLog(
                    execution.getId(),
                    lease.attemptId(),
                    "RECONCILE",
                    success ? "INFO" : "WARN",
                    "RECONCILE_COMPLETED",
                    Map.of("reasonCode", reason),
                    now);
            return null;
        });
    }

    /** Takes all configuration/domain parents before the execution tail and fences this exact attempt. */
    private <T> T owned(Lease lease, boolean beforeAction, Function<JobExecution, T> work) {
        return owned(lease, beforeAction, false, work);
    }

    private <T> T owned(Lease lease, boolean beforeAction, boolean consumeQuota, Function<JobExecution, T> work) {
        return owned(lease, false, beforeAction, consumeQuota, work);
    }

    private <T> T owned(
            Lease lease,
            boolean reconciliation,
            boolean beforeAction,
            boolean consumeQuota,
            Function<JobExecution, T> work) {
        return shortTx(() -> {
            JobExecution observed = executions.selectById(lease.executionId());
            if (observed == null) throw new BusinessException(JobError.LEASE_LOST.code());
            schedules.lockExecutionCoordination(observed);
            JobDefinition definition = requireDefinition(observed.getDefinitionId(), true);
            schedules.lockExecutionTrigger(observed);
            JobOwnerPolicy policy = ownerPolicy(definition);
            JobContext capability = context(observed, lease, reconciliation);
            if (policy != null) {
                policy.lockExecutionParents(capability);
                if (beforeAction) {
                    if (!policy.isAvailable()) throw new BusinessException(JobError.OWNER_UNAVAILABLE.code());
                    if (reconciliation) policy.checkBeforeReconciliation(capability);
                    else policy.checkBeforeExternalAction(capability);
                }
            } else if (beforeAction && !"system".equals(definition.getOwnerNamespace())) {
                throw new BusinessException(JobError.OWNER_UNAVAILABLE.code());
            }
            JobCircuitService.Binding circuit = circuitBinding(observed, definition, capability);
            List<Resource> resources = lockResources(
                    observed, handlers.require(handlerType(observed)), reconciliation, circuit.probeResourceKey());
            circuits.lock(circuit);
            if (beforeAction && resources.stream().anyMatch(resource -> !resource.enabled()))
                throw new JobGateException("RESOURCE_DISABLED");
            JobExecution current = one(JobExecution.class, EXECUTION_LOCK_SQL, lease.executionId());
            LocalDateTime now = now();
            if (current == null
                    || !(reconciliation ? "UNKNOWN" : "RUNNING").equals(current.getState())
                    || !lease.ownerId().equals(reconciliation ? current.getReconcileOwner() : current.getOwnerId())
                    || (reconciliation ? current.getReconcileEpoch() : current.getOwnerEpoch()) != lease.epoch()
                    || (reconciliation ? current.getReconcileLeaseUntil() : current.getLeaseUntil()) == null
                    || !(reconciliation ? current.getReconcileLeaseUntil() : current.getLeaseUntil()).isAfter(now)) {
                throw new BusinessException(JobError.LEASE_LOST.code());
            }
            if (reconciliation) {
                List<Long> lockedAttempts = jdbc.queryForList(
                        "SELECT id FROM job_attempt WHERE execution_id=? ORDER BY id LIMIT 1001 FOR UPDATE",
                        Long.class,
                        lease.executionId());
                if (lockedAttempts.size() > 1000) throw new IllegalStateException("Reconcile attempt budget exceeded");
            }
            JobAttempt attempt =
                    one(JobAttempt.class, "SELECT * FROM job_attempt WHERE id = ? FOR UPDATE", lease.attemptId());
            if (attempt == null
                    || !Objects.equals(attempt.getExecutionId(), current.getId())
                    || !"RUNNING".equals(attempt.getState())
                    || !lease.ownerId().equals(attempt.getOwnerId())
                    || attempt.getOwnerEpoch() != lease.epoch())
                throw new BusinessException(JobError.LEASE_LOST.code());
            if (beforeAction
                    && ((!reconciliation
                                    && (current.getCancelRequestedAt() != null
                                            || !current.getDeadlineAt().isAfter(now)))
                            || !attempt.getAttemptDeadlineAt().isAfter(now))) {
                throw new BusinessException(JobError.LEASE_LOST.code());
            }
            if (beforeAction && !reconciliation) circuits.checkRequest(circuit, object(attempt.getCheckpointJson()));
            if (consumeQuota) consumeRequestQuota(resources, now);
            return work.apply(current);
        });
    }

    private final class KernelControl implements JobContext.Control {
        private final Lease lease;
        private final boolean reconciliation;

        private KernelControl(Lease lease, boolean reconciliation) {
            this.lease = lease;
            this.reconciliation = reconciliation;
        }

        private void requireCapability(JobContext context) {
            if (context.executionId() != lease.executionId()
                    || context.attemptId() != lease.attemptId()
                    || context.ownerEpoch() != lease.epoch()
                    || context.reconciliation() != reconciliation) {
                throw new BusinessException(JobError.LEASE_LOST.code());
            }
        }

        @Override
        public void checkActive(JobContext context) {
            requireCapability(context);
            owned(lease, reconciliation, true, false, current -> null);
        }

        @Override
        public JobContext.Scope manage(JobContext context, AutoCloseable resource) {
            requireCapability(context);
            checkActive(context);
            String key = resourceScope(lease, reconciliation);
            Set<AutoCloseable> resources =
                    managedResources.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet());
            resources.add(resource);
            return () -> {
                try {
                    resource.close();
                    resources.remove(resource);
                } catch (Exception failed) {
                    throw new IllegalStateException("Managed transport stop is unconfirmed", failed);
                } finally {
                    if (resources.isEmpty()) managedResources.remove(key, resources);
                }
            };
        }

        @Override
        public void reportStopped(JobContext context) {
            requireCapability(context);
            if (reconciliation) throw new IllegalStateException("A reconciler cannot attest a prior stop");
            shortTx(() -> {
                JobExecution hint = executions.selectById(lease.executionId());
                if (hint == null) return null;
                requireDefinition(hint.getDefinitionId(), true);
                JobExecution execution = one(JobExecution.class, EXECUTION_LOCK_SQL, lease.executionId());
                JobAttempt source =
                        one(JobAttempt.class, "SELECT * FROM job_attempt WHERE id=? FOR UPDATE", lease.attemptId());
                Long latest = jdbc.queryForObject(
                        "SELECT MAX(id) FROM job_attempt WHERE execution_id=? AND kind='EXECUTE'",
                        Long.class,
                        lease.executionId());
                if (source == null
                        || !Objects.equals(latest, source.getId())
                        || !lease.ownerId().equals(source.getOwnerId())
                        || source.getOwnerEpoch() != lease.epoch()
                        || source.getExecutionId() != lease.executionId()
                        || !("RUNNING".equals(execution.getState()) || "UNKNOWN".equals(execution.getState())))
                    return null;
                LocalDateTime now = now();
                Map<String, Object> checkpoint = new LinkedHashMap<>(object(source.getCheckpointJson()));
                checkpoint.put(
                        "stopAcknowledgment",
                        Map.of(
                                "attemptId",
                                Long.toString(source.getId()),
                                "ownerEpoch",
                                lease.epoch(),
                                "stoppedAt",
                                instant(now).toString()));
                jdbc.update(
                        "UPDATE job_attempt SET checkpoint_json=?,update_time=?,version=version+1 WHERE id=?",
                        write(checkpoint),
                        now,
                        source.getId());
                jdbc.update("""
                        UPDATE job_execution
                        SET stopped_at=?,
                            next_reconcile_at=CASE WHEN state='UNKNOWN' THEN ? ELSE next_reconcile_at END,
                            version=version+1,update_time=?
                        WHERE id=?
                        """, now, now, now, execution.getId());
                return null;
            });
        }

        @Override
        public void beforeRead(JobContext context) {
            requireCapability(context);
            owned(lease, reconciliation, true, true, current -> null);
        }

        @Override
        public EffectHandle prepareEffect(
                JobContext context,
                String stepId,
                EffectKind kind,
                Map<String, Object> reference,
                Consumer<EffectHandle> callback) {
            requireCapability(context);
            bounded(stepId, "stepId", 96);
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(callback, "recordPrepared");
            logBuffer.ensureAvailable();
            if (reconciliation || kind == EffectKind.READ_ONLY) throw new IllegalStateException("Effect not allowed");
            return owned(lease, true, current -> {
                EffectHandle handle = new EffectHandle(
                        UUID.randomUUID().toString(), context.executionId(), context.attemptId(), context.ownerEpoch());
                updateEffects(context, effects -> {
                    if (effects.size() >= 500) throw new IllegalStateException("Effect journal limit exceeded");
                    effects.add(
                            new EffectEntry(handle.effectId(), stepId, kind.name(), "PREPARED", reference, Map.of()));
                    return effects;
                });
                callback.accept(handle);
                return handle;
            });
        }

        @Override
        public void markEffectSent(JobContext context, EffectHandle handle, Runnable callback) {
            if (reconciliation) throw new IllegalStateException("A reconciliation cannot send");
            logBuffer.ensureAvailable();
            checkHandle(context, handle);
            owned(lease, true, true, current -> {
                updateEffects(context, effects -> replaceEffect(effects, handle.effectId(), "SENT", Map.of()));
                callback.run();
                return null;
            });
        }

        @Override
        public void confirmEffect(
                JobContext context,
                EffectHandle handle,
                EffectOutcome outcome,
                Map<String, Object> evidence,
                Runnable callback) {
            checkHandle(context, handle);
            owned(lease, reconciliation, false, false, current -> {
                if (reconciliation) {
                    JobAttempt source = attempts.selectById(handle.attemptId());
                    if (source == null
                            || source.getExecutionId() != lease.executionId()
                            || source.getOwnerEpoch() != handle.ownerEpoch()
                            || !"EXECUTE".equals(source.getKind()))
                        throw new BusinessException(JobError.EFFECT_NOT_FOUND.code());
                    Map<String, Object> checkpoint = new LinkedHashMap<>(object(source.getCheckpointJson()));
                    List<EffectEntry> entries = replaceEffect(
                            new ArrayList<>(parseEffects(source.getCheckpointJson())),
                            handle.effectId(),
                            outcome.name(),
                            evidence);
                    checkpoint.put("pendingEffects", entries);
                    jdbc.update("""
                            UPDATE job_attempt
                            SET checkpoint_json=?,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                                version=version+1
                            WHERE id=?
                            """, write(checkpoint), source.getId());
                    jdbc.update("""
                            UPDATE job_execution
                            SET has_pending_effects=?,version=version+1,
                                update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            WHERE id=? AND reconcile_epoch=?
                            """, !unresolvedEffects(current.getId()).isEmpty(), current.getId(), lease.epoch());
                } else
                    updateEffects(
                            context, effects -> replaceEffect(effects, handle.effectId(), outcome.name(), evidence));
                callback.run();
                return null;
            });
        }

        @Override
        public List<PendingEffect> pendingEffects(JobContext context) {
            requireCapability(context);
            if (reconciliation) return owned(lease, true, false, false, current -> unresolvedEffects(current.getId()));
            JobAttempt attempt = one(JobAttempt.class, "SELECT * FROM job_attempt WHERE id = ?", context.attemptId());
            if (attempt == null
                    || attempt.getExecutionId() != lease.executionId()
                    || attempt.getOwnerEpoch() != lease.epoch()
                    || !lease.ownerId().equals(attempt.getOwnerId())) {
                throw new BusinessException(JobError.LEASE_LOST.code());
            }
            return parseEffects(attempt.getCheckpointJson()).stream()
                    .filter(effect -> !isConfirmed(effect.status()))
                    .map(effect -> new PendingEffect(
                            new EffectHandle(
                                    effect.effectId(),
                                    context.executionId(),
                                    context.attemptId(),
                                    context.ownerEpoch()),
                            effect.stepId(),
                            EffectKind.valueOf(effect.kind()),
                            effect.journalReference()))
                    .toList();
        }

        @Override
        public void log(JobContext context, String eventCode, String level, Map<String, Object> details) {
            requireCapability(context);
            logBuffer.offer(lease, reconciliation, eventCode, level, details);
        }

        private void checkHandle(JobContext context, EffectHandle handle) {
            requireCapability(context);
            Objects.requireNonNull(handle, "handle");
            if (handle.executionId() != context.executionId()
                    || !reconciliation
                            && (handle.attemptId() != context.attemptId()
                                    || handle.ownerEpoch() != context.ownerEpoch()))
                throw new BusinessException(JobError.LEASE_LOST.code());
        }
    }

    private void updateEffects(JobContext context, Function<List<EffectEntry>, List<EffectEntry>> update) {
        JobAttempt attempt = attempts.selectById(context.attemptId());
        Map<String, Object> checkpoint = new LinkedHashMap<>(object(attempt.getCheckpointJson()));
        List<EffectEntry> effects = update.apply(new ArrayList<>(parseEffects(attempt.getCheckpointJson())));
        checkpoint.put("journalVersion", 1);
        checkpoint.put("pendingEffects", effects);
        jdbc.update("""
                UPDATE job_attempt
                SET checkpoint_json = ?, update_time = CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                    version = version + 1
                WHERE id = ?
                """, write(checkpoint), context.attemptId());
        jdbc.update(
                """
                UPDATE job_execution
                SET has_pending_effects = ?, version = version + 1,
                    update_time = CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                WHERE id = ? AND owner_epoch = ?
                """,
                effects.stream().anyMatch(effect -> !isConfirmed(effect.status())),
                context.executionId(),
                context.ownerEpoch());
    }

    private static List<EffectEntry> replaceEffect(
            List<EffectEntry> effects, String id, String status, Map<String, Object> evidence) {
        for (int i = 0; i < effects.size(); i++) {
            EffectEntry effect = effects.get(i);
            if (effect.effectId().equals(id)) {
                if ("SENT".equals(status) && !"PREPARED".equals(effect.status())) {
                    throw new IllegalStateException("An external effect can be sent only once");
                }
                if (isConfirmed(effect.status()) && !effect.status().equals(status)) {
                    throw new IllegalStateException("A confirmed effect cannot change its outcome");
                }
                effects.set(
                        i,
                        new EffectEntry(
                                effect.effectId(),
                                effect.stepId(),
                                effect.kind(),
                                status,
                                effect.journalReference(),
                                evidence));
                return effects;
            }
        }
        throw new BusinessException(JobError.EFFECT_NOT_FOUND.code());
    }

    private void skipped(JobExecution execution, LocalDateTime now, String reason) {
        execution.setState("SKIPPED");
        execution.setOutcome("SKIPPED");
        execution.setReasonCode(reason);
        execution.setFinishedAt(now);
        execution.setStoppedAt(now);
    }

    private void finishUnclaimed(JobExecution execution, String state, String reason, LocalDateTime now) {
        jdbc.update("""
                UPDATE job_execution
                SET state=?,reason_code=?,outcome=?,finished_at=?,stopped_at=?,
                    next_check_at=NULL,aging_eligible=FALSE,next_age_at=NULL,
                    version=version+1,update_time=?
                WHERE id=?
                """, state, reason, state, now, now, now, execution.getId());
        terminalOutbox(execution, state, state, reason, now);
    }

    private List<Resource> lockResources(JobExecution execution, JobHandler handler) {
        return lockResources(execution, handler, false);
    }

    private JobCircuitService.Binding circuitBinding(
            JobExecution execution, JobDefinition definition, JobContext capability) {
        JobOwnerPolicy owner = ownerPolicy(definition);
        JobCircuitScope scope = owner == null
                ? JobCircuitScope.definition(definition.getOwnerNamespace(), definition.getId())
                : owner.circuitScope(capability);
        if (!definition.getOwnerNamespace().equals(scope.ownerNamespace()))
            throw new BusinessException("JOB_OWNER_MISMATCH");
        Map<String, Object> current = settings.effectivePolicy(object(definition.getPolicyJson()));
        Map<String, Object> policy = object(current.get("circuit"));
        if (owner != null) policy = owner.circuitPolicy(scope, capability, policy);
        return circuits.bind(scope, JobCircuitService.Policy.from(policy));
    }

    private List<Resource> lockResources(JobExecution execution, JobHandler handler, boolean reconciliation) {
        return lockResources(execution, handler, reconciliation, null);
    }

    private List<Resource> lockResources(
            JobExecution execution, JobHandler handler, boolean reconciliation, String circuitResource) {
        var keys = new TreeSet<String>();
        if (circuitResource != null) keys.add(circuitResource);
        addResourceKeys(keys, policy(execution).get("resourceKeys"));
        addResourceKeys(keys, object(execution.getSnapshotJson()).get("resourceKeys"));
        if (handler.capabilities().contains(JobHandler.Capability.HTTP))
            keys.add(reconciliation ? "global:reconcile:http" : "global:http");
        if (handler.capabilities().contains(JobHandler.Capability.BROWSER))
            keys.add(reconciliation ? "global:reconcile:browser" : "global:browser");
        List<Resource> result = new ArrayList<>();
        for (String key : keys) {
            List<Resource> rows = jdbc.query(
                    "SELECT * FROM job_resource WHERE resource_key = ? FOR UPDATE NOWAIT",
                    (rs, rowNumber) -> new Resource(
                            rs.getLong("id"),
                            rs.getString("resource_key"),
                            (Integer) rs.getObject("max_concurrent"),
                            rs.getBoolean("enabled"),
                            (Integer) rs.getObject("rate_capacity"),
                            (Integer) rs.getObject("rate_per_minute"),
                            rs.getBigDecimal("tokens"),
                            rs.getObject("refilled_at", LocalDateTime.class)),
                    key);
            if (rows.isEmpty()) throw new JobGateException("RESOURCE_UNAVAILABLE");
            result.add(rows.getFirst());
        }
        return result;
    }

    private static void addResourceKeys(Set<String> target, Object configured) {
        if (configured == null) return;
        if (!(configured instanceof Collection<?> keys) || keys.size() > 32) {
            throw new BusinessException("JOB_CONFIGURATION_FIELD");
        }
        for (Object key : keys) {
            if (!(key instanceof String text)) throw new BusinessException("JOB_CONFIGURATION_FIELD");
            bounded(text, "resourceKey", 192);
            target.add(text);
        }
    }

    private static BigDecimal availableTokens(Resource resource, LocalDateTime now) {
        if (resource.ratePerMinute() == null || resource.ratePerMinute() == 0) return null;
        if (resource.ratePerMinute() < 0 || resource.rateCapacity() == null || resource.rateCapacity() < 1) {
            throw new JobGateException("RESOURCE_CONFIGURATION");
        }
        BigDecimal capacity = BigDecimal.valueOf(resource.rateCapacity());
        BigDecimal tokens = resource.tokens() == null ? capacity : resource.tokens();
        if (resource.refilledAt() != null && now.isAfter(resource.refilledAt())) {
            BigDecimal refill = BigDecimal.valueOf(
                            Duration.between(resource.refilledAt(), now).toMillis())
                    .multiply(BigDecimal.valueOf(resource.ratePerMinute()))
                    .divide(BigDecimal.valueOf(60_000), 10, RoundingMode.DOWN);
            tokens = tokens.add(refill);
        }
        return tokens.max(BigDecimal.ZERO).min(capacity);
    }

    private boolean resourcesAvailable(List<Resource> resources, LocalDateTime now) {
        for (Resource resource : resources) {
            if (!resource.enabled()) return false;
            if (resource.maxConcurrent() != null
                    && jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM job_permit WHERE resource_id = ? AND state IN ('ACTIVE','QUARANTINED')",
                                    Integer.class,
                                    resource.id())
                            >= resource.maxConcurrent()) return false;
            BigDecimal tokens = availableTokens(resource, now);
            if (tokens != null && tokens.compareTo(BigDecimal.ONE) < 0) return false;
        }
        return true;
    }

    /** Called at each actual outbound request boundary, not during waiting/claim/restore. */
    private void consumeRequestQuota(List<Resource> resources, LocalDateTime now) {
        for (Resource resource : resources) {
            if (!resource.enabled()) throw new JobGateException("RESOURCE_DISABLED");
            BigDecimal tokens = availableTokens(resource, now);
            if (tokens != null && tokens.compareTo(BigDecimal.ONE) < 0) throw new JobGateException("RATE_LIMITED");
        }
        for (Resource resource : resources) {
            BigDecimal tokens = availableTokens(resource, now);
            if (tokens != null) jdbc.update("""
                        UPDATE job_resource
                        SET tokens = ?, refilled_at = ?, version = version + 1, update_time = ?
                        WHERE id = ?
                        """, tokens.subtract(BigDecimal.ONE), now, now, resource.id());
        }
    }

    private void allocate(
            List<Resource> resources,
            long executionId,
            long attemptId,
            long epoch,
            LocalDateTime leaseUntil,
            LocalDateTime now) {
        for (Resource resource : resources) {
            JobPermit permit = new JobPermit();
            permit.setResourceId(resource.id());
            permit.setExecutionId(executionId);
            permit.setAttemptId(attemptId);
            permit.setOwnerEpoch(epoch);
            permit.setState("ACTIVE");
            permit.setLeaseUntil(leaseUntil);
            permit.setCreateTime(now);
            permit.setUpdateTime(now);
            permits.insert(permit);
        }
    }

    private void appendLog(
            long executionId,
            Long attemptId,
            String phase,
            String level,
            String eventCode,
            Map<String, Object> details,
            LocalDateTime now) {
        logBuffer.critical(executionId, attemptId, phase, level, eventCode, details, now);
    }

    private void terminalOutbox(
            JobExecution execution, String state, String outcome, String reason, LocalDateTime now) {
        logBuffer.terminal(execution.getId());
        jdbc.update(
                "UPDATE job_dedup SET summary_json=?,version=version+1,update_time=? WHERE execution_ref=?",
                write(Map.of("state", state, "outcome", outcome)),
                now,
                execution.getId().toString());
        schedules.executionTerminal(execution);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("executionId", execution.getId().toString());
        payload.put("definitionId", execution.getDefinitionId().toString());
        payload.put("occurredAt", instant(now).toString());
        payload.put("state", state);
        payload.put("outcome", outcome);
        payload.put("reasonCode", reason == null ? "" : reason);
        List<Map<String, Object>> recipients = List.of();
        if ("SUCCEEDED".equals(state)) recipients = jdbc.queryForList("""
                SELECT t.id AS trigger_id,t.subscription_version,t.schedule_version,t.definition_id
                FROM job_trigger t JOIN job_dependency_subscription s ON s.trigger_id=t.id AND s.subscription_version=t.subscription_version
                WHERE t.type='DEPENDENCY' AND t.status='ACTIVE' AND s.effective_to IS NULL AND s.upstream_definition_id=?
                ORDER BY t.id LIMIT 1001
                """, execution.getDefinitionId());
        if (recipients.size() > 1000) throw new IllegalStateException("Dependency receiver budget exceeded");
        payload.put(
                "dependencyRecipients",
                recipients.stream()
                        .map(row -> Map.of(
                                "triggerId",
                                row.get("trigger_id").toString(),
                                "subscriptionVersion",
                                row.get("subscription_version"),
                                "scheduleVersion",
                                row.get("schedule_version"),
                                "definitionId",
                                row.get("definition_id").toString()))
                        .toList());
        JobOutbox event = new JobOutbox();
        event.setEventId(UUID.randomUUID().toString());
        event.setAggregateType("JOB_EXECUTION");
        event.setAggregateId(execution.getId());
        event.setEventType("EXECUTION_" + state);
        event.setOccurredAt(now);
        Map<String, Object> retention = object(execution.getRetentionSnapshotJson());
        Map<String, Object> frozenPolicy = policy(execution);
        payload.put(
                "retention",
                Map.of(
                        "dedupDays",
                        intValue(retention, "dedupDays", 30, 0, 3650),
                        "settingsVersion",
                        frozenPolicy.getOrDefault("settingsVersion", 1)));
        alerts.recordFailure(execution, event, payload);
        event.setPayloadJson(write(payload));
        event.setState("PENDING");
        event.setNextAttemptAt(now);
        event.setAttemptCount(0);
        event.setCreateTime(now);
        event.setUpdateTime(now);
        outbox.insert(event);
        String handler = handlerType(execution);
        LocalDateTime startedAt = execution.getStartedAt();
        JobMetrics.committed(() -> {
            JobMetrics.increment("execution.completed", "handlerType", handler, "state", state);
            JobMetrics.interval("execution.duration", startedAt, now, "handlerType", handler, "state", state);
        });
    }

    private List<EffectEntry> parseEffects(String checkpoint) {
        if (checkpoint == null || checkpoint.isBlank()) return List.of();
        try {
            Map<String, Object> root = object(json.readValue(checkpoint, JSON_OBJECT));
            Object values = root.get("pendingEffects");
            if (!(values instanceof Collection<?>)) return List.of();
            List<EffectEntry> result = new ArrayList<>();
            for (Object value : (Collection<?>) values) {
                Map<String, Object> row = object(value);
                result.add(new EffectEntry(
                        String.valueOf(row.get("effectId")),
                        String.valueOf(row.get("stepId")),
                        String.valueOf(row.get("kind")),
                        String.valueOf(row.get("status")),
                        object(row.get("journalReference")),
                        object(row.get("evidence"))));
            }
            return result;
        } catch (RuntimeException invalid) {
            throw new BusinessException("JOB_CHECKPOINT_INVALID");
        }
    }

    private static boolean isConfirmed(String status) {
        return "CONFIRMED_SUCCESS".equals(status) || "CONFIRMED_FAILURE".equals(status);
    }

    public enum JobError {
        LEASE_LOST("JOB_LEASE_LOST"),
        EFFECT_NOT_FOUND("JOB_EFFECT_NOT_FOUND"),
        REQUEST_ID_CONFLICT("JOB_REQUEST_ID_CONFLICT"),
        REQUEST_ID_ACTIVE("JOB_REQUEST_ID_ACTIVE"),
        VERSION_CONFLICT("JOB_VERSION_CONFLICT"),
        DEFINITION_INACTIVE("JOB_DEFINITION_INACTIVE"),
        OWNER_UNAVAILABLE("JOB_OWNER_UNAVAILABLE"),
        QUEUE_LIMIT("JOB_QUEUE_LIMIT"),
        DEFINITION_NOT_FOUND("JOB_DEFINITION_NOT_FOUND"),
        EXECUTION_NOT_FOUND("JOB_EXECUTION_NOT_FOUND"),
        CONFIGURATION_FIELD("JOB_CONFIGURATION_FIELD"),
        CONFIGURATION_RANGE("JOB_CONFIGURATION_RANGE"),
        CONFIGURATION_JSON("JOB_CONFIGURATION_JSON"),
        CHECKPOINT_INVALID("JOB_CHECKPOINT_INVALID"),
        RESOURCE_UNAVAILABLE("JOB_RESOURCE_UNAVAILABLE");
        private final String code;

        JobError(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * Wakes only WAITING_AUTH executions of one frozen business identity. The caller never supplies an execution
     * id: the identity is (owner namespace, business key, business date), so a late event from another day cannot
     * revive a closed business date. Every candidate is re-validated under the same parent locks and gates as
     * maintenance, and the transition itself is a compare-and-set on state plus version, which makes repeated
     * events idempotent. Expiry stays with {@link #maintain(int)} so a wake never terminalizes an execution.
     */
    public int wakeWaitingAuth(String namespace, String businessKey, LocalDate businessDate, String eventId) {
        if (namespace == null || businessKey == null || businessKey.isBlank() || businessDate == null) return 0;
        List<Long> candidates = jdbc.queryForList("""
                SELECT id FROM job_execution
                WHERE business_key=? AND business_date=? AND state='WAITING_AUTH'
                  AND cancel_requested_at IS NULL
                ORDER BY id
                """, Long.class, businessKey, businessDate);
        int woken = 0;
        for (long id : candidates) {
            try {
                if (Boolean.TRUE.equals(shortTx(() -> wakeCandidate(id, namespace, businessDate, eventId)))) woken++;
            } catch (PessimisticLockingFailureException busy) {
                // Another worker owns the parent; the next durable event or maintenance scan retries.
            }
        }
        return woken;
    }

    private boolean wakeCandidate(long id, String namespace, LocalDate businessDate, String eventId) {
        JobExecution observed = executions.selectById(id);
        if (observed == null) return false;
        JobDefinition definition = requireDefinition(observed.getDefinitionId(), true);
        if (!namespace.equals(definition.getOwnerNamespace())) return false;
        JobOwnerPolicy owner = ownerPolicy(definition);
        if (owner != null) owner.lockExecutionParents(identityContext(observed));
        JobExecution current = one(JobExecution.class, EXECUTION_LOCK_SQL, id);
        if (current == null || !"WAITING_AUTH".equals(current.getState())) return false;
        if (!Objects.equals(current.getBusinessDate(), businessDate)) return false;
        LocalDateTime now = now();
        if (current.getCancelRequestedAt() != null || !current.getDeadlineAt().isAfter(now)) return false;
        if (!"ACTIVE".equals(definition.getStatus())) return false;
        if (owner == null && !"system".equals(definition.getOwnerNamespace())) return false;
        if (owner != null && !owner.isAvailable()) return false;
        try {
            handlers.require(handlerType(current));
            if (owner != null)
                owner.checkBeforeExternalAction(context(
                        current,
                        new Lease(
                                id,
                                1,
                                "auth-wake",
                                Math.max(1, current.getOwnerEpoch()),
                                instant(current.getDeadlineAt())),
                        false));
        } catch (JobHandlerRegistry.HandlerUnavailableException unavailable) {
            // A name CAS is not a wake permission: an unavailable handler keeps the execution
            // waiting; the next durable event or maintenance scan retries.
            return false;
        } catch (JobGateException unavailable) {
            // Credentials or configuration are still unusable, so the wait continues instead of
            // reviving an execution that maintenance would immediately block.
            return false;
        }
        boolean future = current.getAvailableAt().isAfter(now);
        String next = future ? "RETRY".equals(current.getWaitKind()) ? "RETRY_WAIT" : "SCHEDULED" : "READY";
        LocalDateTime readySince = future ? null : current.getReadySince() == null ? now : current.getReadySince();
        int effective = future
                ? current.getPriority()
                : Math.min(
                        9,
                        current.getPriority()
                                + (int) Math.max(
                                        0,
                                        Duration.between(readySince, now).toSeconds()
                                                / engineInt("agingSeconds", 10, 3600)));
        int changed = jdbc.update(
                """
                UPDATE job_execution SET state=?, reason_code=NULL, next_check_at=NULL, ready_since=?,
                effective_priority=?, aging_eligible=?, next_age_at=?, version=version+1, update_time=?
                WHERE id=? AND state='WAITING_AUTH' AND version=?
                """,
                next,
                readySince,
                effective,
                !future && effective < 9,
                !future && effective < 9
                        ? readySince.plusSeconds(
                                (effective - current.getPriority() + 1L) * engineInt("agingSeconds", 10, 3600))
                        : null,
                now,
                id,
                current.getVersion());
        if (changed != 1) return false;
        appendLog(
                id,
                null,
                "AUTH",
                "INFO",
                "AUTH_WAKE",
                Map.of(
                        "eventId",
                        eventId == null ? "" : eventId,
                        "businessDate",
                        businessDate.toString(),
                        "changedFields",
                        List.of("state", "nextCheckAt")),
                now);
        return true;
    }

    public record ManualRequest(
            String requestId,
            int expectedVersion,
            Map<String, Object> parameters,
            Map<String, Object> policy,
            String reason) {
        public ManualRequest {
            bounded(requestId, "requestId", 128);
            if (expectedVersion < 1 || reason != null && reason.length() > 1000) {
                throw new IllegalArgumentException("Invalid manual request");
            }
            parameters = parameters == null ? null : Map.copyOf(parameters);
            policy = policy == null ? null : Map.copyOf(policy);
        }
    }

    public record RetryRequest(String requestId, int expectedVersion, String snapshotMode) {
        public RetryRequest {
            bounded(requestId, "requestId", 128);
            if (expectedVersion < 1) throw new IllegalArgumentException("Invalid source version");
            snapshotMode = snapshotMode == null ? "SOURCE" : snapshotMode;
            if (!"SOURCE".equals(snapshotMode))
                throw new IllegalArgumentException("Retry must preserve the source snapshot");
        }
    }

    public record Receipt(
            String executionId,
            String executionKey,
            String dedupGeneration,
            Instant dedupExpiresAt,
            boolean dedupProtected,
            boolean detailsRetained,
            boolean duplicateRequest,
            ExecutionState state) {}

    public record Lease(long executionId, long attemptId, String ownerId, long epoch, Instant deadline) {}

    record ScheduleRef(long id, int scheduleVersion, Integer calendarVersion) {}
}
