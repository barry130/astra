package com.astral.job.circuit;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobCircuit;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.entity.JobResource;
import com.astral.dao.mapper.JobCircuitMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobResourceMapper;
import com.astral.job.api.JobCircuitScope;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobResult;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** PostgreSQL circuit parent state. Callers acquire Definition/domain and sorted Resource parents before lock(). */
@Service
public final class JobCircuitService {
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JobCircuitMapper circuits;
    private final JobResourceMapper resources;
    private final JobOutboxMapper events;
    private final JobSettingsService settings;
    private final JsonMapper json;

    public JobCircuitService(
            JdbcTemplate jdbc,
            JobCircuitMapper circuits,
            JobResourceMapper resources,
            JobOutboxMapper events,
            JobSettingsService settings,
            JsonMapper json) {
        this.jdbc = jdbc;
        this.circuits = circuits;
        this.resources = resources;
        this.events = events;
        this.settings = settings;
        this.json = json;
    }

    public record Policy(
            boolean enabled,
            int failureThreshold,
            int cooldownSeconds,
            int halfOpenPermits,
            int recoverySuccesses,
            int failureWindowSeconds,
            Set<String> errorCategories) {
        public Policy {
            errorCategories = Set.copyOf(errorCategories);
            if (failureThreshold < 1
                    || failureThreshold > 1000
                    || cooldownSeconds < 1
                    || cooldownSeconds > 86400
                    || halfOpenPermits < 1
                    || halfOpenPermits > 10
                    || recoverySuccesses < 1
                    || recoverySuccesses > 1000
                    || failureWindowSeconds < 1
                    || failureWindowSeconds > 86400
                    || errorCategories.isEmpty()
                    || errorCategories.size() > 16
                    || errorCategories.stream()
                            .anyMatch(category -> category == null || !category.matches("[A-Z][A-Z0-9_]{0,63}")))
                throw new IllegalArgumentException("Invalid circuit policy");
        }

        public static Policy from(Map<String, Object> values) {
            Map<String, Object> defaults =
                    JobPolicyRules.object(JobPolicyRules.defaults().get("circuit"));
            Map<String, Object> merged = new LinkedHashMap<>(defaults);
            merged.putAll(values);
            Object configured = merged.getOrDefault("errorCategories", List.of("NETWORK", "REMOTE_SERVICE", "TIMEOUT"));
            if (!(configured instanceof Collection<?> categories))
                throw new IllegalArgumentException("Circuit errorCategories must be a bounded list");
            Set<String> errors = new TreeSet<>();
            for (Object item : categories) {
                if (!(item instanceof String value))
                    throw new IllegalArgumentException("Circuit error category must be a code");
                errors.add(value);
            }
            return new Policy(
                    JobPolicyRules.bool(merged, "enabled"),
                    JobPolicyRules.integer(merged, "failureThreshold", 1, 1000),
                    JobPolicyRules.integer(merged, "cooldownSeconds", 1, 86400),
                    JobPolicyRules.integer(merged, "halfOpenPermits", 1, 10),
                    JobPolicyRules.integer(merged, "recoverySuccesses", 1, 1000),
                    merged.containsKey("failureWindowSeconds")
                            ? JobPolicyRules.integer(merged, "failureWindowSeconds", 1, 86400)
                            : 300,
                    errors);
        }

        Map<String, Object> document() {
            Map<String, Object> map = new TreeMap<>();
            map.put("enabled", enabled);
            map.put("failureThreshold", failureThreshold);
            map.put("cooldownSeconds", cooldownSeconds);
            map.put("halfOpenPermits", halfOpenPermits);
            map.put("recoverySuccesses", recoverySuccesses);
            map.put("failureWindowSeconds", failureWindowSeconds);
            map.put("errorCategories", errorCategories.stream().sorted().toList());
            return map;
        }
    }

    public record Binding(long id, JobCircuitScope scope, Policy policy, String probeResourceKey) {}

    public record Admission(
            Binding binding,
            boolean allowed,
            boolean probe,
            long cycleEpoch,
            int policyVersion,
            LocalDateTime nextProbeAt) {
        public Map<String, Object> checkpoint() {
            return Map.of(
                    "id",
                    Long.toString(binding.id()),
                    "cycleEpoch",
                    cycleEpoch,
                    "policyVersion",
                    policyVersion,
                    "probe",
                    probe);
        }
    }

    public record State(
            long id,
            JobCircuitScope owner,
            String state,
            int failures,
            int successes,
            long cycleEpoch,
            int policyVersion,
            LocalDateTime nextProbeAt,
            int version,
            Policy policy) {}

    /** Creates only missing rows using host entity fill. Existing ownership is never adopted or rewritten. */
    public Binding bind(JobCircuitScope scope, Policy policy) {
        requireTransaction();
        validateDefinition(scope);
        List<Map<String, Object>> prior =
                jdbc.queryForList("SELECT * FROM job_circuit WHERE circuit_key=?", scope.circuitKey());
        if (!prior.isEmpty()) {
            State stored = state(prior.getFirst());
            if (!scope.equals(stored.owner())) throw new BusinessException("JOB_OWNER_MISMATCH");
            return new Binding(stored.id(), scope, policy, scope.probeResourceKey());
        }
        JobResource resource = new JobResource();
        resource.setResourceKey(scope.probeResourceKey());
        resource.setKind("CIRCUIT");
        resource.setEnabled(true);
        resource.setMaxConcurrent(policy.halfOpenPermits());
        resources.insertIfAbsent(resource);
        JobCircuit row = new JobCircuit();
        row.setCircuitKey(scope.circuitKey());
        row.setPolicySnapshotJson(encode(policy, scope));
        circuits.insertOwned(row, scope.ownerNamespace(), scope.kind().name(), scope.ref(), scope.definitionId());
        List<Map<String, Object>> found =
                jdbc.queryForList("SELECT * FROM job_circuit WHERE circuit_key=?", scope.circuitKey());
        if (found.isEmpty()) throw new IllegalStateException("Circuit registration disappeared");
        State stored = state(found.getFirst());
        if (!scope.equals(stored.owner())) throw new BusinessException("JOB_OWNER_MISMATCH");
        return new Binding(stored.id(), scope, policy, scope.probeResourceKey());
    }

    /** Used by maintenance/completion where only this resource parent needs locking. */
    public void lockProbeResource(Binding binding) {
        requireTransaction();
        List<Long> found = jdbc.queryForList(
                "SELECT id FROM job_resource WHERE resource_key=? FOR UPDATE", Long.class, binding.probeResourceKey());
        if (found.isEmpty()) throw new BusinessException("JOB_RESOURCE_UNAVAILABLE");
    }

    public State lock(Binding binding) {
        requireTransaction();
        List<Map<String, Object>> rows =
                jdbc.queryForList("SELECT * FROM job_circuit WHERE id=? FOR UPDATE", binding.id());
        if (rows.isEmpty()) throw new BusinessException("JOB_CIRCUIT_NOT_FOUND");
        State state = state(rows.getFirst());
        if (!state.owner().equals(binding.scope())) throw new BusinessException("JOB_OWNER_MISMATCH");
        if (!state.policy().equals(binding.policy())) {
            jdbc.update("""
                    UPDATE job_circuit SET policy_snapshot_json=?,policy_version=policy_version+1,
                           version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE id=?
                    """, encode(binding.policy(), binding.scope()), binding.id());
            jdbc.update("""
                    UPDATE job_resource SET max_concurrent=?,version=version+1,
                           update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE resource_key=?
                    """, binding.policy().halfOpenPermits(), binding.probeResourceKey());
            state = read(binding.id());
        }
        if (!binding.policy().enabled() && !"CLOSED".equals(state.state())) {
            close(state, "CIRCUIT_DISABLED");
            state = read(binding.id());
        }
        return state;
    }

    /** Caller holds the probe Resource lock. No permit is taken for a CLOSED circuit. */
    public Admission admit(Binding binding) {
        State current = lock(binding);
        LocalDateTime now = now();
        if (!binding.policy().enabled() || "CLOSED".equals(current.state()))
            return admission(binding, current, true, false);
        if ("OPEN".equals(current.state())) {
            if (current.nextProbeAt() != null && current.nextProbeAt().isAfter(now))
                return admission(binding, current, false, false);
            jdbc.update(
                    "UPDATE job_circuit SET state='HALF_OPEN',success_count=0,cycle_epoch=cycle_epoch+1,version=version+1,update_time=? WHERE id=?",
                    now,
                    current.id());
            current = read(current.id());
        }
        if (!"HALF_OPEN".equals(current.state())) throw new IllegalStateException("Unknown persisted circuit state");
        Integer permits = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_permit p JOIN job_resource r ON r.id=p.resource_id WHERE r.resource_key=? AND p.state IN ('ACTIVE','QUARANTINED')",
                Integer.class,
                binding.probeResourceKey());
        return admission(
                binding, current, permits != null && permits < binding.policy().halfOpenPermits(), true);
    }

    /** A claimed worker cannot initiate a new request after its circuit cycle was revoked. */
    public void checkRequest(Binding binding, Map<String, Object> checkpoint) {
        State state = lock(binding);
        Map<String, Object> claim = claim(checkpoint);
        long epoch = longValue(claim.get("cycleEpoch"));
        if (claim.isEmpty()
                || longValue(claim.get("id")) != state.id()
                || longValue(claim.get("policyVersion")) != state.policyVersion()
                || !(claim.get("probe") instanceof Boolean)
                || epoch != state.cycleEpoch()
                || "OPEN".equals(state.state())
                || "HALF_OPEN".equals(state.state()) && !Boolean.TRUE.equals(claim.get("probe")))
            throw new JobGateException("CIRCUIT_OPEN");
    }

    /** Caller holds sorted Resource and Circuit FOR UPDATE parents, then a valid Execution/Attempt fence. This method does not reacquire earlier parents. */
    public void recordResult(
            Binding binding, Map<String, Object> checkpoint, JobResult result, boolean timedOut, boolean cancelled) {
        requireTransaction();
        State current = read(binding.id());
        Map<String, Object> observed = claim(checkpoint);
        if (observed.isEmpty()
                || longValue(observed.get("id")) != current.id()
                || longValue(observed.get("policyVersion")) != current.policyVersion()
                || longValue(observed.get("cycleEpoch")) != current.cycleEpoch()
                || !current.policy().enabled()) return;
        if (cancelled
                || result.outcome() == JobResult.Outcome.UNKNOWN
                || result.outcome() == JobResult.Outcome.AUTH_REQUIRED
                || result.outcome() == JobResult.Outcome.BLOCKED
                || result.outcome() == JobResult.Outcome.YIELD) return;
        boolean success =
                result.outcome() == JobResult.Outcome.SUCCESS || result.outcome() == JobResult.Outcome.ALREADY_DONE;
        if (success) {
            if ("HALF_OPEN".equals(current.state()) && Boolean.TRUE.equals(observed.get("probe"))) {
                int count = current.successes() + 1;
                if (count >= current.policy().recoverySuccesses()) close(current, "PROBE_RECOVERED");
                else jdbc.update("""
                            UPDATE job_circuit SET success_count=?,version=version+1,
                                   update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            WHERE id=?
                            """, count, current.id());
            } else if ("CLOSED".equals(current.state())) jdbc.update("""
                        UPDATE job_circuit SET consecutive_failures=0,window_started_at=NULL,version=version+1,
                               update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=?
                        """, current.id());
            return;
        }
        String category = timedOut ? "TIMEOUT" : result.errorCategory();
        if (category == null
                || Set.of("AUTH", "AUTHENTICATION", "AUTHORIZATION", "CANCELLED", "CALENDAR", "UNKNOWN")
                        .contains(category)
                || !current.policy().errorCategories().contains(category)) return;
        if (result.outcome() != JobResult.Outcome.RETRYABLE_FAILURE
                && result.outcome() != JobResult.Outcome.FINAL_FAILURE
                && !timedOut) return;
        LocalDateTime now = now();
        LocalDateTime window = jdbc.queryForObject(
                "SELECT window_started_at FROM job_circuit WHERE id=?", LocalDateTime.class, current.id());
        boolean windowExpired = window == null
                || !now.isBefore(window.plusSeconds(current.policy().failureWindowSeconds()));
        LocalDateTime activeWindow = windowExpired ? now : window;
        int failures = windowExpired ? 1 : current.failures() + 1;
        if (failures >= current.policy().failureThreshold() || "HALF_OPEN".equals(current.state()))
            open(current, failures, category, activeWindow);
        else
            jdbc.update(
                    "UPDATE job_circuit SET consecutive_failures=?,window_started_at=?,last_reason=?,version=version+1,update_time=? WHERE id=?",
                    failures,
                    activeWindow,
                    category,
                    now,
                    current.id());
    }

    /** Recovery revokes the half-open cycle but does not classify an unknown remote effect as a technical failure. */
    public void probeOwnerLost(Binding binding, Map<String, Object> checkpoint) {
        requireTransaction();
        State current = read(binding.id());
        Map<String, Object> observed = claim(checkpoint);
        if ("HALF_OPEN".equals(current.state())
                && longValue(observed.get("id")) == current.id()
                && longValue(observed.get("policyVersion")) == current.policyVersion()
                && Boolean.TRUE.equals(observed.get("probe"))
                && longValue(observed.get("cycleEpoch")) == current.cycleEpoch())
            open(current, current.failures(), "PROBE_STOP_UNCONFIRMED");
    }

    /** Read-only projection; counter writers must already hold lock(binding) before taking their Execution tail. */
    public State read(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM job_circuit WHERE id=?", id);
        if (rows.isEmpty()) throw new BusinessException("JOB_CIRCUIT_NOT_FOUND");
        return state(rows.getFirst());
    }

    private Admission admission(Binding binding, State state, boolean allowed, boolean probe) {
        return new Admission(binding, allowed, probe, state.cycleEpoch(), state.policyVersion(), state.nextProbeAt());
    }

    private void open(State state, int failures, String reason) {
        open(state, failures, reason, now());
    }

    private void open(State state, int failures, String reason, LocalDateTime window) {
        LocalDateTime now = now();
        jdbc.update(
                "UPDATE job_circuit SET state='OPEN',consecutive_failures=?,success_count=0,window_started_at=?,opened_at=?,next_probe_at=?,last_reason=?,cycle_epoch=cycle_epoch+1,version=version+1,update_time=? WHERE id=?",
                failures,
                window,
                now,
                now.plusSeconds(state.policy().cooldownSeconds()),
                reason,
                now,
                state.id());
        emit(state, "jobCircuitOpened", reason, now);
    }

    private void close(State state, String reason) {
        LocalDateTime now = now();
        jdbc.update(
                "UPDATE job_circuit SET state='CLOSED',consecutive_failures=0,success_count=0,window_started_at=NULL,opened_at=NULL,next_probe_at=NULL,last_reason=?,cycle_epoch=cycle_epoch+1,version=version+1,update_time=? WHERE id=?",
                reason,
                now,
                state.id());
        emit(state, "jobCircuitRecovered", reason, now);
    }

    private void emit(State state, String eventCode, String reason, LocalDateTime now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ownerNamespace", state.owner().ownerNamespace());
        if (state.owner().definitionId() != null)
            payload.put("definitionId", state.owner().definitionId().toString());
        payload.put("reason", reason);
        payload.put("occurredAt", now.toInstant(java.time.ZoneOffset.UTC).toString());
        JobSettingsService.Settings frozen = settings.current();
        payload.put(
                "retention",
                Map.of(
                        "dedupDays",
                        JobPolicyRules.integer(frozen.group("retention"), "dedupDays", 0, 3650),
                        "settingsVersion",
                        frozen.version()));
        JobOutbox event = new JobOutbox();
        event.setEventId(UUID.randomUUID().toString());
        event.setAggregateType("JOB_CIRCUIT");
        event.setAggregateId(state.id());
        event.setEventType(eventCode);
        event.setOccurredAt(now);
        event.setPayloadJson(json.writeValueAsString(payload));
        event.setState("PENDING");
        event.setNextAttemptAt(now);
        event.setAttemptCount(0);
        events.insert(event);
    }

    private State state(Map<String, Object> row) {
        if (row.get("owner_namespace") == null || row.get("scope_kind") == null || row.get("scope_ref") == null)
            throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        Long definition = row.get("definition_id") == null ? null : ((Number) row.get("definition_id")).longValue();
        JobCircuitScope scope = new JobCircuitScope(
                row.get("owner_namespace").toString(),
                JobCircuitScope.Kind.valueOf(row.get("scope_kind").toString()),
                row.get("scope_ref").toString(),
                definition);
        Map<String, Object> snapshot = object(row.get("policy_snapshot_json"));
        Policy policy = Policy.from(
                snapshot.get("policy") instanceof Map<?, ?> ? JobPolicyRules.object(snapshot.get("policy")) : snapshot);
        return new State(
                ((Number) row.get("id")).longValue(),
                scope,
                row.get("state").toString(),
                ((Number) row.get("consecutive_failures")).intValue(),
                ((Number) row.get("success_count")).intValue(),
                ((Number) row.get("cycle_epoch")).longValue(),
                ((Number) row.get("policy_version")).intValue(),
                time(row.get("next_probe_at")),
                ((Number) row.get("version")).intValue(),
                policy);
    }

    private void validateDefinition(JobCircuitScope scope) {
        if (scope.kind() != JobCircuitScope.Kind.DEFINITION) return;
        List<String> owners = jdbc.queryForList(
                "SELECT owner_namespace FROM job_definition WHERE id=?", String.class, scope.definitionId());
        if (owners.isEmpty() || !scope.ownerNamespace().equals(owners.getFirst()))
            throw new BusinessException("JOB_OWNER_MISMATCH");
    }

    private String encode(Policy policy, JobCircuitScope scope) {
        return json.writeValueAsString(
                Map.of("format", 1, "policySource", scope.kind().name(), "policy", policy.document()));
    }

    private Map<String, Object> object(Object value) {
        if (value == null) return Map.of();
        return json.readValue(value.toString(), OBJECT);
    }

    private static Map<String, Object> claim(Map<String, Object> checkpoint) {
        Object claim = checkpoint.get("circuit");
        return claim instanceof Map<?, ?> ? JobPolicyRules.object(claim) : Map.of();
    }

    private static long longValue(Object value) {
        return value == null ? 0 : Long.parseLong(value.toString());
    }

    private static LocalDateTime time(Object value) {
        return value instanceof java.sql.Timestamp timestamp ? timestamp.toLocalDateTime() : (LocalDateTime) value;
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Circuit state requires its caller transaction");
    }
}
