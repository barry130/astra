package com.astral.job.schedule;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobCalendar;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.entity.JobTrigger;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.execution.JobExecutionKernel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Versioned schedule commands that need both the schedule graph and the execution kernel.
 *
 * <p>Kept outside {@link JobScheduleService} because the kernel already depends on the planner, and outside the
 * kernel because these commands must take the graph and calendar locks before any execution row is touched.
 */
@Service
public final class JobScheduleCommandService {
    private static final int CANCEL_LIMIT = 100;
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JobTransactionTemplate transactions;
    private final JobScheduleService schedules;
    private final JobExecutionKernel kernel;
    private final JobCommandReceiptMapper receipts;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final JsonMapper json;

    public JobScheduleCommandService(
            JdbcTemplate jdbc,
            PlatformTransactionManager tx,
            JobScheduleService schedules,
            JobExecutionKernel kernel,
            JobCommandReceiptMapper receipts,
            JobAuditService audit,
            JobSettingsService settings,
            JsonMapper json) {
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(tx);
        this.schedules = schedules;
        this.kernel = kernel;
        this.receipts = receipts;
        this.audit = audit;
        this.settings = settings;
        this.json = json;
    }

    /** Explicitly replays one retained success event as a fresh manual generation of the dependency trigger. */
    public Map<String, Object> replayTrigger(long triggerId, Replay command, long actorId) {
        Objects.requireNonNull(command, "command");
        if (triggerId < 1 || actorId < 1)
            throw new IllegalArgumentException("A trigger and administrator are required");
        JobTrigger hint = schedules.requireTrigger(triggerId);
        return transactions.execute(tx -> {
            // Global order: namespace graph -> calendars -> Definition -> Trigger -> event -> execution.
            // lockOwnedLifecycle acquires every lifecycle parent before the Definition row lock, and the
            // kernel re-enters the same parent set, so no parent lock is ever taken out of order here.
            JobDefinition definition = schedules.lockManualDispatchParents(hint.getDefinitionId());
            JobTrigger row = schedules.lockedTrigger(triggerId);
            LocalDateTime now = schedules.now();
            String hash = replayHash(triggerId, command, actorId);
            JobCommandReceipt prior =
                    receipt(definition.getOwnerNamespace(), "TRIGGER_REPLAY", triggerId, command.requestId());
            if (prior != null) {
                if (!Objects.equals(prior.getActorId(), actorId) || !hash.equals(prior.getRequestHash()))
                    throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
                Map<String, Object> stored = object(prior.getResultJson());
                if ("TOMBSTONE".equals(prior.getState())
                        || stored.isEmpty()
                        || prior.getExpiresAt() != null && !now.isBefore(prior.getExpiresAt()))
                    throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
                return stored;
            }
            if (row.getVersion() != command.expectedVersion()) throw new BusinessException("JOB_VERSION_CONFLICT");
            if ("ARCHIVED".equals(row.getStatus()))
                throw new IllegalArgumentException("Archived trigger cannot replay");
            if (!"DEPENDENCY".equals(row.getType()))
                throw new IllegalArgumentException("Only a dependency trigger replays an event");
            JobOutbox event = lockEvent(command.eventId());
            if (event == null) throw new BusinessException("JOB_EVENT_NOT_RETAINED");
            if (!"EXECUTION_SUCCEEDED".equals(event.getEventType()))
                throw new IllegalArgumentException("Only a succeeded event can be replayed");
            if (row.getUpstreamDefinitionId() != null
                    && !row.getUpstreamDefinitionId().equals(upstreamOf(event)))
                throw new IllegalArgumentException("The event does not belong to the subscribed upstream definition");
            JobExecutionKernel.Receipt execution = kernel.enqueue(
                    definition.getId(),
                    new JobExecutionKernel.ManualRequest(
                            command.requestId(),
                            command.expectedDefinitionVersion(),
                            Map.of(),
                            Map.of(),
                            command.reason()));
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("triggerId", Long.toString(triggerId));
            response.put("eventId", command.eventId());
            response.put("executionId", execution.executionId());
            response.put("executionKey", execution.executionKey());
            response.put("duplicateRequest", execution.duplicateRequest());
            response.put(
                    "dedupExpiresAt",
                    execution.dedupExpiresAt() == null
                            ? null
                            : execution.dedupExpiresAt().toString());
            response.put("dedupProtected", execution.dedupProtected());
            response.put("detailsRetained", execution.detailsRetained());
            store(
                    definition.getOwnerNamespace(),
                    "TRIGGER_REPLAY",
                    triggerId,
                    command.requestId(),
                    hash,
                    actorId,
                    response,
                    now);
            audit.append(
                    actorId,
                    definition.getOwnerNamespace(),
                    "TRIGGER",
                    Long.toString(triggerId),
                    "TRIGGER_REPLAY",
                    (long) command.expectedVersion(),
                    (long) command.expectedVersion(),
                    command.requestId(),
                    Map.of(
                            "eventId",
                            command.eventId(),
                            "executionId",
                            execution.executionId(),
                            "reason",
                            safe(command.reason())),
                    auditDays());
            return response;
        });
    }

    /** Read-only, versioned preview of the executions a calendar change would cancel. */
    public Map<String, Object> previewCalendarCancel(long calendarId) {
        if (calendarId < 1) throw new IllegalArgumentException("A calendar is required");
        JobCalendar calendar = schedules.requireCalendar(calendarId);
        List<Long> ids = affected(calendarId, CANCEL_LIMIT);
        long total = count(calendarId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("calendarId", Long.toString(calendarId));
        response.put("calendarVersion", calendar.getVersion());
        response.put("contentHash", cancelHash(calendarId, calendar.getVersion(), ids));
        response.put("total", total);
        response.put("affected", rows(calendarId, CANCEL_LIMIT));
        response.put("truncated", total > ids.size());
        return response;
    }

    /** Cancels the exact previewed set; a stale calendar version or hash forces a fresh preview. */
    public Map<String, Object> cancelCalendarExecutions(long calendarId, CalendarCancel command, long actorId) {
        Objects.requireNonNull(command, "command");
        if (calendarId < 1 || actorId < 1)
            throw new IllegalArgumentException("A calendar and administrator are required");
        return transactions.execute(tx -> {
            JobCalendar calendar = jdbc.queryForObject(
                    "SELECT * FROM job_calendar WHERE id=? FOR UPDATE",
                    BeanPropertyRowMapper.newInstance(JobCalendar.class),
                    calendarId);
            if (calendar == null) throw new BusinessException("JOB_CALENDAR_NOT_FOUND");
            // The first cancellation changes the affected set. Retries return the signed-off receipt.
            LocalDateTime now = schedules.now();
            String hash = cancelCommandHash(calendarId, command, actorId);
            JobCommandReceipt prior = receipt("system", "CALENDAR_CANCEL", calendarId, command.requestId());
            if (prior != null) {
                if (!Objects.equals(prior.getActorId(), actorId) || !hash.equals(prior.getRequestHash()))
                    throw new BusinessException("JOB_REQUEST_ID_CONFLICT");
                Map<String, Object> stored = object(prior.getResultJson());
                if ("TOMBSTONE".equals(prior.getState())
                        || stored.isEmpty()
                        || prior.getExpiresAt() != null && !now.isBefore(prior.getExpiresAt()))
                    throw new BusinessException("JOB_REQUEST_ID_EXPIRED");
                return stored;
            }
            if (!Objects.equals(calendar.getVersion(), command.calendarVersion()))
                throw new BusinessException("JOB_VERSION_CONFLICT");
            List<Long> ids = affected(calendarId, CANCEL_LIMIT);
            if (!cancelHash(calendarId, calendar.getVersion(), ids).equals(command.contentHash()))
                throw new BusinessException("JOB_VERSION_CONFLICT");
            List<String> cancelled = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (Long id : ids) {
                try {
                    kernel.cancelWaitingInTransaction(id);
                    cancelled.add(Long.toString(id));
                } catch (IllegalStateException busy) {
                    skipped.add(Long.toString(id));
                }
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("calendarId", Long.toString(calendarId));
            response.put("calendarVersion", calendar.getVersion());
            response.put("cancelled", cancelled.size());
            response.put("skipped", skipped.size());
            response.put("executionIds", List.copyOf(cancelled));
            response.put("skippedExecutionIds", List.copyOf(skipped));
            response.put("reason", command.reason());
            store("system", "CALENDAR_CANCEL", calendarId, command.requestId(), hash, actorId, response, now);
            audit.append(
                    actorId,
                    "system",
                    "CALENDAR",
                    Long.toString(calendarId),
                    "CALENDAR_EXECUTIONS_CANCELLED",
                    (long) calendar.getVersion(),
                    (long) calendar.getVersion(),
                    command.requestId(),
                    Map.of(
                            "cancelled", cancelled.size(),
                            "skipped", skipped.size(),
                            "reason", safe(command.reason())),
                    auditDays());
            return response;
        });
    }

    private List<Long> affected(long calendarId, int limit) {
        return jdbc.queryForList("""
                SELECT e.id FROM job_execution e JOIN job_trigger t ON t.id=e.trigger_id
                WHERE t.calendar_id=?
                  AND e.state IN ('READY','SCHEDULED','RETRY_WAIT','BLOCKED','WAITING_AUTH','RUNNING','UNKNOWN')
                ORDER BY e.id LIMIT ?
                """, Long.class, calendarId, limit);
    }

    private long count(long calendarId) {
        Long total = jdbc.queryForObject("""
                SELECT COUNT(*) FROM job_execution e JOIN job_trigger t ON t.id=e.trigger_id
                WHERE t.calendar_id=?
                  AND e.state IN ('READY','SCHEDULED','RETRY_WAIT','BLOCKED','WAITING_AUTH','RUNNING','UNKNOWN')
                """, Long.class, calendarId);
        return total == null ? 0 : total;
    }

    private List<Map<String, Object>> rows(long calendarId, int limit) {
        return jdbc.query(
                """
                SELECT e.id,e.definition_id,e.trigger_id,e.state,e.business_date,e.scheduled_for
                FROM job_execution e JOIN job_trigger t ON t.id=e.trigger_id
                WHERE t.calendar_id=?
                  AND e.state IN ('READY','SCHEDULED','RETRY_WAIT','BLOCKED','WAITING_AUTH','RUNNING','UNKNOWN')
                ORDER BY e.id LIMIT ?
                """,
                (rs, index) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("executionId", Long.toString(rs.getLong("id")));
                    row.put("definitionId", Long.toString(rs.getLong("definition_id")));
                    long trigger = rs.getLong("trigger_id");
                    row.put("triggerId", rs.wasNull() ? null : Long.toString(trigger));
                    row.put("state", rs.getString("state"));
                    java.sql.Date date = rs.getDate("business_date");
                    row.put(
                            "businessDate",
                            date == null ? null : date.toLocalDate().toString());
                    LocalDateTime scheduled = rs.getObject("scheduled_for", LocalDateTime.class);
                    row.put(
                            "scheduledFor",
                            scheduled == null
                                    ? null
                                    : JobScheduleService.instant(scheduled).toString());
                    return row;
                },
                calendarId,
                limit);
    }

    private JobOutbox lockEvent(String eventId) {
        List<JobOutbox> rows = jdbc.query(
                "SELECT * FROM job_outbox WHERE event_id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobOutbox.class),
                eventId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Long upstreamOf(JobOutbox event) {
        Map<String, Object> payload = object(event.getPayloadJson());
        Object definition = payload.get("definitionId");
        if (definition == null) return null;
        try {
            return Long.parseLong(definition.toString());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private JobCommandReceipt receipt(String namespace, String kind, long target, String requestId) {
        List<JobCommandReceipt> rows = jdbc.query(
                """
                SELECT * FROM job_command_receipt
                WHERE namespace=? AND command_kind=? AND target_ref=? AND request_id=?
                FOR UPDATE
                """,
                BeanPropertyRowMapper.newInstance(JobCommandReceipt.class),
                namespace,
                kind,
                Long.toString(target),
                requestId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void store(
            String namespace,
            String kind,
            long target,
            String requestId,
            String hash,
            long actorId,
            Map<String, Object> response,
            LocalDateTime now) {
        JobCommandReceipt receipt = new JobCommandReceipt();
        receipt.setNamespace(namespace);
        receipt.setCommandKind(kind);
        receipt.setTargetRef(Long.toString(target));
        receipt.setRequestId(requestId);
        receipt.setRequestHash(hash);
        receipt.setActorId(actorId);
        receipt.setState("DONE");
        receipt.setResultJson(json.writeValueAsString(response));
        int days = JobPolicyRules.integer(settings.current().group("retention"), "dedupDays", 0, 3650);
        receipt.setExpiresAt(days == 0 ? null : now.plusDays(days));
        receipt.setCreateBy(actorId);
        receipt.setUpdateBy(actorId);
        receipts.insert(receipt);
    }

    private String replayHash(long triggerId, Replay command, long actorId) {
        return sha256("TRIGGER_REPLAY:" + triggerId + ":" + command.expectedVersion() + ":"
                + command.expectedDefinitionVersion() + ":" + command.eventId() + ":" + actorId);
    }

    private String cancelCommandHash(long calendarId, CalendarCancel command, long actorId) {
        return sha256("CALENDAR_CANCEL:" + calendarId + ":" + command.calendarVersion() + ":" + command.contentHash()
                + ":" + actorId);
    }

    private String cancelHash(long calendarId, int version, List<Long> ids) {
        StringBuilder canonical = new StringBuilder("CALENDAR_CANCEL:")
                .append(calendarId)
                .append(':')
                .append(version);
        for (Long id : ids) canonical.append(':').append(id);
        return sha256(canonical.toString());
    }

    private int auditDays() {
        return JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650);
    }

    private Map<String, Object> object(String encoded) {
        return encoded == null || encoded.isBlank() ? Map.of() : json.readValue(encoded, OBJECT);
    }

    private static String safe(String text) {
        if (text == null) return "";
        return text.length() <= 1000 ? text : text.substring(0, 1000);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public record Replay(
            String requestId, int expectedVersion, int expectedDefinitionVersion, String eventId, String reason) {
        public Replay {
            if (requestId == null || requestId.isBlank() || requestId.length() > 128)
                throw new IllegalArgumentException("A replay requires a bounded request id");
            if (expectedVersion < 1 || expectedDefinitionVersion < 1)
                throw new IllegalArgumentException("A replay requires current versions");
            if (eventId == null || eventId.isBlank() || eventId.length() > 128)
                throw new IllegalArgumentException("A replay requires a retained event id");
            if (reason != null && reason.length() > 1000)
                throw new IllegalArgumentException("A replay reason must be bounded");
        }
    }

    public record CalendarCancel(String requestId, int calendarVersion, String contentHash, String reason) {
        public CalendarCancel {
            if (requestId == null || requestId.isBlank() || requestId.length() > 128)
                throw new IllegalArgumentException("A calendar cancel requires a bounded request id");
            if (calendarVersion < 1) throw new IllegalArgumentException("A calendar cancel requires a version");
            if (contentHash == null || contentHash.length() != 64)
                throw new IllegalArgumentException("A calendar cancel requires the preview hash");
            if (reason != null && reason.length() > 1000)
                throw new IllegalArgumentException("A calendar cancel reason must be bounded");
        }
    }
}
