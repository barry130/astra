package com.astral.job.audit;

import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.mapper.JobAuditEventMapper;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Append-only metadata audit. The caller's state change and audit always commit or roll back together. */
@Service
public final class JobAuditService {
    private static final Set<String> SUMMARY_FIELDS = Set.of(
            "changedFields",
            "jobCode",
            "handlerType",
            "status",
            "priority",
            "oldVersion",
            "newVersion",
            "reasonCode",
            "executionId",
            "eventId",
            "definitionId",
            "requestId",
            "reason",
            "evidenceRefs",
            "cancelled",
            "skipped");
    private final JobAuditEventMapper events;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final Validator validator;

    public JobAuditService(JobAuditEventMapper events, JdbcTemplate jdbc, JsonMapper json, Validator validator) {
        this.events = events;
        this.jdbc = jdbc;
        this.json = json;
        this.validator = validator;
    }

    public void append(
            long actorId,
            String namespace,
            String targetType,
            String targetRef,
            String action,
            Long oldVersion,
            Long newVersion,
            String requestId,
            Map<String, Object> summary,
            int retentionDays) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Job audit requires the state mutation transaction");
        }
        if (!SUMMARY_FIELDS.containsAll(summary.keySet()) || retentionDays < 0 || retentionDays > 3650) {
            throw new IllegalArgumentException("Invalid audit metadata");
        }
        String encoded = json.writeValueAsString(summary);
        if (encoded.length() > 16_384) throw new IllegalArgumentException("Audit metadata exceeds its size budget");
        LocalDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        JobAuditEvent event = new JobAuditEvent();
        event.setEventId(UUID.randomUUID().toString());
        event.setActorType(actorId > 0 ? "ADMIN" : "SYSTEM");
        event.setActorId(Long.toString(actorId));
        event.setNamespace(namespace);
        event.setTargetType(targetType);
        event.setTargetRef(targetRef);
        event.setAction(action);
        event.setOldVersion(oldVersion);
        event.setNewVersion(newVersion);
        event.setRequestId(requestId);
        event.setChangeSummaryJson(encoded);
        event.setExpiresAt(retentionDays == 0 ? null : now.plusDays(retentionDays));
        event.setCreateBy(actorId);
        event.setUpdateBy(actorId);
        var violations = validator.validate(event);
        if (!violations.isEmpty()) throw new ConstraintViolationException(violations);
        events.insert(event);
    }
}
