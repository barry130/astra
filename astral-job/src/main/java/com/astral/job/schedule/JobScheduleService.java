package com.astral.job.schedule;

import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobCalendar;
import com.astral.dao.entity.JobCalendarDate;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobDependencySubscription;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobTrigger;
import com.astral.dao.mapper.JobCalendarDateMapper;
import com.astral.dao.mapper.JobCalendarMapper;
import com.astral.dao.mapper.JobDependencySubscriptionMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.definition.JobDefinitionService;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Persistent configuration and planning; graph/calendar coordination always precedes Definition locks. */
@Service
public final class JobScheduleService {
    private static final TypeReference<List<Integer>> DAYS = new TypeReference<>() {};
    private static final Set<String> TRIGGER_FIELDS = Set.of(
            "expectedVersion",
            "expectedDefinitionVersion",
            "name",
            "type",
            "status",
            "timezone",
            "expression",
            "intervalSeconds",
            "anchorAt",
            "windowStart",
            "windowEnd",
            "fireAt",
            "upstreamDefinitionId",
            "onOutcome",
            "calendarId",
            "startAt",
            "endAt",
            "misfirePolicy",
            "misfireGraceSeconds",
            "catchUpLimit",
            "catchUpAgeSeconds",
            "jitterSeconds",
            "count");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JobTriggerMapper triggers;
    private final JobCalendarMapper calendars;
    private final JobCalendarDateMapper dates;
    private final JobDependencySubscriptionMapper subscriptions;
    private final JobDefinitionService definitions;
    private final JobAuditService audit;
    private final JobSettingsService settings;
    private final JsonMapper json;
    private final Validator validator;
    private final JobTriggerPlanner planner = new JobTriggerPlanner();

    public JobScheduleService(
            JdbcTemplate jdbc,
            PlatformTransactionManager tx,
            JobTriggerMapper triggers,
            JobCalendarMapper calendars,
            JobCalendarDateMapper dates,
            JobDependencySubscriptionMapper subscriptions,
            JobDefinitionService definitions,
            JobAuditService audit,
            JobSettingsService settings,
            JsonMapper json,
            Validator validator) {
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(tx);
        this.triggers = triggers;
        this.calendars = calendars;
        this.dates = dates;
        this.subscriptions = subscriptions;
        this.definitions = definitions;
        this.audit = audit;
        this.settings = settings;
        this.json = json;
        this.validator = validator;
    }

    public void graphLock(String namespace, boolean exclusive) {
        requireTransaction();
        jdbc.queryForList(
                exclusive
                        ? "SELECT pg_advisory_xact_lock(hashtextextended(?,0))"
                        : "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))",
                "astral:job:graph:" + namespace);
    }

    public void calendarLock(long id, boolean exclusive) {
        requireTransaction();
        jdbc.queryForList(
                exclusive
                        ? "SELECT pg_advisory_xact_lock(hashtextextended(?,0))"
                        : "SELECT pg_advisory_xact_lock_shared(hashtextextended(?,0))",
                "astral:job:calendar:" + id);
    }

    public List<Map<String, Object>> listTriggers(long definitionId) {
        definitions.get(definitionId);
        return jdbc
                .query(
                        "SELECT * FROM job_trigger WHERE definition_id=? ORDER BY id",
                        BeanPropertyRowMapper.newInstance(JobTrigger.class),
                        definitionId)
                .stream()
                .map(this::view)
                .toList();
    }

    public Map<String, Object> saveTrigger(long definitionId, Long triggerId, Map<String, Object> input, long actorId) {
        fields(input, TRIGGER_FIELDS);
        JobDefinition hint = definition(definitionId);
        Long incomingCalendar = id(input.get("calendarId"));
        return transactions.execute(tx -> {
            graphLock(hint.getOwnerNamespace(), true);
            JobTrigger previous = triggerId == null ? null : requireTrigger(triggerId);
            if (previous != null && previous.getDefinitionId() != definitionId)
                throw new IllegalArgumentException("Trigger definition mismatch");
            var calendarIds = new TreeSet<Long>();
            if (incomingCalendar != null) calendarIds.add(incomingCalendar);
            if (previous != null && previous.getCalendarId() != null) calendarIds.add(previous.getCalendarId());
            for (long calendarId : calendarIds) calendarLock(calendarId, false);
            Long upstream = id(input.get("upstreamDefinitionId"));
            var definitionIds = new TreeSet<Long>();
            definitionIds.add(definitionId);
            if (upstream != null) definitionIds.add(upstream);
            Map<Long, JobDefinition> locked = new LinkedHashMap<>();
            for (long key : definitionIds)
                locked.put(key, definitions.lockOwned(key, key == definitionId ? "EDIT" : "VIEW"));
            JobDefinition owner = locked.get(definitionId);
            int expected = integer(
                    input, triggerId == null ? "expectedDefinitionVersion" : "expectedVersion", 1, Integer.MAX_VALUE);
            if (triggerId == null && owner.getVersion() != expected)
                throw new BusinessException("JOB_VERSION_CONFLICT");
            if ("ARCHIVED".equals(owner.getStatus())) throw new BusinessException("JOB_DEFINITION_INACTIVE");
            JobTrigger row = previous == null ? new JobTrigger() : lockedTrigger(triggerId);
            if (previous != null && (row.getVersion() != expected || "ARCHIVED".equals(row.getStatus())))
                throw new BusinessException("JOB_VERSION_CONFLICT");
            boolean pending = previous != null && Boolean.TRUE.equals(previous.getDelayPending());
            String oldType = previous == null ? null : previous.getType();
            row.setDefinitionId(definitionId);
            apply(row, input);
            if (upstream != null) {
                JobDefinition parent = locked.get(upstream);
                if (!parent.getOwnerNamespace().equals(owner.getOwnerNamespace()))
                    throw new IllegalArgumentException("Dependency must share owner namespace");
                checkCycle(definitionId, upstream, triggerId);
            }
            row.setDefinitionId(definitionId);
            row.setCalendarId(incomingCalendar);
            if (incomingCalendar != null) {
                jdbc.queryForList("SELECT id FROM job_calendar WHERE id=? FOR SHARE", Long.class, incomingCalendar);
                row.setCalendarVersion(requireCalendar(incomingCalendar).getVersion());
            } else row.setCalendarVersion(null);
            row.setScheduleVersion(previous == null ? 1 : previous.getScheduleVersion() + 1);
            row.setVersion(previous == null ? 1 : previous.getVersion() + 1);
            row.setCreateBy(previous == null ? actorId : previous.getCreateBy());
            row.setUpdateBy(actorId);
            LocalDateTime now = now();
            if (previous == null) {
                row.setDelayPending(false);
                row.setNextFireAt(first(row, now));
                triggers.insert(row);
            } else {
                row.setDelayPending(pending && "FIXED_DELAY".equals(oldType) && "FIXED_DELAY".equals(row.getType()));
                if (Boolean.TRUE.equals(row.getDelayPending())) row.setNextFireAt(null);
                else row.setNextFireAt(first(row, now));
                updateTrigger(row, actorId);
                closeSubscription(row.getId(), now, "CONFIGURATION_CHANGED");
            }
            if ("DEPENDENCY".equals(row.getType()) && "ACTIVE".equals(row.getStatus())) openSubscription(row, now);
            audit.append(
                    actorId,
                    owner.getOwnerNamespace(),
                    "TRIGGER",
                    row.getId().toString(),
                    "TRIGGER_SAVED",
                    previous == null ? null : (long) expected,
                    (long) row.getVersion(),
                    null,
                    Map.of("changedFields", input.keySet().stream().sorted().toList()),
                    auditDays());
            return view(requireTrigger(row.getId()));
        });
    }

    public Map<String, Object> transitionTrigger(long id, int expectedVersion, String action, long actorId) {
        JobTrigger hint = requireTrigger(id);
        JobDefinition owner = definition(hint.getDefinitionId());
        return transactions.execute(tx -> {
            graphLock(owner.getOwnerNamespace(), true);
            if (hint.getCalendarId() != null) calendarLock(hint.getCalendarId(), false);
            definitions.lockOwned(hint.getDefinitionId(), "EDIT");
            JobTrigger row = lockedTrigger(id);
            if (row.getVersion() != expectedVersion) throw new BusinessException("JOB_VERSION_CONFLICT");
            if ("ARCHIVED".equals(row.getStatus())) {
                if ("ARCHIVE".equals(action)) return view(row);
                throw new IllegalArgumentException("Archived trigger cannot resume");
            }
            LocalDateTime now = now();
            closeSubscription(id, now, action);
            switch (action) {
                case "PAUSE" -> row.setStatus("PAUSED");
                case "RESUME" -> {
                    if ("COMPLETED".equals(row.getStatus()))
                        throw new IllegalArgumentException("Completed trigger requires reset-anchor");
                    row.setStatus("ACTIVE");
                }
                case "ARCHIVE" -> {
                    row.setStatus("ARCHIVED");
                    row.setArchivedAt(now);
                    row.setArchivedBy(actorId);
                    row.setNextFireAt(null);
                    row.setDelayPending(false);
                }
                case "RESET_ANCHOR" -> {
                    row.setAnchorAt(now);
                    if ("ONCE".equals(row.getType())) row.setOnceAt(now);
                    row.setDelayPending(false);
                    row.setLastExecutionRef(null);
                    row.setStatus("ACTIVE");
                    row.setNextFireAt(first(row, now));
                }
                default -> throw new IllegalArgumentException("Unsupported trigger action");
            }
            row.setVersion(row.getVersion() + 1);
            // Pause/resume preserves stored times/jitter. A reset creates a new schedule identity.
            if ("RESET_ANCHOR".equals(action)) row.setScheduleVersion(row.getScheduleVersion() + 1);
            if ("DEPENDENCY".equals(row.getType()) && "ACTIVE".equals(row.getStatus())) openSubscription(row, now);
            updateTrigger(row, actorId);
            audit.append(
                    actorId,
                    owner.getOwnerNamespace(),
                    "TRIGGER",
                    Long.toString(id),
                    "TRIGGER_" + action,
                    (long) expectedVersion,
                    (long) row.getVersion(),
                    null,
                    Map.of("status", row.getStatus()),
                    auditDays());
            return view(row);
        });
    }

    private void apply(JobTrigger row, Map<String, Object> input) {
        row.setName(text(input.get("name"), "name"));
        row.setType(text(input.get("type"), "type"));
        row.setStatus(input.get("status") == null ? "PAUSED" : text(input.get("status"), "status"));
        if (!Set.of("ACTIVE", "PAUSED").contains(row.getStatus()))
            throw new IllegalArgumentException("Invalid trigger status");
        row.setTimezone(text(input.get("timezone"), "timezone"));
        ZoneId.of(row.getTimezone());
        row.setExpression(
                input.get("expression") == null
                        ? null
                        : normalizeCron(input.get("expression").toString()));
        row.setIntervalSeconds(
                input.get("intervalSeconds") == null ? null : integer(input, "intervalSeconds", 1, 31_536_000));
        row.setAnchorAt(time(input.get("anchorAt")));
        row.setOnceAt(time(input.get("fireAt")));
        row.setWindowStart(
                input.get("windowStart") == null
                        ? null
                        : LocalTime.parse(input.get("windowStart").toString()).toString());
        row.setWindowEnd(
                input.get("windowEnd") == null
                        ? null
                        : LocalTime.parse(input.get("windowEnd").toString()).toString());
        row.setUpstreamDefinitionId(id(input.get("upstreamDefinitionId")));
        row.setStartAt(time(input.get("startAt")));
        row.setEndAt(time(input.get("endAt")));
        row.setMisfirePolicy(
                input.get("misfirePolicy") == null
                        ? "SKIP"
                        : MisfirePolicy.valueOf(input.get("misfirePolicy").toString())
                                .name());
        row.setMisfireGraceSeconds(optionalInt(input, "misfireGraceSeconds", 60, 0, 86400));
        row.setCatchUpLimit(optionalInt(input, "catchUpLimit", 20, 1, 1000));
        row.setCatchUpAgeSeconds(optionalInt(input, "catchUpAgeSeconds", 86400, 1, 2592000));
        row.setJitterSeconds(optionalInt(input, "jitterSeconds", 0, 0, 300));
        if (row.getStartAt() != null
                && row.getEndAt() != null
                && !row.getStartAt().isBefore(row.getEndAt()))
            throw new IllegalArgumentException("Invalid trigger validity interval");
        if ("FIXED_RATE".equals(row.getType()) && row.getAnchorAt() == null) row.setAnchorAt(now());
        if ("DEPENDENCY".equals(row.getType()) && row.getUpstreamDefinitionId() == null)
            throw new IllegalArgumentException("upstreamDefinitionId is required");
        if (!"DEPENDENCY".equals(row.getType()) && row.getUpstreamDefinitionId() != null)
            throw new IllegalArgumentException("upstreamDefinitionId only applies to dependencies");
        if (input.get("onOutcome") != null
                && !List.of("SUCCESS", "SUCCEEDED")
                        .contains(input.get("onOutcome").toString()))
            throw new IllegalArgumentException("Dependencies require successful outcomes");
        schedule(row);
        for (String field : List.of("name", "type", "timezone", "expression")) {
            var violations = validator.validateProperty(row, field);
            if (!violations.isEmpty()) throw new ConstraintViolationException(violations);
        }
    }

    public JobSchedule schedule(JobTrigger row) {
        return new JobSchedule(
                TriggerType.valueOf(row.getType()),
                row.getExpression(),
                ZoneId.of(row.getTimezone()),
                row.getIntervalSeconds() == null ? 0 : row.getIntervalSeconds(),
                row.getAnchorAt() == null ? null : instant(row.getAnchorAt()),
                row.getWindowStart() == null ? null : LocalTime.parse(row.getWindowStart()),
                row.getWindowEnd() == null ? null : LocalTime.parse(row.getWindowEnd()),
                row.getOnceAt() == null ? null : instant(row.getOnceAt()),
                row.getJitterSeconds() == null ? 0 : row.getJitterSeconds());
    }

    public LocalDateTime first(JobTrigger row, LocalDateTime now) {
        if ("DEPENDENCY".equals(row.getType())) return null;
        if ("FIXED_DELAY".equals(row.getType()))
            return later(row.getAnchorAt() == null ? now : row.getAnchorAt(), row.getStartAt());
        if ("ONCE".equals(row.getType())) return row.getOnceAt();
        if ("DAILY_WINDOW".equals(row.getType())) {
            JobSchedule schedule = schedule(row);
            LocalDateTime start = later(now, row.getStartAt());
            long window = java.time.Duration.between(schedule.windowStart(), schedule.windowEnd())
                    .toSeconds();
            Instant candidate = planner.nextDailyWindow(
                    schedule.windowStart(),
                    schedule.windowEnd(),
                    Math.max(0, window - 1),
                    schedule.zone(),
                    instant(start),
                    ThreadLocalRandom.current());
            LocalDateTime result = utc(candidate);
            return row.getEndAt() != null && result.isAfter(row.getEndAt()) ? null : result;
        }
        LocalDateTime after = row.getStartAt() != null && row.getStartAt().isAfter(now)
                ? row.getStartAt().minusNanos(1)
                : now;
        return next(row, after);
    }

    public LocalDateTime next(JobTrigger row, LocalDateTime after) {
        if ("DEPENDENCY".equals(row.getType()) || "ONCE".equals(row.getType())) return null;
        JobSchedule schedule = schedule(row);
        Instant candidate;
        if ("DAILY_WINDOW".equals(row.getType())) {
            long window = java.time.Duration.between(schedule.windowStart(), schedule.windowEnd())
                    .toSeconds();
            Instant dayAfter = instant(after)
                    .atZone(schedule.zone())
                    .toLocalDate()
                    .plusDays(1)
                    .atStartOfDay(schedule.zone())
                    .toInstant()
                    .minusNanos(1);
            candidate = planner.nextDailyWindow(
                    schedule.windowStart(),
                    schedule.windowEnd(),
                    Math.max(0, window - 1),
                    schedule.zone(),
                    dayAfter,
                    ThreadLocalRandom.current());
        } else if ("FIXED_DELAY".equals(row.getType()))
            candidate = instant(after).plusSeconds(row.getIntervalSeconds());
        else {
            var planned = planner.next(schedule, instant(after), ThreadLocalRandom.current());
            candidate = planned == null ? null : planned.scheduledFor();
        }
        if (candidate == null) return null;
        LocalDateTime result = utc(candidate);
        return row.getEndAt() != null && result.isAfter(row.getEndAt()) ? null : result;
    }

    public boolean allowed(Long calendarId, LocalDateTime candidate) {
        if (calendarId == null) return true;
        JobCalendar calendar = requireCalendar(calendarId);
        if (!Boolean.TRUE.equals(calendar.getEnabled())) throw new IllegalStateException("CALENDAR_DISABLED");
        LocalDate date =
                instant(candidate).atZone(ZoneId.of(calendar.getTimezone())).toLocalDate();
        List<String> exception = jdbc.queryForList(
                "SELECT action FROM job_calendar_date WHERE calendar_id=? AND local_date=?",
                String.class,
                calendarId,
                date);
        if (!exception.isEmpty()) return "ALLOW".equals(exception.getFirst());
        List<Integer> weekdays = weekdays(calendar.getExcludedWeekdays());
        return !weekdays.contains(date.getDayOfWeek().getValue());
    }

    public LocalDateTime legalNext(JobTrigger row, LocalDateTime candidate) {
        for (int index = 0; candidate != null && index < 400; index++) {
            if (row.getEndAt() != null && candidate.isAfter(row.getEndAt())) return null;
            if (allowed(row.getCalendarId(), candidate)) return candidate;
            if ("ONCE".equals(row.getType()) || "DEPENDENCY".equals(row.getType())) return candidate;
            if ("FIXED_DELAY".equals(row.getType())) {
                JobCalendar calendar = requireCalendar(Objects.requireNonNull(row.getCalendarId()));
                ZoneId zone = ZoneId.of(calendar.getTimezone());
                candidate = utc(instant(candidate)
                        .atZone(zone)
                        .toLocalDate()
                        .plusDays(1)
                        .atStartOfDay(zone)
                        .toInstant());
            } else candidate = next(row, candidate);
        }
        if (candidate != null) throw new IllegalStateException("PREVIEW_LIMIT_REACHED");
        return null;
    }

    /** Compatibility adapter: existing clients still receive the original moment list. */
    public List<Map<String, Object>> preview(Map<String, Object> input, int count) {
        return previewDetailed(input, count, null).moments();
    }

    public record TriggerPreview(
            List<Map<String, Object>> moments,
            String normalizedExpression,
            String stopReason,
            int scannedCandidates,
            String asOfUtc,
            String horizonUtc,
            boolean eventDriven,
            boolean continuationRequiresCompletion,
            boolean randomWindowFixed) {
        public TriggerPreview {
            moments = List.copyOf(moments);
        }
    }

    /** One request clock and one candidate budget; this never rewrites a persisted plan. */
    public TriggerPreview previewDetailed(Map<String, Object> input, int count, Instant requestedAsOf) {
        fields(input, TRIGGER_FIELDS);
        if (count < 1 || count > 10) throw new IllegalArgumentException("Preview count must be [1,10]");
        Instant asOf = requestedAsOf == null ? instant(now()) : requestedAsOf;
        Instant horizon;
        try {
            horizon = asOf.atZone(ZoneOffset.UTC).plusYears(5).toInstant();
        } catch (java.time.DateTimeException overflow) {
            throw new IllegalArgumentException("asOf is outside the supported preview range", overflow);
        }
        var effective = new LinkedHashMap<>(input);
        if ("FIXED_RATE".equals(input.get("type")) && input.get("anchorAt") == null)
            effective.put("anchorAt", asOf.toString());
        JobTrigger row = new JobTrigger();
        apply(row, effective);
        row.setCalendarId(id(input.get("calendarId")));
        boolean eventDriven = "DEPENDENCY".equals(row.getType());
        boolean afterCompletion = "FIXED_DELAY".equals(row.getType());
        String normalized = "CRON".equals(row.getType()) ? row.getExpression() : null;
        List<Map<String, Object>> moments = new ArrayList<>();
        Instant cursor = row.getStartAt() != null && instant(row.getStartAt()).isAfter(asOf)
                ? instant(row.getStartAt()).minusNanos(1)
                : asOf;
        String stop = null;
        int scanned = 0;
        if (eventDriven)
            return new TriggerPreview(
                    moments, normalized, null, 0, asOf.toString(), horizon.toString(), true, false, true);
        while (moments.size() < count && scanned < 400) {
            Instant candidate;
            if ("CRON".equals(row.getType())) {
                var search =
                        planner.searchCron(normalized, ZoneId.of(row.getTimezone()), cursor, 400 - scanned, horizon);
                scanned += search.scannedCandidates();
                if (search.status() != JobTriggerPlanner.CronSearchStatus.FOUND) {
                    stop = search.status().name();
                    break;
                }
                candidate = search.fireAt();
            } else {
                JobSchedule schedule = schedule(row);
                candidate = switch (schedule.type()) {
                    case FIXED_RATE -> planner.nextFixedRate(schedule.anchor(), schedule.intervalSeconds(), cursor);
                    case DAILY_WINDOW ->
                        planner.nextDailyWindow(schedule.windowStart(), schedule.windowEnd(), schedule.zone(), cursor);
                    case ONCE -> schedule.onceAt().isAfter(cursor) ? schedule.onceAt() : null;
                    case FIXED_DELAY ->
                        instant(later(row.getAnchorAt() == null ? utc(asOf) : row.getAnchorAt(), row.getStartAt()));
                    default -> null;
                };
                scanned++;
                if (candidate == null) {
                    stop = "NO_NEXT_FIRE";
                    break;
                }
                if (candidate.isAfter(horizon)) {
                    stop = "PREVIEW_LIMIT_REACHED";
                    break;
                }
            }
            if (row.getEndAt() != null && candidate.isAfter(instant(row.getEndAt()))) {
                stop = "NO_NEXT_FIRE";
                break;
            }
            if (allowed(row.getCalendarId(), utc(candidate))) {
                var local = candidate.atZone(ZoneId.of(row.getTimezone()));
                var moment = new LinkedHashMap<String, Object>();
                moment.put("fireAt", candidate.toString());
                moment.put("utc", candidate.toString());
                moment.put("localOffset", local.toString());
                moment.put("jitterFrom", candidate.toString());
                Instant latest = "DAILY_WINDOW".equals(row.getType())
                        ? local.toLocalDate()
                                .atTime(LocalTime.parse(row.getWindowEnd()))
                                .atZone(local.getZone())
                                .toInstant()
                                .minusNanos(1)
                        : candidate.plusSeconds(row.getJitterSeconds());
                if (row.getEndAt() != null && latest.isAfter(instant(row.getEndAt()))) latest = instant(row.getEndAt());
                moment.put("jitterTo", latest.toString());
                moments.add(moment);
            }
            // Only the initial fixed-delay point is knowable before its predecessor actually terminates.
            if (afterCompletion) break;
            cursor = candidate;
        }
        if (!afterCompletion && moments.size() < count && stop == null) stop = "PREVIEW_LIMIT_REACHED";
        return new TriggerPreview(
                moments,
                normalized,
                stop,
                scanned,
                asOf.toString(),
                horizon.toString(),
                false,
                afterCompletion,
                !"DAILY_WINDOW".equals(row.getType()));
    }

    public record CalendarPage(List<Map<String, Object>> records, long total, int pageNum, int pageSize) {}

    public CalendarPage listCalendars(int pageNum, int pageSize) {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100) throw new IllegalArgumentException("Invalid page bounds");
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM job_calendar", Long.class);
        List<JobCalendar> rows = jdbc.query(
                "SELECT * FROM job_calendar ORDER BY id DESC LIMIT ? OFFSET ?",
                BeanPropertyRowMapper.newInstance(JobCalendar.class),
                pageSize,
                (long) (pageNum - 1) * pageSize);
        return new CalendarPage(
                rows.stream().map(this::calendarView).toList(), total == null ? 0 : total, pageNum, pageSize);
    }

    public Map<String, Object> calendar(long id) {
        return calendarView(requireCalendar(id));
    }

    public Map<String, Object> saveCalendar(Long calendarId, Map<String, Object> input, long actorId) {
        fields(input, Set.of("expectedVersion", "name", "timezone", "enabled", "description", "weekdayRule"));
        return transactions.execute(tx -> {
            if (calendarId != null) calendarLock(calendarId, true);
            List<JobTrigger> references = calendarId == null ? List.of() : lockCalendarReferences(calendarId);
            JobCalendar row = calendarId == null ? new JobCalendar() : lockedCalendar(calendarId);
            int expected = calendarId == null ? 0 : integer(input, "expectedVersion", 1, Integer.MAX_VALUE);
            if (calendarId != null && row.getVersion() != expected) throw new BusinessException("JOB_VERSION_CONFLICT");
            row.setName(text(input.get("name"), "name"));
            row.setTimezone(text(input.get("timezone"), "timezone"));
            ZoneId.of(row.getTimezone());
            row.setDescription(
                    input.get("description") == null
                            ? null
                            : input.get("description").toString());
            row.setEnabled(
                    input.get("enabled") == null
                            ? calendarId == null || Boolean.TRUE.equals(row.getEnabled())
                            : JobPolicyRules.bool(input, "enabled"));
            Object days = input.get("weekdayRule");
            if (days != null && !(days instanceof Collection<?>))
                throw new IllegalArgumentException("weekdayRule must be an array");
            var weekdays = new TreeSet<Integer>();
            if (days instanceof Collection<?> values)
                for (Object value : values) weekdays.add(JobPolicyRules.integer(Map.of("day", value), "day", 1, 7));
            row.setExcludedWeekdays(json.writeValueAsString(weekdays));
            row.setVersion(calendarId == null ? 1 : expected + 1);
            row.setUpdateBy(actorId);
            var violations = validator.validate(row);
            if (!violations.isEmpty()) throw new ConstraintViolationException(violations);
            if (calendarId == null) {
                row.setCreateBy(actorId);
                calendars.insert(row);
            } else
                jdbc.update(
                        """
                        UPDATE job_calendar
                        SET name=?,timezone=?,excluded_weekdays=?,enabled=?,description=?,
                            version=version+1,update_by=?,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                        WHERE id=?
                        """,
                        row.getName(),
                        row.getTimezone(),
                        row.getExcludedWeekdays(),
                        row.getEnabled(),
                        row.getDescription(),
                        actorId,
                        calendarId);
            replanCalendar(references, row, actorId);
            audit.append(
                    actorId,
                    "system",
                    "CALENDAR",
                    row.getId().toString(),
                    "CALENDAR_SAVED",
                    calendarId == null ? null : (long) expected,
                    (long) row.getVersion(),
                    null,
                    Map.of("changedFields", input.keySet().stream().sorted().toList()),
                    auditDays());
            return calendarView(row);
        });
    }

    public Map<String, Object> previewDates(long id, List<String> values, String action) {
        JobCalendar row = requireCalendar(id);
        List<LocalDate> parsed = parseDates(values, action);
        var duplicates = new TreeSet<String>();
        var distinct = new TreeSet<LocalDate>();
        for (LocalDate date : parsed) if (!distinct.add(date)) duplicates.add(date.toString());
        Map<LocalDate, CalendarDateState> existing = existingDates(id, List.copyOf(distinct));
        List<Map<String, Object>> changes = new ArrayList<>();
        for (LocalDate date : distinct)
            changes.add(Map.of(
                    "date",
                    date.toString(),
                    "action",
                    action,
                    "previousAction",
                    existing.containsKey(date) ? existing.get(date).action() : ""));
        String hash = calendarContentHash(id, row.getVersion(), parsed, action);
        return Map.of(
                "version",
                row.getVersion(),
                "contentHash",
                hash,
                "duplicates",
                List.copyOf(duplicates),
                "changes",
                changes);
    }

    public Map<String, Object> importDates(
            long id, int expectedVersion, List<String> values, String action, String contentHash, long actorId) {
        List<LocalDate> parsed = parseDates(values, action);
        if (new java.util.HashSet<>(parsed).size() != parsed.size())
            throw new IllegalArgumentException("Duplicate calendar dates");
        return transactions.execute(tx -> {
            calendarLock(id, true);
            List<JobTrigger> references = lockCalendarReferences(id);
            JobCalendar calendar = lockedCalendar(id);
            if (calendar.getVersion() != expectedVersion) throw new BusinessException("JOB_VERSION_CONFLICT");
            String expected = calendarContentHash(id, expectedVersion, parsed, action);
            if (!Objects.equals(contentHash, expected))
                throw new IllegalArgumentException("Calendar import requires the matching preview contentHash");
            Map<LocalDate, CalendarDateState> existing = existingDates(id, parsed);
            for (LocalDate date : parsed) {
                if (!existing.containsKey(date)) {
                    JobCalendarDate row = new JobCalendarDate();
                    row.setCalendarId(id);
                    row.setLocalDate(date);
                    row.setAction(action);
                    row.setCreateBy(actorId);
                    row.setUpdateBy(actorId);
                    dates.insert(row);
                } else jdbc.update("""
                            UPDATE job_calendar_date
                            SET action=?,version=version+1,update_by=?,
                                update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            WHERE id=?
                            """, action, actorId, existing.get(date).id());
            }
            jdbc.update("""
                    UPDATE job_calendar
                    SET version=version+1,update_by=?,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE id=?
                    """, actorId, id);
            calendar.setVersion(expectedVersion + 1);
            replanCalendar(references, calendar, actorId);
            audit.append(
                    actorId,
                    "system",
                    "CALENDAR",
                    Long.toString(id),
                    "CALENDAR_DATES_IMPORTED",
                    (long) expectedVersion,
                    (long) expectedVersion + 1,
                    null,
                    Map.of("changedFields", List.of("dateExceptions")),
                    auditDays());
            return calendarView(calendar);
        });
    }

    private List<JobTrigger> lockCalendarReferences(long calendarId) {
        List<JobTrigger> refs = jdbc.query(
                "SELECT * FROM job_trigger WHERE calendar_id=? AND status<>'ARCHIVED' ORDER BY definition_id,id LIMIT 1001",
                BeanPropertyRowMapper.newInstance(JobTrigger.class),
                calendarId);
        if (refs.size() > 1000) throw new IllegalArgumentException("CALENDAR_CHANGE_TOO_LARGE");
        for (long id : refs.stream()
                .map(JobTrigger::getDefinitionId)
                .distinct()
                .sorted()
                .toList()) definitions.lockOwned(id, "EDIT");
        for (long id : refs.stream().map(JobTrigger::getId).sorted().toList()) lockedTrigger(id);
        return refs;
    }

    private JobCalendar lockedCalendar(long id) {
        List<JobCalendar> rows = jdbc.query(
                "SELECT * FROM job_calendar WHERE id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobCalendar.class),
                id);
        if (rows.isEmpty()) throw new IllegalArgumentException("Calendar not found");
        return rows.getFirst();
    }

    private void replanCalendar(List<JobTrigger> refs, JobCalendar calendar, long actorId) {
        LocalDateTime now = now();
        for (JobTrigger trigger : refs) {
            trigger.setCalendarVersion(calendar.getVersion());
            trigger.setScheduleVersion(trigger.getScheduleVersion() + 1);
            trigger.setVersion(trigger.getVersion() + 1);
            if (!Boolean.TRUE.equals(trigger.getDelayPending())
                    && Boolean.TRUE.equals(calendar.getEnabled())
                    && !"COMPLETED".equals(trigger.getStatus())) {
                LocalDateTime candidate = trigger.getNextFireAt() != null
                                && !trigger.getNextFireAt().isAfter(now)
                        ? trigger.getNextFireAt()
                        : first(trigger, now);
                trigger.setNextFireAt(candidate == null ? null : legalNext(trigger, candidate));
            }
            updateTrigger(trigger, actorId);
        }
    }

    private static List<LocalDate> parseDates(List<String> values, String action) {
        if (values == null
                || values.isEmpty()
                || values.size() > 3660
                || !Set.of("ALLOW", "DENY").contains(action))
            throw new IllegalArgumentException("Invalid calendar import");
        return values.stream().map(LocalDate::parse).toList();
    }

    private record CalendarDateState(long id, LocalDate date, String action) {}

    private Map<LocalDate, CalendarDateState> existingDates(long calendarId, List<LocalDate> values) {
        if (values.isEmpty()) return Map.of();
        List<CalendarDateState> states = jdbc.query(
                "SELECT id,local_date,action FROM job_calendar_date WHERE calendar_id=? AND local_date=ANY(?)",
                statement -> {
                    statement.setLong(1, calendarId);
                    statement.setArray(2, statement.getConnection().createArrayOf("date", values.toArray()));
                },
                (row, index) -> new CalendarDateState(
                        row.getLong("id"), row.getObject("local_date", LocalDate.class), row.getString("action")));
        Map<LocalDate, CalendarDateState> result = new LinkedHashMap<>();
        for (CalendarDateState state : states) result.put(state.date(), state);
        return result;
    }

    private String calendarContentHash(long id, int version, List<LocalDate> values, String action) {
        Map<String, Object> canonical = new java.util.TreeMap<>();
        canonical.put("calendarId", Long.toString(id));
        canonical.put("version", version);
        canonical.put("action", action);
        canonical.put("dates", values.stream().map(LocalDate::toString).sorted().toList());
        return contentHash(json.writeValueAsString(canonical));
    }

    private static String contentHash(String value) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public Map<String, Object> calendarView(JobCalendar row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", row.getId().toString());
        result.put("name", row.getName());
        result.put("timezone", row.getTimezone());
        result.put("enabled", row.getEnabled());
        result.put("description", row.getDescription());
        result.put("version", row.getVersion());
        result.put("weekdayRule", weekdays(row.getExcludedWeekdays()));
        result.put(
                "dateExceptions",
                jdbc
                        .queryForList(
                                "SELECT local_date,action,remark FROM job_calendar_date WHERE calendar_id=? ORDER BY local_date LIMIT 3660",
                                row.getId())
                        .stream()
                        .map(value -> Map.of(
                                "date",
                                value.get("local_date").toString(),
                                "action",
                                value.get("action"),
                                "reason",
                                value.get("remark") == null ? "" : value.get("remark")))
                        .toList());
        return result;
    }

    /** Manual dispatch may replace executions from any trigger, so lock all lifecycle parents first. */
    public JobDefinition lockManualDispatchParents(long definitionId) {
        return definitions.lockOwnedLifecycle(definitionId, "EXECUTE");
    }

    /** Acquire only earlier coordination locks; the kernel then locks Definition before Trigger. */
    public void lockExecutionCoordination(JobExecution execution) {
        requireTransaction();
        JobDefinition definition = definition(execution.getDefinitionId());
        graphLock(definition.getOwnerNamespace(), false);
        if (execution.getTriggerId() != null) {
            JobTrigger trigger = requireTrigger(execution.getTriggerId());
            if (trigger.getCalendarId() != null) calendarLock(trigger.getCalendarId(), false);
        }
    }

    public void lockExecutionTrigger(JobExecution execution) {
        if (execution.getTriggerId() != null) lockedTrigger(execution.getTriggerId());
    }

    /** Caller holds graph/calendar/Definition/Trigger parents before the execution tail. */
    public void executionTerminal(JobExecution execution) {
        requireTransaction();
        if (execution.getTriggerId() == null) return;
        JobTrigger trigger = requireTrigger(execution.getTriggerId());
        if (!"FIXED_DELAY".equals(trigger.getType())
                || !Boolean.TRUE.equals(trigger.getDelayPending())
                || !execution.getId().toString().equals(trigger.getLastExecutionRef())) return;
        if ("ARCHIVED".equals(trigger.getStatus())) {
            jdbc.update("""
                    UPDATE job_trigger
                    SET delay_pending=FALSE,next_fire_at=NULL,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE id=?
                    """, trigger.getId());
            return;
        }
        if (trigger.getCalendarId() != null
                && !Boolean.TRUE.equals(requireCalendar(trigger.getCalendarId()).getEnabled())) return;
        List<LocalDateTime> finished = jdbc.queryForList(
                "SELECT finished_at FROM job_execution WHERE id=? AND state IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED')",
                LocalDateTime.class,
                execution.getId());
        if (finished.isEmpty() || finished.getFirst() == null) return;
        LocalDateTime candidate = finished.getFirst().plusSeconds(trigger.getIntervalSeconds());
        candidate = legalNext(trigger, candidate);
        jdbc.update(
                """
                UPDATE job_trigger
                SET next_fire_at=?,delay_pending=FALSE,
                    status=CASE WHEN ?::timestamp IS NULL THEN 'COMPLETED' ELSE status END,
                    version=version+1,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                WHERE id=? AND delay_pending=TRUE AND last_execution_ref=?
                """, candidate, candidate, trigger.getId(), execution.getId().toString());
    }

    private void checkCycle(long definitionId, long upstream, Long excluding) {
        if (definitionId == upstream) throw new IllegalArgumentException("Dependency cycle");
        Integer found = jdbc.queryForObject("""
                WITH RECURSIVE reachable(id) AS (SELECT ?::bigint UNION
                 SELECT t.definition_id FROM job_trigger t JOIN reachable r ON t.upstream_definition_id=r.id
                 WHERE t.type='DEPENDENCY' AND t.status<>'ARCHIVED' AND (?::bigint IS NULL OR t.id<>?))
                SELECT COUNT(*) FROM reachable WHERE id=?
                """, Integer.class, definitionId, excluding, excluding, upstream);
        if (found != null && found > 0) throw new IllegalArgumentException("Dependency cycle");
    }

    private void closeSubscription(long triggerId, LocalDateTime now, String reason) {
        jdbc.update(
                "UPDATE job_dependency_subscription SET effective_to=?,closed_reason=?,version=version+1,update_time=? WHERE trigger_id=? AND effective_to IS NULL",
                now,
                reason,
                now,
                triggerId);
    }

    private void openSubscription(JobTrigger row, LocalDateTime now) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(subscription_version),0) FROM job_dependency_subscription WHERE trigger_id=?",
                Integer.class,
                row.getId());
        row.setSubscriptionVersion(max + 1);
        JobDependencySubscription subscription = new JobDependencySubscription();
        subscription.setTriggerId(row.getId());
        subscription.setUpstreamDefinitionId(row.getUpstreamDefinitionId());
        subscription.setSubscriptionVersion(row.getSubscriptionVersion());
        subscription.setEffectiveFrom(now);
        subscription.setConfigSnapshotJson(json.writeValueAsString(view(row)));
        subscriptions.insert(subscription);
        jdbc.update(
                "UPDATE job_trigger SET subscription_version=? WHERE id=?", row.getSubscriptionVersion(), row.getId());
    }

    private void updateTrigger(JobTrigger row, long actorId) {
        jdbc.update(
                """
                UPDATE job_trigger SET name=?,type=?,status=?,expression=?,timezone=?,interval_seconds=?,anchor_at=?,window_start=?,window_end=?,once_at=?,
                upstream_definition_id=?,subscription_version=?,calendar_id=?,calendar_version=?,start_at=?,end_at=?,next_fire_at=?,schedule_version=?,
                misfire_policy=?,misfire_grace_seconds=?,catch_up_limit=?,catch_up_age_seconds=?,jitter_seconds=?,last_execution_ref=?,delay_pending=?,
                archived_at=?,archived_by=?,version=?,update_by=?,update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' WHERE id=?
                """,
                row.getName(),
                row.getType(),
                row.getStatus(),
                row.getExpression(),
                row.getTimezone(),
                row.getIntervalSeconds(),
                row.getAnchorAt(),
                row.getWindowStart(),
                row.getWindowEnd(),
                row.getOnceAt(),
                row.getUpstreamDefinitionId(),
                row.getSubscriptionVersion(),
                row.getCalendarId(),
                row.getCalendarVersion(),
                row.getStartAt(),
                row.getEndAt(),
                row.getNextFireAt(),
                row.getScheduleVersion(),
                row.getMisfirePolicy(),
                row.getMisfireGraceSeconds(),
                row.getCatchUpLimit(),
                row.getCatchUpAgeSeconds(),
                row.getJitterSeconds(),
                row.getLastExecutionRef(),
                row.getDelayPending(),
                row.getArchivedAt(),
                row.getArchivedBy(),
                row.getVersion(),
                actorId,
                row.getId());
    }

    public JobTrigger requireTrigger(long id) {
        List<JobTrigger> rows = jdbc.query(
                "SELECT * FROM job_trigger WHERE id=?", BeanPropertyRowMapper.newInstance(JobTrigger.class), id);
        if (rows.isEmpty()) throw new IllegalArgumentException("Trigger not found");
        return rows.getFirst();
    }

    public JobTrigger lockedTrigger(long id) {
        List<JobTrigger> rows = jdbc.query(
                "SELECT * FROM job_trigger WHERE id=? FOR UPDATE",
                BeanPropertyRowMapper.newInstance(JobTrigger.class),
                id);
        if (rows.isEmpty()) throw new IllegalArgumentException("Trigger not found");
        return rows.getFirst();
    }

    public JobCalendar requireCalendar(long id) {
        List<JobCalendar> rows = jdbc.query(
                "SELECT * FROM job_calendar WHERE id=?", BeanPropertyRowMapper.newInstance(JobCalendar.class), id);
        if (rows.isEmpty()) throw new IllegalArgumentException("Calendar not found");
        return rows.getFirst();
    }

    private JobDefinition definition(long id) {
        List<JobDefinition> rows = jdbc.query(
                "SELECT * FROM job_definition WHERE id=?", BeanPropertyRowMapper.newInstance(JobDefinition.class), id);
        if (rows.isEmpty()) throw new BusinessException("JOB_DEFINITION_NOT_FOUND");
        return rows.getFirst();
    }

    private int auditDays() {
        return JobPolicyRules.integer(settings.current().group("retention"), "auditDays", 0, 3650);
    }

    public LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    public static Instant instant(LocalDateTime value) {
        return value.toInstant(ZoneOffset.UTC);
    }

    public static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static LocalDateTime later(LocalDateTime a, LocalDateTime b) {
        return b != null && b.isAfter(a) ? b : a;
    }

    public static String normalizeCron(String expression) {
        return JobTriggerPlanner.normalizeCron(expression);
    }

    private static String text(Object value, String name) {
        if (!(value instanceof String text) || text.isBlank())
            throw new IllegalArgumentException(name + " is required");
        return text;
    }

    public static Long id(Object value) {
        if (value == null) return null;
        try {
            long result = Long.parseLong(value.toString());
            if (result <= 0) throw new NumberFormatException();
            return result;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid ID");
        }
    }

    private static LocalDateTime time(Object value) {
        return value == null ? null : utc(Instant.parse(value.toString()));
    }

    private static int integer(Map<String, Object> input, String field, int min, int max) {
        return JobPolicyRules.integer(input, field, min, max);
    }

    private static int optionalInt(Map<String, Object> input, String field, int fallback, int min, int max) {
        return input.get(field) == null ? fallback : integer(input, field, min, max);
    }

    private static void fields(Map<String, Object> input, Set<String> fields) {
        if (!fields.containsAll(input.keySet())) throw new IllegalArgumentException("Unsupported schedule field");
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Scheduling requires transaction");
    }

    private List<Integer> weekdays(String encoded) {
        if (encoded == null || encoded.equals("{}")) return List.of();
        return json.readValue(encoded, DAYS);
    }

    public Map<String, Object> view(JobTrigger row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", row.getId() == null ? null : row.getId().toString());
        result.put(
                "definitionId",
                row.getDefinitionId() == null ? null : row.getDefinitionId().toString());
        result.put("name", row.getName());
        result.put("type", row.getType());
        result.put("status", row.getStatus());
        result.put("timezone", row.getTimezone());
        result.put("expression", row.getExpression());
        result.put("intervalSeconds", row.getIntervalSeconds());
        result.put(
                "anchorAt",
                row.getAnchorAt() == null ? null : instant(row.getAnchorAt()).toString());
        result.put("windowStart", row.getWindowStart());
        result.put("windowEnd", row.getWindowEnd());
        result.put(
                "fireAt",
                row.getOnceAt() == null ? null : instant(row.getOnceAt()).toString());
        result.put(
                "startAt",
                row.getStartAt() == null ? null : instant(row.getStartAt()).toString());
        result.put(
                "endAt", row.getEndAt() == null ? null : instant(row.getEndAt()).toString());
        result.put(
                "upstreamDefinitionId",
                row.getUpstreamDefinitionId() == null
                        ? null
                        : row.getUpstreamDefinitionId().toString());
        result.put(
                "calendarId",
                row.getCalendarId() == null ? null : row.getCalendarId().toString());
        result.put("calendarVersion", row.getCalendarVersion());
        result.put("scheduleVersion", row.getScheduleVersion());
        result.put("subscriptionVersion", row.getSubscriptionVersion());
        result.put("version", row.getVersion());
        result.put(
                "nextFireAt",
                row.getNextFireAt() == null
                        ? null
                        : instant(row.getNextFireAt()).toString());
        result.put("jitterSeconds", row.getJitterSeconds());
        result.put("misfirePolicy", row.getMisfirePolicy());
        result.put("misfireGraceSeconds", row.getMisfireGraceSeconds());
        result.put("catchUpLimit", row.getCatchUpLimit());
        result.put("catchUpAgeSeconds", row.getCatchUpAgeSeconds());
        return result;
    }
}
