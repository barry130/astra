package com.astral.job.execution;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.LogSanitizer;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Admin commands share namespace authorization, parent locks, receipts and immutable public projections. */
@Service
public final class JobExecutionAdminService {
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private static final String EXECUTION_BY_ID_SQL = """
            SELECT id,definition_id,trigger_id,state,outcome,reason_code,source,scheduled_for,available_at,
                   deadline_at,started_at,finished_at,cancel_requested_at,attempt_count,retry_count,
                   effective_priority,definition_version,schedule_version,calendar_version,business_date,
                   next_reconcile_at,reconcile_attempts,reconcile_reason,log_state,lease_until,next_check_at,
                   owner_epoch,retry_of_execution_id,version
            FROM job_execution WHERE id=?
            """;
    private final JdbcTemplate jdbc;
    private final JobExecutionMapper executions;
    private final JobCommandReceiptMapper receipts;
    private final JobExecutionKernel kernel;
    private final JobSettingsService settings;
    private final JobAuditService audit;
    private final JsonMapper json;
    private final TransactionTemplate transactions;
    private final Map<String, JobOwnerPolicy> policies;

    public JobExecutionAdminService(
            JdbcTemplate jdbc,
            JobExecutionMapper executions,
            JobCommandReceiptMapper receipts,
            JobExecutionKernel kernel,
            JobSettingsService settings,
            JobAuditService audit,
            JsonMapper json,
            PlatformTransactionManager transactionManager,
            Collection<JobOwnerPolicy> policies) {
        this.jdbc = jdbc;
        this.executions = executions;
        this.receipts = receipts;
        this.kernel = kernel;
        this.settings = settings;
        this.audit = audit;
        this.json = json;
        this.transactions = new JobTransactionTemplate(transactionManager);
        Map<String, JobOwnerPolicy> index = new LinkedHashMap<>();
        for (JobOwnerPolicy policy : policies)
            if (index.putIfAbsent(policy.namespace(), policy) != null)
                throw new IllegalStateException("Duplicate owner policy");
        this.policies = Map.copyOf(index);
    }

    public record Page(List<Map<String, Object>> records, long total, int pageNum, int pageSize) {}

    public record Command(String requestId, int expectedVersion, String reason) {
        public Command {
            if (requestId == null
                    || requestId.isBlank()
                    || requestId.length() > 128
                    || expectedVersion < 1
                    || reason != null && reason.length() > 1000)
                throw new IllegalArgumentException("A version and bounded request identity are required");
            reason = reason == null || reason.isBlank() ? "ADMIN_REQUEST" : reason;
        }
    }

    public Map<String, Object> get(long id) {
        JobExecution row = require(id);
        authorize(row, "VIEW");
        return commandView(id);
    }

    public Page page(int pageNum, int pageSize, Long definitionId, String namespace, String state, boolean queue) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("Invalid page bounds");
        String namespaceFilter = namespace == null || namespace.isBlank() ? null : namespace;
        String stateFilter = state == null || state.isBlank() ? null : state;
        Object[] filterArgs = {
            definitionId, definitionId, namespaceFilter, namespaceFilter, stateFilter, stateFilter, queue
        };
        Long total = jdbc.queryForObject("""
                SELECT COUNT(*) FROM job_execution e JOIN job_definition d ON d.id=e.definition_id
                WHERE (CAST(? AS bigint) IS NULL OR e.definition_id=?)
                  AND (CAST(? AS text) IS NULL OR d.owner_namespace=?)
                  AND (CAST(? AS text) IS NULL OR e.state=?)
                  AND (CAST(? AS boolean) = FALSE
                       OR e.state IN ('READY','SCHEDULED','RUNNING','BLOCKED','WAITING_AUTH','RETRY_WAIT','UNKNOWN'))
                """, Long.class, filterArgs);
        var pageArgs = new ArrayList<>(java.util.Arrays.asList(filterArgs));
        pageArgs.add(pageSize);
        pageArgs.add((long) (pageNum - 1) * pageSize);
        String pageSql = queue ? """
                  SELECT e.id,e.definition_id,e.trigger_id,e.state,e.outcome,e.reason_code,e.source,e.scheduled_for,
                         e.available_at,e.deadline_at,e.started_at,e.finished_at,e.cancel_requested_at,e.attempt_count,
                         e.retry_count,e.effective_priority,e.definition_version,e.schedule_version,e.calendar_version,
                         e.business_date,e.next_reconcile_at,e.reconcile_attempts,e.reconcile_reason,e.log_state,
                         e.lease_until,e.next_check_at,e.owner_epoch,e.retry_of_execution_id,e.version
                  FROM job_execution e JOIN job_definition d ON d.id=e.definition_id
                  WHERE (CAST(? AS bigint) IS NULL OR e.definition_id=?)
                    AND (CAST(? AS text) IS NULL OR d.owner_namespace=?)
                    AND (CAST(? AS text) IS NULL OR e.state=?)
                    AND (CAST(? AS boolean) = FALSE
                         OR e.state IN ('READY','SCHEDULED','RUNNING','BLOCKED','WAITING_AUTH','RETRY_WAIT','UNKNOWN'))
                  ORDER BY e.effective_priority DESC,e.scheduled_for,e.id LIMIT ? OFFSET ?
                  """ : """
                  SELECT e.id,e.definition_id,e.trigger_id,e.state,e.outcome,e.reason_code,e.source,e.scheduled_for,
                         e.available_at,e.deadline_at,e.started_at,e.finished_at,e.cancel_requested_at,e.attempt_count,
                         e.retry_count,e.effective_priority,e.definition_version,e.schedule_version,e.calendar_version,
                         e.business_date,e.next_reconcile_at,e.reconcile_attempts,e.reconcile_reason,e.log_state,
                         e.lease_until,e.next_check_at,e.owner_epoch,e.retry_of_execution_id,e.version
                  FROM job_execution e JOIN job_definition d ON d.id=e.definition_id
                  WHERE (CAST(? AS bigint) IS NULL OR e.definition_id=?)
                    AND (CAST(? AS text) IS NULL OR d.owner_namespace=?)
                    AND (CAST(? AS text) IS NULL OR e.state=?)
                    AND (CAST(? AS boolean) = FALSE
                         OR e.state IN ('READY','SCHEDULED','RUNNING','BLOCKED','WAITING_AUTH','RETRY_WAIT','UNKNOWN'))
                  ORDER BY e.id DESC LIMIT ? OFFSET ?
                  """;
        List<Map<String, Object>> rows = jdbc.queryForList(pageSql, pageArgs.toArray());
        for (Map<String, Object> row : rows) authorize(require(((Number) row.get("id")).longValue()), "VIEW");
        return new Page(rows.stream().map(this::projection).toList(), total == null ? 0 : total, pageNum, pageSize);
    }

    public List<Map<String, Object>> attempts(long id) {
        authorize(require(id), "VIEW");
        return jdbc.queryForList("""
                        SELECT id,attempt_no,kind,state,started_at,finished_at,attempt_deadline_at,duration_ms,
                               error_category,error_code,summary,owner_epoch
                        FROM job_attempt WHERE execution_id=? ORDER BY attempt_no LIMIT 1000
                        """, id).stream().map(this::projection).toList();
    }

    public Map<String, Object> logs(long id, long afterSequence) {
        if (afterSequence < 0) throw new IllegalArgumentException("Invalid log cursor");
        JobExecution execution = require(id);
        authorize(execution, "VIEW");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id,attempt_id,sequence_no,occurred_at,phase,step_id,level,event_code,elapsed_ms,detail_json
                FROM job_run_log WHERE execution_id=? AND sequence_no>? ORDER BY sequence_no LIMIT 501
                """, id, afterSequence);
        boolean more = rows.size() > 500;
        if (more) rows = rows.subList(0, 500);
        long next = rows.isEmpty() ? afterSequence : ((Number) rows.getLast().get("sequence_no")).longValue();
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("records", rows.stream().map(this::projection).toList());
        page.put("nextSequence", next);
        page.put("hasMore", more);
        page.put("logState", execution.getLogState());
        page.put(
                "incompleteRanges",
                rows.stream()
                        .filter(row ->
                                "LOG_GAP".equals(row.get("event_code")) || "LOG_DROPPED".equals(row.get("event_code")))
                        .map(this::incompleteRange)
                        .toList());
        return page;
    }

    private Map<String, Object> incompleteRange(Map<String, Object> row) {
        Map<String, Object> projected = projection(row);
        Map<?, ?> details = projected.get("details") instanceof Map<?, ?> value ? value : Map.of();
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("attemptId", projected.get("attemptId"));
        range.put("from", rangeTime(details.get("from")));
        Object end = rangeTime(details.get("to"));
        range.put("to", end == null ? projected.get("occurredAt") : end);
        Object count = details.get("droppedCount");
        range.put(
                "droppedCount",
                count instanceof Number number && number.longValue() >= 0 ? number.longValue() : "unknown");
        return range;
    }

    private static String rangeTime(Object value) {
        if (!(value instanceof String text)) return null;
        try {
            return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toString();
        } catch (java.time.format.DateTimeParseException unavailable) {
            // Legacy or unknown boundaries remain unknown instead of fabricating a time range.
            return null;
        }
    }

    public JobExecutionKernel.Receipt retry(long id, Command command, long actorId, String snapshotMode) {
        Objects.requireNonNull(command, "command");
        return transactions.execute(tx -> {
            var result = kernel.enqueueRetry(
                    id,
                    new JobExecutionKernel.RetryRequest(command.requestId(), command.expectedVersion(), snapshotMode));
            if (!result.duplicateRequest()) {
                JobExecution source = require(id);
                String namespace = jdbc.queryForObject(
                        "SELECT owner_namespace FROM job_definition WHERE id=?",
                        String.class,
                        source.getDefinitionId());
                audit.append(
                        actorId,
                        namespace,
                        "EXECUTION",
                        Long.toString(id),
                        "RERUN",
                        (long) source.getVersion(),
                        (long) source.getVersion(),
                        command.requestId(),
                        Map.of(
                                "reasonCode",
                                "RERUN",
                                "executionId",
                                result.executionId(),
                                "requestId",
                                command.requestId(),
                                "reason",
                                sanitizedReason(command.reason())),
                        JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650));
            }
            return result;
        });
    }

    public Map<String, Object> cancel(long id, Command command, long actorId) {
        return command(id, "CANCEL", command, actorId, Map.of(), execution -> {
            if (ExecutionState.valueOf(execution.getState()).terminal()) return commandView(execution.getId());
            LocalDateTime now = now();
            if ("RUNNING".equals(execution.getState()) || "UNKNOWN".equals(execution.getState())) {
                jdbc.update(
                        "UPDATE job_execution SET cancel_requested_at=COALESCE(cancel_requested_at,?),version=version+1,update_time=? WHERE id=?",
                        now,
                        now,
                        id);
            } else {
                kernel.cancelWaitingInTransaction(id);
            }
            return commandView(id);
        });
    }

    public Map<String, Object> reconcile(long id, Command command, long actorId) {
        return command(id, "RECONCILE", command, actorId, Map.of(), execution -> {
            if (!"UNKNOWN".equals(execution.getState()))
                throw new IllegalArgumentException("Only UNKNOWN executions can be reconciled");
            LocalDateTime now = now();
            jdbc.update("""
                    UPDATE job_execution
                    SET reconcile_mode='AUTO',next_reconcile_at=?,reconcile_reason='MANUAL_REQUEST',
                        version=version+1,update_time=?
                    WHERE id=?
                    """, now, now, id);
            return commandView(id);
        });
    }

    public Map<String, Object> resolve(
            long id, Command command, long actorId, String resolution, String stopProof, List<String> evidenceRefs) {
        if (!List.of("CONFIRMED_SUCCESS", "CONFIRMED_NOT_DONE").contains(resolution)
                || evidenceRefs == null
                || evidenceRefs.isEmpty()
                || evidenceRefs.size() > 20
                || evidenceRefs.stream().anyMatch(ref -> ref == null || ref.isBlank() || ref.length() > 192))
            throw new IllegalArgumentException("Resolution evidence references are required");
        return command(
                id,
                "RESOLVE",
                command,
                actorId,
                Map.of(
                        "resolution",
                        resolution,
                        "stopProof",
                        Objects.requireNonNull(stopProof),
                        "evidenceRefs",
                        List.copyOf(evidenceRefs)),
                execution -> {
                    if (execution.getStoppedAt() == null || !Objects.equals(stopProof, stopProof(id)))
                        throw new BusinessException("JOB_STOP_PROOF_REQUIRED");
                    validateEvidence(execution.getId(), evidenceRefs);
                    kernel.resolveInTransaction(execution.getId(), resolution, List.copyOf(evidenceRefs));
                    return commandView(id);
                });
    }

    private Map<String, Object> command(
            long id,
            String kind,
            Command command,
            long actorId,
            Map<String, Object> semantics,
            Function<JobExecution, Map<String, Object>> mutation) {
        return transactions.execute(tx -> {
            JobExecution hint = require(id);
            authorize(hint, "RESOLVE".equals(kind) ? "RECONCILE" : kind);
            kernel.lockCommandCoordination(hint);
            List<JobDefinition> parents = jdbc.query(
                    "SELECT * FROM job_definition WHERE id=? FOR UPDATE",
                    BeanPropertyRowMapper.newInstance(JobDefinition.class),
                    hint.getDefinitionId());
            if (parents.isEmpty()) throw new BusinessException("JOB_DEFINITION_NOT_FOUND");
            JobDefinition definition = parents.getFirst();
            kernel.lockCommandTrigger(hint);
            JobOwnerPolicy policy = owner(definition.getOwnerNamespace());
            // Domain parents precede the Execution tail; context uses frozen identity without granting execution.
            if (policy != null) policy.lockExecutionParents(kernel.identityContext(hint));
            List<JobExecution> locked = jdbc.query(
                    "SELECT * FROM job_execution WHERE id=? FOR UPDATE",
                    BeanPropertyRowMapper.newInstance(JobExecution.class),
                    id);
            if (locked.isEmpty()) throw new BusinessException("JOB_EXECUTION_NOT_FOUND");
            JobExecution execution = locked.getFirst();
            var request = new TreeMap<String, Object>(semantics);
            request.put("kind", kind);
            request.put("expectedVersion", command.expectedVersion());
            request.put("target", Long.toString(id));
            request.put("actorId", Long.toString(actorId));
            request.put("reasonHash", hash(command.reason()));
            String hash = hash(json.writeValueAsString(request));
            List<JobCommandReceipt> old = jdbc.query(
                    "SELECT * FROM job_command_receipt WHERE namespace=? AND command_kind=? AND target_ref=? AND request_id=?",
                    BeanPropertyRowMapper.newInstance(JobCommandReceipt.class),
                    definition.getOwnerNamespace(),
                    kind,
                    Long.toString(id),
                    command.requestId());
            LocalDateTime now = now();
            if (!old.isEmpty()) {
                JobCommandReceipt prior = old.getFirst();
                if (!prior.getRequestHash().equals(hash)) throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
                if (prior.getExpiresAt() != null && !prior.getExpiresAt().isAfter(now))
                    throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
                return json.readValue(prior.getResultJson(), OBJECT);
            }
            if (execution.getVersion() != command.expectedVersion())
                throw new BusinessException("JOB_VERSION_CONFLICT");
            Map<String, Object> result = mutation.apply(execution);
            JobCommandReceipt receipt = new JobCommandReceipt();
            receipt.setNamespace(definition.getOwnerNamespace());
            receipt.setCommandKind(kind);
            receipt.setTargetRef(Long.toString(id));
            receipt.setRequestId(command.requestId());
            receipt.setRequestHash(hash);
            receipt.setActorId(actorId);
            receipt.setState("DONE");
            String encodedResult = json.writeValueAsString(result);
            receipt.setResultJson(encodedResult);
            int days = JobPolicyRules.integer(settings.current().group("retention"), "dedupDays", 0, 3650);
            receipt.setExpiresAt(days == 0 ? null : now.plusDays(days));
            receipts.insert(receipt);
            audit.append(
                    actorId,
                    definition.getOwnerNamespace(),
                    "EXECUTION",
                    Long.toString(id),
                    kind,
                    (long) execution.getVersion(),
                    ((Number) result.get("version")).longValue(),
                    command.requestId(),
                    Map.of(
                            "reasonCode",
                            kind,
                            "requestId",
                            command.requestId(),
                            "reason",
                            sanitizedReason(command.reason()),
                            "evidenceRefs",
                            semantics.getOrDefault("evidenceRefs", List.of())),
                    JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650));
            return json.readValue(encodedResult, OBJECT);
        });
    }

    private void authorize(JobExecution execution, String action) {
        String namespace = jdbc.queryForObject(
                "SELECT owner_namespace FROM job_definition WHERE id=?", String.class, execution.getDefinitionId());
        JobOwnerPolicy owner = owner(namespace);
        if (owner != null) owner.authorize(action, execution.getDefinitionId());
    }

    private JobOwnerPolicy owner(String namespace) {
        JobOwnerPolicy policy = policies.get(namespace);
        if (policy == null && !"system".equals(namespace)) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        return policy;
    }

    private Map<String, Object> commandView(long id) {
        Map<String, Object> view = projection(jdbc.queryForMap(EXECUTION_BY_ID_SQL, id));
        String proof = stopProof(id);
        if (proof != null) view.put("stopProof", proof);
        return view;
    }

    private String stopProof(long id) {
        JobExecution execution = require(id);
        if (execution.getStoppedAt() == null) return null;
        List<Map<String, Object>> last = jdbc.queryForList(
                "SELECT id,owner_epoch FROM job_attempt WHERE execution_id=? AND kind='EXECUTE' ORDER BY attempt_no DESC LIMIT 1",
                id);
        if (last.isEmpty()) return null;
        return "EXECUTE:" + last.getFirst().get("id") + ":" + last.getFirst().get("owner_epoch");
    }

    private JobExecution require(long id) {
        if (id <= 0) throw new IllegalArgumentException("Invalid execution ID");
        JobExecution row = executions.selectById(id);
        if (row == null) throw new BusinessException("JOB_EXECUTION_NOT_FOUND");
        return row;
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private Map<String, Object> projection(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>();
        row.forEach((key, value) -> {
            String camel = java.util.regex.Pattern.compile("_([a-z])")
                    .matcher(key)
                    .replaceAll(match -> match.group(1).toUpperCase(java.util.Locale.ROOT));
            if (value instanceof Timestamp stamp) value = stamp.toLocalDateTime();
            if (value instanceof LocalDateTime time)
                value = time.toInstant(ZoneOffset.UTC).toString();
            else if ((key.equals("id") || key.endsWith("_id")) && value != null) value = value.toString();
            else if (key.equals("detail_json") && value instanceof String text) {
                value = json.readValue(LogSanitizer.mask(text), OBJECT);
                camel = "details";
            }
            result.put(camel, value);
        });
        return result;
    }

    private void validateEvidence(long executionId, List<String> references) {
        for (String reference : references) {
            if (reference.matches("remote:sha256:[0-9a-f]{64}")) continue;
            if (reference.matches("artifact:[0-9]{1,19}")) {
                long id = Long.parseLong(reference.substring("artifact:".length()));
                Integer valid = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_artifact WHERE id=? AND execution_id=? AND state='AVAILABLE'",
                        Integer.class,
                        id,
                        executionId);
                if (valid != null && valid == 1) continue;
            } else if (reference.matches("audit:[0-9a-f-]{36}")) {
                Integer valid = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_audit_event WHERE event_id=? AND target_type='EXECUTION' AND target_ref=?",
                        Integer.class,
                        reference.substring("audit:".length()),
                        Long.toString(executionId));
                if (valid != null && valid == 1) continue;
            }
            throw new IllegalArgumentException(
                    "Evidence must reference this execution's artifact/audit or a remote receipt SHA-256 digest");
        }
    }

    private static String sanitizedReason(String text) {
        String masked = LogSanitizer.mask(text);
        return masked.replaceAll(
                "(?i)(cookie|authorization|password|secret|access[_-]?token|refresh[_-]?token)[ ]*[:=][ ]*[^ ,;]+",
                "$1=******");
    }

    private static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
