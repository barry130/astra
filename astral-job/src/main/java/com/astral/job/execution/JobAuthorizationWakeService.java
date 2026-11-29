package com.astral.job.execution;

import com.astral.dao.entity.JobOutbox;
import com.astral.job.api.JobAuthorizationWakePolicy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Post-commit wake entry for durable authorization events. The service reads a committed
 * {@code job_outbox} row without any lock, resolves it through the owning plugin's wake policy and
 * hands the frozen identity to the kernel, which re-acquires graph/calendar/definition parent locks
 * in the global order. It never runs inside the emitting transaction, so no outbox lock is held
 * while parent locks are taken, and a failed wake never acknowledges or suppresses the event:
 * expansion and delivery continue, and the next durable event or maintenance scan retries.
 */
@Service
public final class JobAuthorizationWakeService {
    private static final Logger log = LoggerFactory.getLogger(JobAuthorizationWakeService.class);
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final JobExecutionKernel kernel;
    private final Map<String, JobAuthorizationWakePolicy> policies = new HashMap<>();

    public JobAuthorizationWakeService(
            JdbcTemplate jdbc,
            JsonMapper json,
            JobExecutionKernel kernel,
            List<JobAuthorizationWakePolicy> registered) {
        this.jdbc = jdbc;
        this.json = json;
        this.kernel = kernel;
        for (JobAuthorizationWakePolicy policy : registered)
            for (String eventType : policy.eventTypes()) {
                JobAuthorizationWakePolicy prior = policies.putIfAbsent(eventType, policy);
                if (prior != null && prior != policy)
                    throw new IllegalStateException("Duplicate authorization wake event type: " + eventType);
            }
    }

    /** Wakes every current-business-date WAITING_AUTH execution addressed by one durable event. Idempotent. */
    public int wake(String eventId) {
        if (eventId == null || eventId.isBlank()) return 0;
        List<JobOutbox> rows = jdbc.query(
                "SELECT * FROM job_outbox WHERE event_id=?",
                BeanPropertyRowMapper.newInstance(JobOutbox.class),
                eventId);
        if (rows.isEmpty()) return 0;
        JobOutbox event = rows.getFirst();
        JobAuthorizationWakePolicy policy = policies.get(event.getEventType());
        if (policy == null) return 0;
        Map<String, Object> payload =
                event.getPayloadJson() == null || event.getPayloadJson().isBlank()
                        ? Map.of()
                        : json.readValue(event.getPayloadJson(), OBJECT);
        JobAuthorizationWakePolicy.Wake target =
                policy.resolve(event.getEventType(), payload).orElse(null);
        if (target == null) return 0;
        return kernel.wakeWaitingAuth(policy.namespace(), target.businessKey(), target.businessDate(), eventId);
    }

    /** Best-effort entry for the delivery expansion loop: expansion continues regardless of wake failures. */
    public void wakeQuietly(String eventId) {
        try {
            wake(eventId);
        } catch (RuntimeException failure) {
            log.warn("Authorization wake deferred for outbox event {}", eventId, failure);
        }
    }
}
