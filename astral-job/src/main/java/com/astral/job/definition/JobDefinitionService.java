package com.astral.job.definition;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Shared host entry for definitions owned by registered namespaces. Entity IDs always use host fill. */
@Service
public final class JobDefinitionService {
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JobDefinitionMapper definitions;
    private final JobHandlerRegistry handlers;
    private final Map<String, JobOwnerPolicy> owners;
    private final JsonMapper json;
    private final Validator validator;
    private final JobAuditService audit;
    private final JobSettingsService settings;

    public JobDefinitionService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            JobDefinitionMapper definitions,
            JobHandlerRegistry handlers,
            Collection<JobOwnerPolicy> policies,
            JsonMapper json,
            Validator validator,
            JobAuditService audit,
            JobSettingsService settings) {
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(transactionManager);
        this.definitions = definitions;
        this.handlers = handlers;
        Map<String, JobOwnerPolicy> index = new LinkedHashMap<>();
        for (JobOwnerPolicy policy : policies) {
            if (index.putIfAbsent(policy.namespace(), policy) != null) {
                throw new IllegalStateException("Duplicate owner policy: " + policy.namespace());
            }
        }
        this.owners = Map.copyOf(index);
        this.json = json;
        this.validator = validator;
        this.audit = audit;
        this.settings = settings;
    }

    /** Joins the account creation transaction; callers must complete both sides of their binding before commit. */
    public JobDefinition createOwnedDraft(
            String namespace,
            String jobCode,
            String name,
            String handlerType,
            Map<String, Object> parameters,
            long actorId) {
        return transactions.execute(tx -> {
            JobOwnerPolicy owner = requireOwner(namespace);
            if (owner != null) owner.authorize("CREATE", 0);
            JobDefinition draft = new JobDefinition();
            draft.setOwnerNamespace(namespace);
            draft.setJobCode(jobCode);
            draft.setName(name);
            draft.setHandlerType(handlerType);
            draft.setParamsJson(json.writeValueAsString(parameters == null ? Map.of() : parameters));
            draft.setPolicyJson("{}");
            draft.setStatus("DRAFT");
            draft.setPriority(0);
            draft.setMaxParallel(1);
            draft.setConcurrencyPolicy("SERIAL");
            draft.setVersion(1);
            draft.setCreateBy(actorId);
            draft.setUpdateBy(actorId);
            validate(draft);
            definitions.insert(draft);
            audit.append(
                    actorId,
                    namespace,
                    "DEFINITION",
                    draft.getId().toString(),
                    "DEFINITION_CREATED",
                    null,
                    1L,
                    null,
                    Map.of("jobCode", jobCode, "handlerType", handlerType, "status", "DRAFT"),
                    auditDays());
            return draft;
        });
    }

    /**
     * Acquires the namespace graph lock and referenced calendar shared locks without taking the Definition row.
     * Callers must then acquire Definition, Trigger and domain rows in the fixed order; this method is reentrant in PostgreSQL.
     */
    public void lockOwnedConfigurationGraph(String namespace, long definitionId) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("An owning transaction is required");
        if (namespace == null || namespace.isBlank()) throw new IllegalArgumentException("Invalid owner namespace");
        jdbc.queryForList(
                "SELECT pg_advisory_xact_lock(hashtextextended(concat('astral:job:graph:', ?),0))", namespace);
        List<Long> calendars = jdbc.queryForList(
                "SELECT DISTINCT calendar_id FROM job_trigger WHERE definition_id=? AND calendar_id IS NOT NULL ORDER BY calendar_id",
                Long.class,
                definitionId);
        for (long calendar : calendars)
            jdbc.queryForList(
                    "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))", "astral:job:calendar:" + calendar);
    }

    /** Definition must be locked before an owning plugin's Site/Account rows. */
    public JobDefinition lockOwned(long id, String action) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("An owning transaction is required");
        }
        JobDefinition definition = locked(id);
        JobOwnerPolicy owner = requireOwner(definition.getOwnerNamespace());
        if (owner != null) owner.authorize(action, id);
        return definition;
    }

    /** Acquires every lifecycle parent before the Definition lock. Callers may then lock domain rows. */
    public JobDefinition lockOwnedLifecycle(long id, String action) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("An owning transaction is required");
        }
        List<JobDefinition> hints = jdbc.query(
                "SELECT * FROM job_definition WHERE id=?", BeanPropertyRowMapper.newInstance(JobDefinition.class), id);
        if (hints.isEmpty()) throw new BusinessException("JOB_DEFINITION_NOT_FOUND");
        JobDefinition hint = hints.getFirst();
        lockOwnedConfigurationGraph(hint.getOwnerNamespace(), id);
        JobDefinition definition = lockOwned(id, action);
        List<Long> triggers =
                jdbc.queryForList("SELECT id FROM job_trigger WHERE definition_id=? ORDER BY id", Long.class, id);
        if (!triggers.isEmpty()) {
            jdbc.queryForList(
                    "SELECT id FROM job_trigger WHERE definition_id=? ORDER BY id FOR UPDATE", Long.class, id);
            jdbc.queryForList("""
                    SELECT id FROM job_dependency_subscription
                    WHERE trigger_id IN (SELECT id FROM job_trigger WHERE definition_id=?)
                    ORDER BY id FOR UPDATE
                    """, Long.class, id);
        }
        return definition;
    }

    /** Explicit lifecycle commands; no general-purpose updateById or state setter is exposed. */
    public JobDefinition transitionOwned(long id, int expectedVersion, String action, long actorId) {
        return transactions.execute(tx -> {
            JobDefinition definition = lockOwnedLifecycle(id, "EDIT");
            if (!Objects.equals(definition.getVersion(), expectedVersion)) {
                throw new BusinessException("JOB_VERSION_CONFLICT");
            }
            String target = switch (action) {
                case "ENABLE", "RESUME" -> "ACTIVE";
                case "PAUSE" -> "PAUSED";
                case "ARCHIVE" -> "ARCHIVED";
                default -> throw new IllegalArgumentException("Unknown definition transition");
            };
            if ("ARCHIVED".equals(definition.getStatus())) {
                if (!"ARCHIVED".equals(target)) throw new BusinessException("JOB_DEFINITION_INACTIVE");
                return definition;
            }
            if ("ARCHIVED".equals(target)) {
                Integer live = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM job_execution WHERE definition_id=?
                        AND state IN ('SCHEDULED','READY','RUNNING','RETRY_WAIT','WAITING_AUTH','BLOCKED','UNKNOWN')
                        """, Integer.class, id);
                if ("ACTIVE".equals(definition.getStatus()) || live != null && live > 0) {
                    throw new BusinessException("JOB_ARCHIVE_REQUIRES_DRAIN");
                }
            }
            if ("ACTIVE".equals(target)) {
                JobOwnerPolicy owner = requireOwner(definition.getOwnerNamespace());
                if (owner != null && !owner.isAvailable()) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
                validate(definition);
            }
            LocalDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
            jdbc.update("""
                    UPDATE job_definition SET status = ?, archived_at = ?, version = version + 1,
                    update_by = ?, update_time = ? WHERE id = ? AND version = ?
                    """, target, "ARCHIVED".equals(target) ? now : null, actorId, now, id, expectedVersion);
            if ("ARCHIVED".equals(target)) {
                jdbc.update("""
                        UPDATE job_trigger SET status = 'ARCHIVED', archived_at = ?, archived_by = ?, next_fire_at = NULL, delay_pending=FALSE,
                        version = version + 1, schedule_version = schedule_version + 1, update_time = ?
                        WHERE definition_id = ? AND status <> 'ARCHIVED'
                        """, now, actorId, now, id);
                jdbc.update("""
                        UPDATE job_dependency_subscription
                        SET effective_to=?,closed_reason='DEFINITION_ARCHIVED',version=version+1,update_time=?
                        WHERE trigger_id IN (SELECT id FROM job_trigger WHERE definition_id=?)
                          AND effective_to IS NULL
                        """, now, now, id);
            }
            audit.append(
                    actorId,
                    definition.getOwnerNamespace(),
                    "DEFINITION",
                    Long.toString(id),
                    "DEFINITION_" + action,
                    (long) expectedVersion,
                    (long) expectedVersion + 1,
                    null,
                    Map.of("status", target),
                    auditDays());
            return definitions.selectById(id);
        });
    }

    public record Page(List<Map<String, Object>> records, long total, int pageNum, int pageSize) {}

    public Map<String, Object> get(long id) {
        JobDefinition row = definitions.selectById(id);
        if (row == null) throw new BusinessException("JOB_DEFINITION_NOT_FOUND");
        JobOwnerPolicy owner = requireOwner(row.getOwnerNamespace());
        if (owner != null) owner.authorize("VIEW", id);
        return view(row);
    }

    public Page page(int pageNum, int pageSize, String namespace, String status, String handlerType) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("Invalid page bounds");
        String namespaceFilter = blankToNull(namespace);
        String statusFilter = blankToNull(status);
        String handlerFilter = blankToNull(handlerType);
        Long total = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM job_definition
                WHERE (CAST(? AS text) IS NULL OR owner_namespace=?)
                  AND (CAST(? AS text) IS NULL OR status=?)
                  AND (CAST(? AS text) IS NULL OR handler_type=?)
                """,
                Long.class,
                namespaceFilter,
                namespaceFilter,
                statusFilter,
                statusFilter,
                handlerFilter,
                handlerFilter);
        List<JobDefinition> rows = jdbc.query(
                """
                SELECT * FROM job_definition
                WHERE (CAST(? AS text) IS NULL OR owner_namespace=?)
                  AND (CAST(? AS text) IS NULL OR status=?)
                  AND (CAST(? AS text) IS NULL OR handler_type=?)
                ORDER BY id DESC LIMIT ? OFFSET ?
                """,
                BeanPropertyRowMapper.newInstance(JobDefinition.class),
                namespaceFilter,
                namespaceFilter,
                statusFilter,
                statusFilter,
                handlerFilter,
                handlerFilter,
                pageSize,
                (long) (pageNum - 1) * pageSize);
        for (JobDefinition row : rows) {
            JobOwnerPolicy owner = requireOwner(row.getOwnerNamespace());
            if (owner != null) owner.authorize("VIEW", row.getId());
        }
        return new Page(rows.stream().map(this::view).toList(), total == null ? 0 : total, pageNum, pageSize);
    }

    public Map<String, Object> create(Map<String, Object> input, long actorId) {
        requireFields(
                input,
                java.util.Set.of(
                        "jobCode",
                        "name",
                        "ownerNamespace",
                        "handlerType",
                        "parameters",
                        "policy",
                        "priority",
                        "maxParallel",
                        "concurrencyPolicy",
                        "description"));
        String namespace = String.valueOf(input.getOrDefault("ownerNamespace", "system"));
        if (!"system".equals(namespace))
            throw new IllegalArgumentException("Owned definitions are created through their plugin");
        return transactions.execute(tx -> {
            JobDefinition draft = new JobDefinition();
            draft.setOwnerNamespace(namespace);
            draft.setJobCode(text(input.get("jobCode"), "jobCode"));
            draft.setHandlerType(text(input.get("handlerType"), "handlerType"));
            draft.setStatus("DRAFT");
            draft.setVersion(1);
            draft.setName(text(input.get("name"), "name"));
            draft.setParamsJson(json.writeValueAsString(JobPolicyRules.object(input.get("parameters"))));
            draft.setPolicyJson(json.writeValueAsString(JobPolicyRules.object(input.get("policy"))));
            draft.setPriority(input.containsKey("priority") ? JobPolicyRules.integer(input, "priority", 0, 9) : 0);
            draft.setMaxParallel(
                    input.containsKey("maxParallel") ? JobPolicyRules.integer(input, "maxParallel", 1, 1024) : 1);
            draft.setConcurrencyPolicy(
                    input.containsKey("concurrencyPolicy")
                            ? text(input.get("concurrencyPolicy"), "concurrencyPolicy")
                            : "SERIAL");
            draft.setDescription(
                    input.get("description") == null ? null : text(input.get("description"), "description"));
            draft.setCreateBy(actorId);
            draft.setUpdateBy(actorId);
            validate(draft);
            definitions.insert(draft);
            audit.append(
                    actorId,
                    namespace,
                    "DEFINITION",
                    draft.getId().toString(),
                    "DEFINITION_CREATED",
                    null,
                    1L,
                    null,
                    Map.of("jobCode", draft.getJobCode(), "handlerType", draft.getHandlerType(), "status", "DRAFT"),
                    auditDays());
            return view(draft);
        });
    }

    /** A full save clears nullable description/policy; a PATCH writes only supplied fields. */
    public Map<String, Object> save(long id, Map<String, Object> input, boolean full, long actorId) {
        requireFields(
                input,
                java.util.Set.of(
                        "expectedVersion",
                        "jobCode",
                        "ownerNamespace",
                        "handlerType",
                        "name",
                        "parameters",
                        "policy",
                        "priority",
                        "maxParallel",
                        "concurrencyPolicy",
                        "description"));
        int expected = JobPolicyRules.integer(input, "expectedVersion", 1, Integer.MAX_VALUE);
        return transactions.execute(tx -> {
            JobDefinition row = lockOwned(id, "EDIT");
            if (row.getVersion() != expected) throw new BusinessException("JOB_VERSION_CONFLICT");
            if ("ARCHIVED".equals(row.getStatus())) throw new BusinessException("JOB_DEFINITION_INACTIVE");
            for (var immutable : Map.of(
                            "jobCode",
                            row.getJobCode(),
                            "ownerNamespace",
                            row.getOwnerNamespace(),
                            "handlerType",
                            row.getHandlerType())
                    .entrySet()) {
                if (input.containsKey(immutable.getKey())
                        && !immutable.getValue().equals(input.get(immutable.getKey()))) {
                    throw new IllegalArgumentException("Immutable definition field: " + immutable.getKey());
                }
            }
            if (full
                    && !input.keySet()
                            .containsAll(java.util.Set.of("name", "priority", "maxParallel", "concurrencyPolicy"))) {
                throw new IllegalArgumentException("Complete definition fields are required");
            }
            Map<String, Object> changes = new LinkedHashMap<>();
            if (input.containsKey("name")) {
                row.setName(text(input.get("name"), "name"));
                changes.put("name", row.getName());
            }
            if (input.containsKey("priority")) {
                row.setPriority(JobPolicyRules.integer(input, "priority", 0, 9));
                changes.put("priority", row.getPriority());
            }
            if (input.containsKey("maxParallel")) {
                row.setMaxParallel(JobPolicyRules.integer(input, "maxParallel", 1, 1024));
                changes.put("max_parallel", row.getMaxParallel());
            }
            if (input.containsKey("concurrencyPolicy")) {
                row.setConcurrencyPolicy(text(input.get("concurrencyPolicy"), "concurrencyPolicy"));
                changes.put("concurrency_policy", row.getConcurrencyPolicy());
            }
            if (full || input.containsKey("parameters")) {
                row.setParamsJson(json.writeValueAsString(JobPolicyRules.object(input.get("parameters"))));
                changes.put("params_json", row.getParamsJson());
            }
            if (full || input.containsKey("policy")) {
                row.setPolicyJson(json.writeValueAsString(JobPolicyRules.object(input.get("policy"))));
                changes.put("policy_json", row.getPolicyJson());
            }
            if (full || input.containsKey("description")) {
                row.setDescription(
                        input.get("description") == null ? null : text(input.get("description"), "description"));
                changes.put("description", row.getDescription());
            }
            validate(row);
            if (!changes.isEmpty())
                jdbc.update(
                        """
                        UPDATE job_definition
                        SET name=?,priority=?,max_parallel=?,concurrency_policy=?,params_json=?,policy_json=?,
                            description=?,update_by=?,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                            version=version+1
                        WHERE id=? AND version=?
                        """,
                        row.getName(),
                        row.getPriority(),
                        row.getMaxParallel(),
                        row.getConcurrencyPolicy(),
                        row.getParamsJson(),
                        row.getPolicyJson(),
                        row.getDescription(),
                        actorId,
                        id,
                        expected);
            audit.append(
                    actorId,
                    row.getOwnerNamespace(),
                    "DEFINITION",
                    Long.toString(id),
                    "DEFINITION_SAVED",
                    (long) expected,
                    (long) expected + (changes.isEmpty() ? 0 : 1),
                    null,
                    Map.of("changedFields", changes.keySet().stream().sorted().toList()),
                    auditDays());
            // JDBC mutations do not invalidate the enclosing MyBatis first-level cache.
            return view(locked(id));
        });
    }

    private Map<String, Object> view(JobDefinition row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", row.getId().toString());
        result.put("version", row.getVersion());
        result.put("jobCode", row.getJobCode());
        result.put("name", row.getName());
        result.put("ownerNamespace", row.getOwnerNamespace());
        result.put("handlerType", row.getHandlerType());
        result.put("status", row.getStatus());
        result.put("priority", row.getPriority());
        result.put("maxParallel", row.getMaxParallel());
        result.put("concurrencyPolicy", row.getConcurrencyPolicy());
        result.put("description", row.getDescription());
        result.put("parameters", json.readValue(row.getParamsJson(), OBJECT));
        result.put("policy", json.readValue(row.getPolicyJson(), OBJECT));
        return result;
    }

    private static String text(Object input, String field) {
        if (!(input instanceof String text) || text.isBlank())
            throw new IllegalArgumentException(field + " is required");
        return text;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static void requireFields(Map<String, Object> input, java.util.Set<String> allowed) {
        if (!allowed.containsAll(input.keySet())) throw new IllegalArgumentException("Unsupported definition fields");
    }

    private JobDefinition locked(long id) {
        if (id <= 0) throw new IllegalArgumentException("Invalid definition ID");
        List<JobDefinition> values = jdbc.query(
                "SELECT * FROM job_definition WHERE id = ? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobDefinition.class),
                id);
        if (values.isEmpty()) throw new BusinessException("JOB_DEFINITION_NOT_FOUND");
        return values.getFirst();
    }

    private JobOwnerPolicy requireOwner(String namespace) {
        if (namespace == null || namespace.isBlank() || namespace.length() > 64) {
            throw new IllegalArgumentException("Invalid owner namespace");
        }
        JobOwnerPolicy owner = owners.get(namespace);
        if (owner == null && !"system".equals(namespace)) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        return owner;
    }

    private int auditDays() {
        return JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650);
    }

    private void validate(JobDefinition definition) {
        JobPolicyRules.effective(settings.current().values(), json.readValue(definition.getPolicyJson(), OBJECT));
        var violations = validator.validate(definition);
        if (!violations.isEmpty()) throw new ConstraintViolationException(violations);
        if (definition.getName() == null
                || definition.getName().isBlank()
                || definition.getJobCode() == null
                || definition.getJobCode().isBlank()) {
            throw new IllegalArgumentException("Definition name and code are required");
        }
        if (definition.getPriority() < 0
                || definition.getPriority() > 9
                || definition.getMaxParallel() < 1
                || definition.getMaxParallel() > 1024
                || !java.util.Set.of("SERIAL", "PARALLEL", "REPLACE", "SKIP_IF_RUNNING")
                        .contains(definition.getConcurrencyPolicy())) {
            throw new IllegalArgumentException("Invalid concurrency or priority policy");
        }
        if (definition.getParamsJson().length() > 262144
                || definition.getPolicyJson().length() > 32768) {
            throw new IllegalArgumentException("Definition configuration exceeds its size budget");
        }
        Map<String, Object> parameters = json.readValue(definition.getParamsJson(), OBJECT);
        handlers.require(definition.getHandlerType()).validate(parameters);
        JobOwnerPolicy owner = requireOwner(definition.getOwnerNamespace());
        if (owner != null) owner.validateParameters(parameters);
    }
}
