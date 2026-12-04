package com.astral.job.operations;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.LogSanitizer;
import com.astral.dao.entity.JobCircuit;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.job.api.JobCircuitScope;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.delivery.JobDeliveryService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Host-only operations. Public views are explicit projections, never serialized persistence entities. */
@Service
public final class JobOperationsService {
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JobCommandReceiptMapper receipts;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final JobDeliveryService delivery;
    private final JsonMapper json;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;
    private final Map<String, JobOwnerPolicy> owners;

    public JobOperationsService(
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            JobCommandReceiptMapper receipts,
            JobAuditService audit,
            JobSettingsService settings,
            JobDeliveryService delivery,
            JsonMapper json,
            Collection<JobOwnerPolicy> policies) {
        this.jdbc = jdbc;
        this.receipts = receipts;
        this.audit = audit;
        this.settings = settings;
        this.delivery = delivery;
        this.json = json;
        this.writes = new JobTransactionTemplate(manager);
        this.reads = new JobTransactionTemplate(manager);
        this.reads.setReadOnly(true);
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        Map<String, JobOwnerPolicy> indexed = new LinkedHashMap<>();
        for (JobOwnerPolicy owner : policies) {
            if (indexed.putIfAbsent(owner.namespace(), owner) != null)
                throw new IllegalStateException("Duplicate owner policy");
        }
        this.owners = Map.copyOf(indexed);
    }

    public record Page<T>(List<T> records, long total, int pageNum, int pageSize) {
        public Page {
            records = List.copyOf(records);
        }
    }

    public record Query(
            int pageNum,
            int pageSize,
            String ownerNamespace,
            String state,
            String kind,
            String eventId,
            String action,
            Long definitionId) {
        public Query {
            if (pageNum < 1 || pageSize < 1 || pageSize > 100 || definitionId != null && definitionId < 1) {
                throw new IllegalArgumentException("Invalid operations page");
            }
            bounded(ownerNamespace, 64);
            bounded(state, 32);
            bounded(kind, 16);
            bounded(eventId, 64);
            bounded(action, 64);
        }

        long offset() {
            return (long) (pageNum - 1) * pageSize;
        }
    }

    public record Reset(String requestId, int expectedVersion, String reason) {
        public Reset {
            if (requestId == null
                    || requestId.isBlank()
                    || requestId.length() > 128
                    || expectedVersion < 1
                    || reason == null
                    || reason.isBlank()
                    || reason.length() > 1000) {
                throw new IllegalArgumentException("Reset requires requestId, version and reason");
            }
        }
    }

    public record Overview(
            long total,
            long succeeded,
            long failed,
            long timedOut,
            long cancelled,
            long skipped,
            long unknown,
            long waitingAuth,
            long ready,
            long running,
            long scheduled,
            long retryWait,
            long blocked) {}

    public record NodeView(
            String nodeId,
            String hostLabel,
            String processId,
            String state,
            String observedState,
            boolean heartbeatExpired,
            String startedAt,
            String heartbeatAt,
            String buildVersion) {}

    public record CircuitView(
            String id,
            String circuitKey,
            String state,
            int failureCount,
            int successCount,
            Integer failureThreshold,
            Integer cooldownSeconds,
            String policySource,
            int policyVersion,
            String nextProbeAt,
            String ownerNamespace,
            String definitionId,
            int version) {}

    public record AuditView(
            String id,
            String eventId,
            String actorType,
            String actorId,
            String ownerNamespace,
            String objectType,
            String objectId,
            String action,
            Long oldVersion,
            Long newVersion,
            String requestId,
            String occurredAt,
            String summary) {}

    public record DeliveryView(
            String id,
            String eventId,
            String kind,
            String state,
            String targetKey,
            int attempts,
            int replayGeneration,
            String quotaState,
            String nextAttemptAt,
            String finishedAt,
            String createdAt,
            int version,
            boolean canReplay,
            String replayBlockedReason) {}

    public Overview overview() {
        return reads.execute(tx -> {
            List<Map<String, Object>> groups = jdbc.queryForList("""
                    SELECT d.owner_namespace, MIN(d.id) AS definition_id, e.state, COUNT(*) AS count
                    FROM job_execution e JOIN job_definition d ON d.id=e.definition_id
                    GROUP BY d.owner_namespace,e.state
                    """);
            Map<String, Long> counts = new LinkedHashMap<>();
            for (Map<String, Object> group : groups) {
                authorize(
                        text(group, "owner_namespace"),
                        "VIEW",
                        number(group, "definition_id").longValue());
                counts.merge(text(group, "state"), number(group, "count").longValue(), Long::sum);
            }
            return new Overview(
                    counts.values().stream().mapToLong(Long::longValue).sum(),
                    count(counts, "SUCCEEDED"),
                    count(counts, "FAILED"),
                    count(counts, "TIMED_OUT"),
                    count(counts, "CANCELLED"),
                    count(counts, "SKIPPED"),
                    count(counts, "UNKNOWN"),
                    count(counts, "WAITING_AUTH"),
                    count(counts, "READY"),
                    count(counts, "RUNNING"),
                    count(counts, "SCHEDULED"),
                    count(counts, "RETRY_WAIT"),
                    count(counts, "BLOCKED"));
        });
    }

    public List<NodeView> nodes() {
        return reads.execute(tx -> {
            LocalDateTime cutoff = now().minusSeconds(
                            JobPolicyRules.integer(settings.current().group("engine"), "leaseSeconds", 30, 600));
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT node_id,host_label,process_id,state,started_at,heartbeat_at,build_version FROM job_node ORDER BY node_id LIMIT 1001");
            if (rows.size() > 1000) throw new IllegalStateException("Node result exceeds its bounded response budget");
            return rows.stream()
                    .map(row -> {
                        boolean expired = !time(row, "heartbeat_at").isAfter(cutoff);
                        String state = text(row, "state");
                        return new NodeView(
                                text(row, "node_id"),
                                text(row, "host_label"),
                                text(row, "process_id"),
                                state,
                                expired && !"STOPPED".equals(state) ? "OFFLINE" : state,
                                expired,
                                iso(time(row, "started_at")),
                                iso(time(row, "heartbeat_at")),
                                text(row, "build_version"));
                    })
                    .toList();
        });
    }

    public Page<CircuitView> circuits(Query query) {
        return reads.execute(tx -> {
            String state = present(query.state()) ? query.state() : null;
            String namespace = present(query.ownerNamespace()) ? query.ownerNamespace() : null;
            String definitionId =
                    query.definitionId() == null ? null : query.definitionId().toString();
            List<Map<String, Object>> ownership =
                    jdbc.queryForList("""
                    SELECT DISTINCT owner_namespace,scope_kind,scope_ref,definition_id FROM job_circuit
                    WHERE (CAST(? AS text) IS NULL OR state=?)
                      AND (CAST(? AS text) IS NULL OR owner_namespace=?)
                      AND (CAST(? AS text) IS NULL OR definition_id::text=?)
                    LIMIT 1001
                    """, state, state, namespace, namespace, definitionId, definitionId);
            if (ownership.size() > 1000)
                throw new IllegalArgumentException("Circuit authorization scope exceeds its bounded budget");
            for (Map<String, Object> association : ownership) {
                authorizeCircuit(scope(association), "VIEW");
            }
            Long totalValue = jdbc.queryForObject(
                    """
                    SELECT COUNT(*) FROM job_circuit
                    WHERE (CAST(? AS text) IS NULL OR state=?)
                      AND (CAST(? AS text) IS NULL OR owner_namespace=?)
                      AND (CAST(? AS text) IS NULL OR definition_id::text=?)
                    """, Long.class, state, state, namespace, namespace, definitionId, definitionId);
            long total = totalValue == null ? 0 : totalValue;
            List<JobCircuit> rows = jdbc.query(
                    """
                    SELECT * FROM job_circuit
                    WHERE (CAST(? AS text) IS NULL OR state=?)
                      AND (CAST(? AS text) IS NULL OR owner_namespace=?)
                      AND (CAST(? AS text) IS NULL OR definition_id::text=?)
                    ORDER BY id DESC LIMIT ? OFFSET ?
                    """,
                    BeanPropertyRowMapper.newInstance(JobCircuit.class),
                    state,
                    state,
                    namespace,
                    namespace,
                    definitionId,
                    definitionId,
                    query.pageSize(),
                    (long) (query.pageNum() - 1) * query.pageSize());
            List<CircuitView> views = new ArrayList<>();
            for (JobCircuit circuit : rows) {
                Association owner = circuitOwner(circuit);
                authorizeCircuit(scope(circuit), "VIEW");
                views.add(circuitView(circuit, owner));
            }
            return new Page<>(views, total, query.pageNum(), query.pageSize());
        });
    }

    public Map<String, Object> resetCircuit(long circuitId, Reset command, long actorId) {
        if (circuitId < 1 || actorId < 1)
            throw new IllegalArgumentException("A circuit and administrator are required");
        return writes.execute(tx -> {
            JobCircuit hint = circuit(circuitId, false);
            Association owner = circuitOwner(hint);
            authorizeCircuit(scope(hint), "EDIT");
            if (owner.definitionId() > 0)
                jdbc.queryForList(
                        "SELECT id FROM job_definition WHERE id=? FOR UPDATE", Long.class, owner.definitionId());
            JobOwnerPolicy ownerPolicy = owners.get(owner.namespace());
            if (ownerPolicy != null) ownerPolicy.lockCircuitParents(scope(hint));
            jdbc.queryForList(
                    "SELECT id FROM job_resource WHERE resource_key=? ORDER BY id FOR UPDATE",
                    Long.class,
                    "circuit:" + hint.getCircuitKey() + ":probe");
            JobCircuit row = circuit(circuitId, true);
            if (!Objects.equals(row.getCircuitKey(), hint.getCircuitKey()) || !owner.equals(circuitOwner(row)))
                throw new BusinessException("JOB_VERSION_CONFLICT");
            String hash = resetHash(circuitId, command.expectedVersion(), actorId);
            List<JobCommandReceipt> prior = jdbc.query(
                    "SELECT * FROM job_command_receipt WHERE namespace=? AND command_kind='CIRCUIT_RESET' AND target_ref=? AND request_id=? FOR UPDATE",
                    BeanPropertyRowMapper.newInstance(JobCommandReceipt.class),
                    owner.namespace(),
                    Long.toString(circuitId),
                    command.requestId());
            LocalDateTime now = now();
            if (!prior.isEmpty()) {
                JobCommandReceipt receipt = prior.getFirst();
                if (!Objects.equals(receipt.getActorId(), actorId) || !hash.equals(receipt.getRequestHash()))
                    throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
                Map<String, Object> stored = object(receipt.getResultJson());
                if ("TOMBSTONE".equals(receipt.getState())
                        || stored.isEmpty()
                        || receipt.getExpiresAt() != null && !now.isBefore(receipt.getExpiresAt()))
                    throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
                return stored;
            }
            if (row.getVersion() != command.expectedVersion()) throw new BusinessException("JOB_VERSION_CONFLICT");
            int changed = jdbc.update("""
                    UPDATE job_circuit SET state='CLOSED',consecutive_failures=0,success_count=0,
                    window_started_at=NULL,opened_at=NULL,next_probe_at=NULL,last_reason='MANUAL_RESET',
                    cycle_epoch=cycle_epoch+1,version=version+1,update_by=?,update_time=? WHERE id=? AND version=?
                    """, actorId, now, circuitId, command.expectedVersion());
            if (changed != 1) throw new BusinessException("JOB_VERSION_CONFLICT");
            Map<String, Object> response = Map.of(
                    "accepted",
                    true,
                    "state",
                    "CLOSED",
                    "circuitId",
                    Long.toString(circuitId),
                    "version",
                    command.expectedVersion() + 1);
            JobCommandReceipt receipt = new JobCommandReceipt();
            receipt.setNamespace(owner.namespace());
            receipt.setCommandKind("CIRCUIT_RESET");
            receipt.setTargetRef(Long.toString(circuitId));
            receipt.setRequestId(command.requestId());
            receipt.setRequestHash(hash);
            receipt.setActorId(actorId);
            receipt.setState("DONE");
            receipt.setResultJson(json.writeValueAsString(response));
            int days = JobPolicyRules.integer(settings.current().group("retention"), "dedupDays", 0, 3650);
            receipt.setExpiresAt(days == 0 ? null : now.plusDays(days));
            receipt.setCreateBy(actorId);
            receipt.setUpdateBy(actorId);
            receipts.insert(receipt);
            audit.append(
                    actorId,
                    owner.namespace(),
                    "CIRCUIT",
                    Long.toString(circuitId),
                    "CIRCUIT_RESET",
                    (long) command.expectedVersion(),
                    (long) command.expectedVersion() + 1,
                    command.requestId(),
                    Map.of(
                            "reason",
                            safeText(command.reason()),
                            "changedFields",
                            List.of("state", "consecutiveFailures", "successCount", "nextProbeAt")),
                    JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650));
            return json.readValue(receipt.getResultJson(), OBJECT);
        });
    }

    public Page<AuditView> auditEvents(Query query) {
        return reads.execute(tx -> {
            String namespace = present(query.ownerNamespace()) ? query.ownerNamespace() : null;
            String action = present(query.action()) ? query.action() : null;
            List<String> namespaces = jdbc.queryForList("""
                    SELECT DISTINCT namespace FROM job_audit_event
                    WHERE (CAST(? AS text) IS NULL OR namespace=?)
                      AND (CAST(? AS text) IS NULL OR action=?)
                    LIMIT 1001
                    """, String.class, namespace, namespace, action, action);
            if (namespaces.size() > 1000)
                throw new IllegalArgumentException("Audit authorization scope exceeds its bounded budget");
            for (String scopeNamespace : namespaces) authorize(scopeNamespace, "VIEW", 0);
            Long totalValue = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM job_audit_event
                    WHERE (CAST(? AS text) IS NULL OR namespace=?)
                      AND (CAST(? AS text) IS NULL OR action=?)
                    """, Long.class, namespace, namespace, action, action);
            long total = totalValue == null ? 0 : totalValue;
            List<Map<String, Object>> rows = jdbc.queryForList(
                    """
                    SELECT id,event_id,actor_type,actor_id,namespace,target_type,target_ref,action,old_version,
                           new_version,request_id,create_time,change_summary_json
                    FROM job_audit_event
                    WHERE (CAST(? AS text) IS NULL OR namespace=?)
                      AND (CAST(? AS text) IS NULL OR action=?)
                    ORDER BY id DESC LIMIT ? OFFSET ?
                    """,
                    namespace,
                    namespace,
                    action,
                    action,
                    query.pageSize(),
                    (long) (query.pageNum() - 1) * query.pageSize());
            List<AuditView> result = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                authorize(
                        text(row, "namespace"),
                        "VIEW",
                        "DEFINITION".equals(text(row, "target_type")) ? positiveId(row.get("target_ref")) : 0);
                result.add(new AuditView(
                        text(row, "id"),
                        text(row, "event_id"),
                        text(row, "actor_type"),
                        text(row, "actor_id"),
                        text(row, "namespace"),
                        text(row, "target_type"),
                        text(row, "target_ref"),
                        text(row, "action"),
                        nullableLong(row.get("old_version")),
                        nullableLong(row.get("new_version")),
                        text(row, "request_id"),
                        iso(time(row, "create_time")),
                        summary(text(row, "change_summary_json"))));
            }
            return new Page<>(result, total, query.pageNum(), query.pageSize());
        });
    }

    public Page<DeliveryView> eventDeliveries(Query query) {
        return reads.execute(tx -> {
            String state = present(query.state()) ? query.state() : null;
            String kind = present(query.kind()) ? query.kind() : null;
            String eventId = present(query.eventId()) ? query.eventId() : null;
            String namespace = present(query.ownerNamespace()) ? query.ownerNamespace() : null;
            Long definitionId = query.definitionId();
            List<Map<String, Object>> scope = jdbc.queryForList(
                    """
                    SELECT DISTINCT d.owner_namespace,
                           CASE WHEN d.owner_namespace IS NULL THEN v.event_id ELSE NULL END AS event_ref
                    FROM job_event_delivery v
                    LEFT JOIN job_outbox o ON o.event_id=v.event_id
                    LEFT JOIN job_execution e ON o.aggregate_type='JOB_EXECUTION' AND e.id=o.aggregate_id
                    LEFT JOIN job_definition d ON d.id=e.definition_id
                    WHERE (CAST(? AS text) IS NULL OR v.state=?)
                      AND (CAST(? AS text) IS NULL OR v.kind=?)
                      AND (CAST(? AS text) IS NULL OR v.event_id=?)
                      AND (CAST(? AS text) IS NULL OR d.owner_namespace=?)
                      AND (CAST(? AS bigint) IS NULL OR d.id=?)
                    LIMIT 1001
                    """, state, state, kind, kind, eventId, eventId, namespace, namespace, definitionId, definitionId);
            if (scope.size() > 1000)
                throw new IllegalArgumentException("Delivery authorization scope exceeds its bounded budget");
            for (Map<String, Object> association : scope) {
                Association owner = association.get("owner_namespace") == null
                        ? eventOwner(text(association, "event_ref"))
                        : new Association(text(association, "owner_namespace"), 0);
                authorize(owner.namespace(), "VIEW", owner.definitionId());
            }
            Long count = jdbc.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM job_event_delivery v
                    LEFT JOIN job_outbox o ON o.event_id=v.event_id
                    LEFT JOIN job_execution e ON o.aggregate_type='JOB_EXECUTION' AND e.id=o.aggregate_id
                    LEFT JOIN job_definition d ON d.id=e.definition_id
                    WHERE (CAST(? AS text) IS NULL OR v.state=?)
                      AND (CAST(? AS text) IS NULL OR v.kind=?)
                      AND (CAST(? AS text) IS NULL OR v.event_id=?)
                      AND (CAST(? AS text) IS NULL OR d.owner_namespace=?)
                      AND (CAST(? AS bigint) IS NULL OR d.id=?)
                    """,
                    Long.class,
                    state,
                    state,
                    kind,
                    kind,
                    eventId,
                    eventId,
                    namespace,
                    namespace,
                    definitionId,
                    definitionId);
            List<Map<String, Object>> rows = jdbc.queryForList(
                    """
                    SELECT v.id,v.event_id,v.kind,v.state,v.target_key,v.attempt_count,v.replay_generation,
                           v.quota_state,v.next_attempt_at,v.finished_at,v.create_time,v.version,
                           d.owner_namespace,d.id AS definition_id,
                           (o.event_id IS NOT NULL
                            AND (o.expires_at IS NULL OR o.expires_at > CURRENT_TIMESTAMP AT TIME ZONE 'UTC'))
                               AS event_retained
                    FROM job_event_delivery v
                    LEFT JOIN job_outbox o ON o.event_id=v.event_id
                    LEFT JOIN job_execution e ON o.aggregate_type='JOB_EXECUTION' AND e.id=o.aggregate_id
                    LEFT JOIN job_definition d ON d.id=e.definition_id
                    WHERE (CAST(? AS text) IS NULL OR v.state=?)
                      AND (CAST(? AS text) IS NULL OR v.kind=?)
                      AND (CAST(? AS text) IS NULL OR v.event_id=?)
                      AND (CAST(? AS text) IS NULL OR d.owner_namespace=?)
                      AND (CAST(? AS bigint) IS NULL OR d.id=?)
                    ORDER BY v.id DESC LIMIT ? OFFSET ?
                    """,
                    state,
                    state,
                    kind,
                    kind,
                    eventId,
                    eventId,
                    namespace,
                    namespace,
                    definitionId,
                    definitionId,
                    query.pageSize(),
                    (long) (query.pageNum() - 1) * query.pageSize());
            List<DeliveryView> result = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                Association owner = row.get("owner_namespace") == null
                        ? eventOwner(text(row, "event_id"))
                        : new Association(
                                text(row, "owner_namespace"),
                                number(row, "definition_id").longValue());
                authorize(owner.namespace(), "VIEW", owner.definitionId());
                String replayBlocked = JobDeliveryService.replayBlockedReason(
                        text(row, "state"), text(row, "quota_state"), Boolean.TRUE.equals(row.get("event_retained")));
                result.add(new DeliveryView(
                        text(row, "id"),
                        text(row, "event_id"),
                        text(row, "kind"),
                        text(row, "state"),
                        safeText(text(row, "target_key")),
                        number(row, "attempt_count").intValue(),
                        number(row, "replay_generation").intValue(),
                        text(row, "quota_state"),
                        iso(time(row, "next_attempt_at")),
                        iso(time(row, "finished_at")),
                        iso(time(row, "create_time")),
                        number(row, "version").intValue(),
                        replayBlocked == null,
                        replayBlocked));
            }
            return new Page<>(result, count == null ? 0 : count, query.pageNum(), query.pageSize());
        });
    }

    public Map<String, Object> replayDelivery(
            long id, String requestId, int expectedVersion, String reason, long actorId) {
        if (id < 1) throw new IllegalArgumentException("Invalid delivery ID");
        List<String> events = jdbc.queryForList("SELECT event_id FROM job_event_delivery WHERE id=?", String.class, id);
        if (events.isEmpty()) throw new BusinessException("JOB_DELIVERY_NOT_FOUND");
        Association owner = eventOwner(events.getFirst());
        authorize(owner.namespace(), "EDIT", owner.definitionId());
        return delivery.replay(id, requestId, expectedVersion, reason, actorId);
    }

    private Association eventOwner(String eventId) {
        List<Map<String, Object>> events = jdbc.queryForList(
                "SELECT aggregate_type,aggregate_id,payload_json FROM job_outbox WHERE event_id=?", eventId);
        if (events.isEmpty()) throw new BusinessException("JOB_DELIVERY_NOT_FOUND");
        Map<String, Object> event = events.getFirst();
        Map<String, Object> payload = object(text(event, "payload_json"));
        Long definitionId = nullableId(payload.get("definitionId"));
        if ("JOB_EXECUTION".equals(text(event, "aggregate_type"))) {
            List<Long> definitions = jdbc.queryForList(
                    "SELECT definition_id FROM job_execution WHERE id=?", Long.class, event.get("aggregate_id"));
            if (!definitions.isEmpty()) definitionId = definitions.getFirst();
        }
        if (definitionId != null) return definitionOwner(definitionId);
        Object namespace = payload.get("ownerNamespace");
        if (namespace instanceof String value && !value.isBlank()) return new Association(value, 0);
        if ("JOB_EXECUTION".equals(text(event, "aggregate_type"))) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        return new Association("system", 0);
    }

    private Association circuitOwner(JobCircuit row) {
        JobCircuitScope scope = scope(row);
        if (scope.definitionId() != null) {
            Association definition = definitionOwner(scope.definitionId());
            if (!scope.ownerNamespace().equals(definition.namespace()))
                throw new BusinessException("JOB_OWNER_MISMATCH");
        }
        return new Association(scope.ownerNamespace(), scope.definitionId() == null ? 0 : scope.definitionId());
    }

    private JobCircuitScope scope(JobCircuit row) {
        return scope(Map.of(
                "owner_namespace",
                Objects.toString(row.getOwnerNamespace(), ""),
                "scope_kind",
                Objects.toString(row.getScopeKind(), ""),
                "scope_ref",
                Objects.toString(row.getScopeRef(), ""),
                "definition_id",
                row.getDefinitionId() == null ? 0 : row.getDefinitionId()));
    }

    private JobCircuitScope scope(Map<String, Object> row) {
        if (row.get("owner_namespace") == null
                || row.get("scope_kind") == null
                || row.get("scope_ref") == null
                || row.get("owner_namespace").toString().isBlank())
            throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        Object id = row.get("definition_id");
        return new JobCircuitScope(
                row.get("owner_namespace").toString(),
                JobCircuitScope.Kind.valueOf(row.get("scope_kind").toString()),
                row.get("scope_ref").toString(),
                id == null || Long.parseLong(id.toString()) == 0 ? null : Long.parseLong(id.toString()));
    }

    private void authorizeCircuit(JobCircuitScope scope, String action) {
        JobOwnerPolicy owner = owners.get(scope.ownerNamespace());
        if (owner != null) owner.authorizeCircuit(action, scope);
        else if (!"system".equals(scope.ownerNamespace())) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
    }

    private Association definitionOwner(long definitionId) {
        List<String> namespace =
                jdbc.queryForList("SELECT owner_namespace FROM job_definition WHERE id=?", String.class, definitionId);
        if (namespace.isEmpty()) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        return new Association(namespace.getFirst(), definitionId);
    }

    private void authorize(String namespace, String action, long definitionId) {
        JobOwnerPolicy owner = owners.get(namespace);
        if (owner != null) owner.authorize(action, definitionId);
        else if (!"system".equals(namespace)) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
    }

    private JobCircuit circuit(long id, boolean lock) {
        List<JobCircuit> rows = jdbc.query(
                lock ? "SELECT * FROM job_circuit WHERE id=? FOR UPDATE" : "SELECT * FROM job_circuit WHERE id=?",
                BeanPropertyRowMapper.newInstance(JobCircuit.class),
                id);
        if (rows.isEmpty()) throw new BusinessException("JOB_CIRCUIT_NOT_FOUND");
        return rows.getFirst();
    }

    private CircuitView circuitView(JobCircuit row, Association owner) {
        Map<String, Object> snapshot = object(row.getPolicySnapshotJson());
        Map<String, Object> policy = snapshot.get("policy") instanceof Map<?, ?>
                ? JobPolicyRules.object(snapshot.get("policy"))
                : snapshot.get("circuit") instanceof Map<?, ?>
                        ? JobPolicyRules.object(snapshot.get("circuit"))
                        : snapshot;
        return new CircuitView(
                row.getId().toString(),
                safeText(row.getCircuitKey()),
                row.getState(),
                row.getConsecutiveFailures(),
                row.getSuccessCount(),
                boundedPolicyInteger(policy, "failureThreshold", 1, 1000),
                boundedPolicyInteger(policy, "cooldownSeconds", 1, 86400),
                row.getScopeKind(),
                row.getPolicyVersion(),
                iso(row.getNextProbeAt()),
                owner.namespace(),
                owner.definitionId() == 0 ? null : Long.toString(owner.definitionId()),
                row.getVersion());
    }

    private static Integer boundedPolicyInteger(Map<String, Object> policy, String key, int min, int max) {
        Object value = policy.get(key);
        if (!(value instanceof Number number)) return null;
        long numeric = number.longValue();
        return numeric < min || numeric > max ? null : (int) numeric;
    }

    private String summary(String encoded) {
        Map<String, Object> source = object(encoded);
        Map<String, Object> safe = new LinkedHashMap<>();
        for (String key : List.of("reasonCode", "reason")) {
            Object value = source.get(key);
            if (value instanceof String text) safe.put(key, safeText(text));
        }
        Object changed = source.get("changedFields");
        if (changed instanceof Collection<?> list)
            safe.put(
                    "changedFields",
                    list.stream()
                            .filter(String.class::isInstance)
                            .map(String.class::cast)
                            .filter(field -> field.matches("[A-Za-z][A-Za-z0-9_.]{0,63}"))
                            .limit(32)
                            .toList());
        return json.writeValueAsString(safe);
    }

    private static Object[] paged(List<Object> values, Query query) {
        List<Object> args = new ArrayList<>(values);
        args.add(query.pageSize());
        args.add(query.offset());
        return args.toArray();
    }

    private Map<String, Object> object(String encoded) {
        return encoded == null || encoded.isBlank() ? Map.of() : json.readValue(encoded, OBJECT);
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private static long count(Map<String, Long> counts, String key) {
        return counts.getOrDefault(key, 0L);
    }

    private static String iso(LocalDateTime time) {
        return time == null ? null : time.toInstant(ZoneOffset.UTC).toString();
    }

    private static LocalDateTime time(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value instanceof java.sql.Timestamp timestamp ? timestamp.toLocalDateTime() : (LocalDateTime) value;
    }

    private static String text(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : value.toString();
    }

    private static Number number(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? 0 : (Number) value;
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static Long nullableId(Object value) {
        return value == null ? null : positiveId(value);
    }

    private static long positiveId(Object value) {
        try {
            long id = Long.parseLong(value.toString());
            if (id < 1) throw new NumberFormatException();
            return id;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid stored definition identity");
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static void bounded(String value, int max) {
        if (value != null && value.length() > max)
            throw new IllegalArgumentException("Operations filter exceeds size limit");
    }

    private static String safeText(String input) {
        if (input == null) return null;
        String masked = LogSanitizer.mask(input)
                .replaceAll(
                        "(?i)((?:cookie|authorization|password|secret|access[_-]?token|refresh[_-]?token)[ ]*[:=][ ]*)[^;\r\n]+",
                        "$1******");
        return masked.length() > 1000 ? masked.substring(0, 1000) : masked;
    }

    private String resetHash(long id, int version, long actor) {
        Map<String, Object> identity = new TreeMap<>();
        identity.put("command", "CIRCUIT_RESET");
        identity.put("target", Long.toString(id));
        identity.put("expectedVersion", version);
        identity.put("actorId", Long.toString(actor));
        try {
            return java.util.HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(json.writeValueAsString(identity).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Association(String namespace, long definitionId) {}
}
