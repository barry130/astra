package com.astral.checkin;

import com.astral.job.schedule.JobTriggerPlanner;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Pure event replay. Database provenance, committed-through fences and chain hashes belong to the caller. */
public final class CheckinCoverageReplay {
    public static final Set<String> TABLES = Set.of(
            "checkin_site", "checkin_account", "job_definition", "job_trigger", "job_calendar", "job_calendar_date");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JobTriggerPlanner PLANNER = new JobTriggerPlanner();
    private static final int MAX_EVENTS = 100_000;
    private static final int MAX_CANDIDATES = 10_000;

    private CheckinCoverageReplay() {}

    public record ReplayEvent(
            long id,
            String table,
            String op,
            long rowId,
            String beforeJson,
            String afterJson,
            String occurredAt,
            long txId) {
        public ReplayEvent(
                long id, String table, String op, long rowId, String beforeJson, String afterJson, String occurredAt) {
            this(id, table, op, rowId, beforeJson, afterJson, occurredAt, id);
        }
    }

    public record ReplayInput(
            long siteId, LocalDate businessDate, Map<String, Map<Long, JsonNode>> baseline, List<ReplayEvent> events) {
        public ReplayInput {
            Objects.requireNonNull(businessDate);
            Objects.requireNonNull(baseline);
            Objects.requireNonNull(events);
        }
    }

    public record PlannedAccount(
            long accountId,
            Long jobDefinitionId,
            boolean planned,
            Long scheduleVersion,
            String calendarState,
            String notPlannedReason) {}

    public record ReplayResult(
            boolean provable,
            String reason,
            LocalDateTime dayStartUtc,
            LocalDateTime dayEndUtc,
            Map<Long, PlannedAccount> accounts,
            String canonicalPlanHash) {
        public ReplayResult {
            accounts = Map.copyOf(accounts);
        }
    }

    public record TableBaseline(long eventId, Instant capturedAt, List<JsonNode> rows) {
        public TableBaseline {
            rows = List.copyOf(rows);
        }
    }

    public record Baseline(Map<String, TableBaseline> tables) {
        public Baseline {
            tables = Map.copyOf(tables);
        }
    }

    public record Change(
            long eventId,
            long predecessorEventId,
            Instant effectiveAt,
            long txId,
            String table,
            String operation,
            long rowId,
            JsonNode before,
            JsonNode after) {}

    public record AccountPlan(
            long accountId, Long definitionId, boolean planned, Long scheduleVersion, String calendarState) {}

    public record Result(
            boolean reconstructable,
            String reason,
            Instant start,
            Instant end,
            List<AccountPlan> cohort,
            String planHash) {
        public Result {
            cohort = List.copyOf(cohort);
        }
    }

    /** This facade additionally enforces complete six-table anchors, exact predecessors and observed-through coverage. */
    public static Result replay(
            long siteId, LocalDate date, Baseline baseline, List<Change> changes, Instant observedThrough) {
        Map<String, Map<Long, JsonNode>> rows = new HashMap<>();
        List<ReplayEvent> events = new ArrayList<>();
        long previous = 0;
        Instant newestBaseline = Instant.MIN;
        try {
            if (baseline == null || observedThrough == null || changes == null) throw invalid("FULL_BASELINE_REQUIRED");
            for (String table : TABLES) {
                TableBaseline entry = baseline.tables().get(table);
                if (entry == null || entry.eventId() < 1 || entry.capturedAt() == null)
                    throw invalid("FULL_BASELINE_REQUIRED");
                previous = Math.max(previous, entry.eventId());
                if (entry.capturedAt().isAfter(newestBaseline)) newestBaseline = entry.capturedAt();
                Map<Long, JsonNode> values = new TreeMap<>();
                for (JsonNode row : entry.rows())
                    if (values.put(positive(row, "id"), row) != null) throw invalid("BASELINE_DUPLICATE_ROW");
                rows.put(table, values);
            }
            for (Change change : changes) {
                if (change.predecessorEventId() != previous || change.eventId() <= previous)
                    throw invalid("EVENT_PREDECESSOR_MISMATCH");
                previous = change.eventId();
                if (change.effectiveAt() == null
                        || change.effectiveAt().isBefore(newestBaseline)
                        || change.effectiveAt().isAfter(observedThrough)) throw invalid("EVENT_TIME_OUTSIDE_FENCE");
                events.add(new ReplayEvent(
                        change.eventId(),
                        change.table(),
                        change.operation(),
                        change.rowId(),
                        change.before() == null || change.before().isNull()
                                ? null
                                : change.before().toString(),
                        change.after() == null || change.after().isNull()
                                ? null
                                : change.after().toString(),
                        change.effectiveAt().toString(),
                        change.txId()));
            }
            ReplayResult result = replay(new ReplayInput(siteId, date, rows, events));
            Instant
                    start =
                            result.dayStartUtc() == null
                                    ? null
                                    : result.dayStartUtc().toInstant(ZoneOffset.UTC),
                    end = result.dayEndUtc() == null ? null : result.dayEndUtc().toInstant(ZoneOffset.UTC);
            boolean baselineOk = start != null && newestBaseline.isBefore(start),
                    throughOk = end != null && !observedThrough.isBefore(end);
            String reason = !baselineOk
                    ? "BASELINE_NOT_BEFORE_BUSINESS_DAY"
                    : !throughOk ? "BUSINESS_DAY_NOT_FULLY_OBSERVED" : result.reason();
            List<AccountPlan> cohort = result.accounts().values().stream()
                    .sorted(Comparator.comparingLong(PlannedAccount::accountId))
                    .map(row -> new AccountPlan(
                            row.accountId(),
                            row.jobDefinitionId(),
                            row.planned(),
                            row.scheduleVersion(),
                            row.calendarState()))
                    .toList();
            return new Result(
                    result.provable() && baselineOk && throughOk,
                    reason,
                    start,
                    end,
                    cohort,
                    result.canonicalPlanHash());
        } catch (RuntimeException failure) {
            return new Result(
                    false,
                    failure instanceof Unprovable known ? known.code : "HISTORICAL_CONFIGURATION_INVALID",
                    null,
                    null,
                    List.of(),
                    canonicalPlanHash(Map.of()));
        }
    }
    /** Positive production gate for observed commit bounds; changed/ambiguous days stay false until exact fire ordering is proved. */
    public static Result replayObserved(
            long siteId,
            LocalDate date,
            Baseline baseline,
            List<Change> changes,
            Instant observedThrough,
            Map<Long, Instant> firstObservedAt) {
        Result computed = replay(siteId, date, baseline, changes, observedThrough);
        if (!computed.reconstructable()) return computed;
        if (firstObservedAt == null)
            return new Result(
                    false,
                    "COMMIT_OBSERVATION_MISSING",
                    computed.start(),
                    computed.end(),
                    computed.cohort(),
                    computed.planHash());
        for (Change change : changes) {
            if (!change.effectiveAt().isBefore(computed.end())) continue;
            Instant upper = firstObservedAt.get(change.eventId());
            if (upper == null || upper.isBefore(change.effectiveAt()) || upper.isAfter(observedThrough))
                return new Result(
                        false,
                        "COMMIT_OBSERVATION_MISSING",
                        computed.start(),
                        computed.end(),
                        computed.cohort(),
                        computed.planHash());
            // A day-wide denominator can change at any scheduled fire, not just at the day boundaries.
            // The conservative production mode proves only days whose prior changes were all observed before start.
            if (upper.isAfter(computed.start()))
                return new Result(
                        false,
                        "CONFIGURATION_CHANGE_COMMIT_UNCERTAIN",
                        computed.start(),
                        computed.end(),
                        computed.cohort(),
                        computed.planHash());
        }
        return computed;
    }

    private record Group(long txId, Instant at, List<ReplayEvent> events) {}

    private record Window(Instant start, Instant end) {}

    private record Opportunity(boolean planned, boolean unknown, Long version, String calendarState, String reason) {}

    private static final class Aggregate {
        final long id;
        Long definition, version;
        boolean planned, unknown;
        String state = "OPEN", reason = "NO_FIRE_ON_DATE";

        Aggregate(long id) {
            this.id = id;
        }

        void observe(Long definition, Opportunity opportunity) {
            if (opportunity.planned()) {
                if (!planned) {
                    this.definition = definition;
                    this.version = opportunity.version();
                } else {
                    if (!Objects.equals(this.definition, definition)) this.definition = null;
                    if (!Objects.equals(this.version, opportunity.version())) this.version = null;
                }
                planned = true;
                state = "OPEN";
                reason = null;
            } else if (!planned) {
                this.definition = definition;
                state = opportunity.calendarState();
                reason = opportunity.reason();
            }
            unknown |= opportunity.unknown();
        }

        PlannedAccount result() {
            return new PlannedAccount(
                    id, definition, planned, version, planned ? "OPEN" : state, planned ? null : reason);
        }
    }

    public static ReplayResult replay(ReplayInput input) {
        Window window = null;
        Map<Long, Aggregate> cohort = new TreeMap<>();
        try {
            if (input.siteId() < 1 || input.events().size() > MAX_EVENTS) throw invalid("REPLAY_INPUT_LIMIT");
            Map<String, Map<Long, JsonNode>> initial = copy(input.baseline());
            List<Group> groups = groups(input.events());
            JsonNode hint = initial.get("checkin_site").get(input.siteId());
            if (hint == null) {
                for (Group group : groups)
                    for (ReplayEvent event : group.events())
                        if (event.table().equals("checkin_site")
                                && event.rowId() == input.siteId()
                                && event.afterJson() != null) {
                            hint = parseRow(event.afterJson());
                            break;
                        }
            }
            if (hint == null) throw invalid("HISTORICAL_SITE_MISSING");
            window = window(hint, input.businessDate());
            boolean stable = false;
            for (int iteration = 0; iteration < 3; iteration++) {
                var endState = copy(initial);
                for (Group group : groups) {
                    if (!group.at().isBefore(window.end())) break;
                    apply(endState, group);
                }
                JsonNode site = endState.get("checkin_site").get(input.siteId());
                if (site == null) throw invalid("HISTORICAL_SITE_REMOVED");
                Window corrected = window(site, input.businessDate());
                if (corrected.equals(window)) {
                    stable = true;
                    break;
                }
                window = corrected;
            }
            if (!stable) throw invalid("BUSINESS_WINDOW_NOT_STABLE");
            Map<String, Map<Long, JsonNode>> state = copy(initial);
            int index = 0;
            while (index < groups.size() && !groups.get(index).at().isAfter(window.start()))
                apply(state, groups.get(index++));
            Instant cursor = window.start();
            int[] budget = {MAX_CANDIDATES};
            while (index < groups.size() && groups.get(index).at().isBefore(window.end())) {
                Group group = groups.get(index++);
                if (group.at().isAfter(cursor)) observe(input.siteId(), state, cursor, group.at(), cohort, budget);
                JsonNode oldSite = state.get("checkin_site").get(input.siteId());
                apply(state, group);
                JsonNode newSite = state.get("checkin_site").get(input.siteId());
                if (oldSite != null
                        && newSite != null
                        && (!Objects.equals(oldSite.path("business_timezone"), newSite.path("business_timezone"))
                                || !Objects.equals(oldSite.path("day_reset_at"), newSite.path("day_reset_at"))))
                    throw invalid("BUSINESS_WINDOW_CHANGED_WITHIN_DAY");
                cursor = group.at();
            }
            if (cursor.isBefore(window.end())) observe(input.siteId(), state, cursor, window.end(), cohort, budget);
            Map<Long, PlannedAccount> result = new LinkedHashMap<>();
            boolean complete = true;
            for (Aggregate account : cohort.values()) {
                result.put(account.id, account.result());
                if (account.unknown && !account.planned) complete = false;
            }
            return output(complete, complete ? "VERIFIED_REPLAY" : "HISTORICAL_SCHEDULE_UNCERTAIN", window, result);
        } catch (RuntimeException uncertain) {
            // Never return exception content: it can contain malformed JSON or historical user values.
            String reason = uncertain instanceof Unprovable known ? known.code : "HISTORICAL_CONFIGURATION_INVALID";
            Map<Long, PlannedAccount> partial = new LinkedHashMap<>();
            for (Aggregate account : cohort.values()) partial.put(account.id, account.result());
            return output(false, reason, window, partial);
        }
    }

    private static ReplayResult output(
            boolean provable, String reason, Window window, Map<Long, PlannedAccount> accounts) {
        return new ReplayResult(
                provable,
                reason,
                window == null ? null : LocalDateTime.ofInstant(window.start(), ZoneOffset.UTC),
                window == null ? null : LocalDateTime.ofInstant(window.end(), ZoneOffset.UTC),
                accounts,
                canonicalPlanHash(accounts));
    }

    public static String canonicalPlanHash(Map<Long, PlannedAccount> accounts) {
        StringBuilder text = new StringBuilder();
        accounts.values().stream()
                .sorted(Comparator.comparingLong(PlannedAccount::accountId))
                .forEach(row -> text.append("a=")
                        .append(row.accountId())
                        .append("|d=")
                        .append(row.jobDefinitionId())
                        .append("|p=")
                        .append(row.planned() ? 1 : 0)
                        .append("|v=")
                        .append(row.scheduleVersion())
                        .append("|c=")
                        .append(row.calendarState())
                        .append('\n'));
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA256_UNAVAILABLE", impossible);
        }
    }

    private static Map<String, Map<Long, JsonNode>> copy(Map<String, Map<Long, JsonNode>> input) {
        Map<String, Map<Long, JsonNode>> result = new HashMap<>();
        for (String table : TABLES) {
            if (!input.containsKey(table)) throw invalid("FULL_BASELINE_REQUIRED");
            Map<Long, JsonNode> rows = new TreeMap<>();
            for (var entry : input.get(table).entrySet()) {
                JsonNode row = entry.getValue();
                if (row == null || !row.isObject() || positive(row, "id") != entry.getKey())
                    throw invalid("BASELINE_ROW_ID_MISMATCH");
                rows.put(entry.getKey(), row.deepCopy());
            }
            result.put(table, rows);
        }
        return result;
    }

    private static List<Group> groups(List<ReplayEvent> events) {
        List<Group> groups = new ArrayList<>();
        long previous = 0;
        Set<Long> transactions = new HashSet<>();
        List<ReplayEvent> pending = new ArrayList<>();
        long tx = Long.MIN_VALUE;
        Instant effective = null, previousTime = null;
        for (ReplayEvent event : events) {
            if (event.id() <= previous
                    || !TABLES.contains(event.table())
                    || !Set.of("I", "U", "D").contains(event.op())
                    || event.rowId() < 1) throw invalid("EVENT_CHAIN_ORDER_INVALID");
            previous = event.id();
            Instant at = time(event.occurredAt());
            if (event.txId() != tx && !pending.isEmpty()) {
                if (previousTime != null && effective.isBefore(previousTime)) throw invalid("EVENT_TIME_NOT_MONOTONIC");
                groups.add(new Group(tx, effective, List.copyOf(pending)));
                previousTime = effective;
                pending.clear();
            }
            if (event.txId() != tx) {
                if (!transactions.add(event.txId())) throw invalid("TRANSACTION_CHAIN_SPLIT");
                tx = event.txId();
                effective = at;
            } else if (at.isAfter(effective)) effective = at;
            pending.add(event);
        }
        if (!pending.isEmpty()) {
            if (previousTime != null && effective.isBefore(previousTime)) throw invalid("EVENT_TIME_NOT_MONOTONIC");
            groups.add(new Group(tx, effective, List.copyOf(pending)));
        }
        return groups;
    }

    private static void apply(Map<String, Map<Long, JsonNode>> state, Group group) {
        for (ReplayEvent event : group.events()) {
            Map<Long, JsonNode> rows = state.get(event.table());
            JsonNode current = rows.get(event.rowId());
            JsonNode before = event.beforeJson() == null ? null : parseRow(event.beforeJson());
            JsonNode after = event.afterJson() == null ? null : parseRow(event.afterJson());
            if (!Objects.equals(before, current)) throw invalid("EVENT_BEFORE_IMAGE_MISMATCH");
            if (event.op().equals("I") && (before != null || after == null)
                    || event.op().equals("U") && (before == null || after == null)
                    || event.op().equals("D") && (before == null || after != null))
                throw invalid("EVENT_OPERATION_INVALID");
            if (after != null) {
                if (positive(after, "id") != event.rowId()) throw invalid("EVENT_ROW_ID_MISMATCH");
                rows.put(event.rowId(), after);
            } else rows.remove(event.rowId());
        }
    }

    private static JsonNode parseRow(String value) {
        JsonNode row = JSON.readTree(value);
        if (row == null || !row.isObject()) throw invalid("EVENT_ROW_INVALID");
        return row;
    }

    private static Window window(JsonNode site, LocalDate date) {
        ZoneId zone = ZoneId.of(required(site, "business_timezone"));
        LocalTime reset = LocalTime.parse(required(site, "day_reset_at"));
        Instant start = date.atTime(reset).atZone(zone).toInstant(),
                end = date.plusDays(1).atTime(reset).atZone(zone).toInstant();
        if (!end.isAfter(start)) throw invalid("BUSINESS_WINDOW_INVALID");
        return new Window(start, end);
    }

    private static void observe(
            long siteId,
            Map<String, Map<Long, JsonNode>> state,
            Instant start,
            Instant end,
            Map<Long, Aggregate> cohort,
            int[] budget) {
        JsonNode site = state.get("checkin_site").get(siteId);
        for (JsonNode account : state.get("checkin_account").values()) {
            if (optionalLong(account, "site_id") == null || positive(account, "site_id") != siteId) continue;
            long id = positive(account, "id");
            Aggregate aggregate = cohort.computeIfAbsent(id, Aggregate::new);
            Long definitionId = optionalLong(account, "job_definition_id");
            if (site == null || archived(site) || !enabled(site)) {
                aggregate.observe(definitionId, no("SITE_DISABLED"));
                continue;
            }
            if (archived(account)) {
                aggregate.observe(definitionId, no("ARCHIVED"));
                continue;
            }
            if (!enabled(account)) {
                aggregate.observe(definitionId, no("DISABLED"));
                continue;
            }
            if (definitionId == null) {
                aggregate.observe(null, no("UNBOUND"));
                continue;
            }
            JsonNode definition = state.get("job_definition").get(definitionId);
            if (definition == null) {
                aggregate.observe(definitionId, unknown("DEFINITION_MISSING"));
                continue;
            }
            if (!"checkin".equals(required(definition, "owner_namespace"))) {
                aggregate.observe(definitionId, unknown("DEFINITION_OWNER_MISMATCH"));
                continue;
            }
            if (archived(definition) || !"ACTIVE".equals(required(definition, "status"))) {
                aggregate.observe(definitionId, no("DEFINITION_INACTIVE"));
                continue;
            }
            Opportunity best = no("NO_PRECISE_TRIGGER");
            for (JsonNode trigger : state.get("job_trigger").values()) {
                if (!Objects.equals(optionalLong(trigger, "definition_id"), definitionId)
                        || archived(trigger)
                        || !"ACTIVE".equals(required(trigger, "status"))) continue;
                Opportunity candidate = trigger(state, trigger, start, end, budget);
                if (candidate.planned()) {
                    best = candidate;
                    break;
                }
                if (candidate.unknown()
                        || !best.unknown() && !candidate.reason().equals("NO_FIRE_ON_DATE")) best = candidate;
                else if (best.reason().equals("NO_PRECISE_TRIGGER")) best = candidate;
            }
            aggregate.observe(definitionId, best);
        }
    }

    private static Opportunity trigger(
            Map<String, Map<Long, JsonNode>> state, JsonNode trigger, Instant from, Instant end, int[] budget) {
        String type = required(trigger, "type");
        if (Set.of("FIXED_DELAY", "DEPENDENCY").contains(type)) return unknown("EVENT_DRIVEN_SCHEDULE_REQUIRES_FACTS");
        Instant lower = from;
        if (optionalTime(trigger, "create_time") != null
                && optionalTime(trigger, "create_time").isAfter(lower)) lower = optionalTime(trigger, "create_time");
        if (optionalTime(trigger, "start_at") != null
                && optionalTime(trigger, "start_at").isAfter(lower)) lower = optionalTime(trigger, "start_at");
        Instant limit = optionalTime(trigger, "end_at");
        if (!lower.isBefore(end) || limit != null && limit.isBefore(lower)) return no("NO_FIRE_ON_DATE");
        if (type.equals("DAILY_WINDOW")) return dailyWindow(state, trigger, lower, end, limit, budget);
        if (!Set.of("CRON", "FIXED_RATE", "ONCE").contains(type)) return unknown("UNSUPPORTED_SCHEDULE");
        Instant cursor = lower.minusNanos(1);
        boolean excluded = false;
        while (true) {
            if (--budget[0] < 0) return unknown("REPLAY_FIRE_LIMIT");
            Instant fire;
            switch (type) {
                case "CRON" -> {
                    var next = PLANNER.searchCron(
                            required(trigger, "expression"),
                            ZoneId.of(required(trigger, "timezone")),
                            cursor,
                            4000,
                            Instant.MAX);
                    if (next.status() == JobTriggerPlanner.CronSearchStatus.PREVIEW_LIMIT_REACHED)
                        return unknown("REPLAY_CRON_LIMIT");
                    fire = next.fireAt();
                }
                case "FIXED_RATE" -> {
                    long interval = positive(trigger, "interval_seconds");
                    fire = PLANNER.nextFixedRate(time(required(trigger, "anchor_at")), interval, cursor);
                }
                case "ONCE" -> {
                    Instant once = time(required(trigger, "once_at"));
                    fire = once.isAfter(cursor) ? once : null;
                }
                default -> throw invalid("UNSUPPORTED_SCHEDULE");
            }
            if (fire == null || !fire.isBefore(end) || limit != null && fire.isAfter(limit))
                return excluded ? excluded() : no("NO_FIRE_ON_DATE");
            if (fire.isBefore(lower) || !fire.isAfter(cursor)) throw invalid("REPLAY_PLANNER_DID_NOT_ADVANCE");
            String calendar = calendar(state, optionalLong(trigger, "calendar_id"), fire);
            if (calendar.equals("UNKNOWN")) return unknown("CALENDAR_UNKNOWN");
            if (calendar.equals("OPEN"))
                return new Opportunity(true, false, optionalLong(trigger, "schedule_version"), "OPEN", null);
            excluded = true;
            cursor = fire;
        }
    }

    private static Opportunity dailyWindow(
            Map<String, Map<Long, JsonNode>> state,
            JsonNode trigger,
            Instant from,
            Instant end,
            Instant limit,
            int[] budget) {
        ZoneId zone = ZoneId.of(required(trigger, "timezone"));
        LocalTime begin = LocalTime.parse(required(trigger, "window_start")),
                finish = LocalTime.parse(required(trigger, "window_end"));
        if (!begin.isBefore(finish)) return unknown("DAILY_WINDOW_INVALID");
        LocalDate first = from.atZone(zone).toLocalDate().minusDays(1),
                last = end.atZone(zone).toLocalDate();
        boolean excluded = false, partial = false;
        for (LocalDate date = first; !date.isAfter(last); date = date.plusDays(1)) {
            if (--budget[0] < 0) return unknown("REPLAY_FIRE_LIMIT");
            var offsets = zone.getRules().getValidOffsets(date.atTime(begin));
            if (offsets.isEmpty()) continue;
            Instant start = date.atTime(begin).toInstant(offsets.getFirst()),
                    stop = date.atTime(finish).atZone(zone).toInstant();
            if (!stop.isAfter(from) || !start.isBefore(end)) continue;
            if (start.isBefore(from) || stop.isAfter(end) || limit != null && stop.isAfter(limit)) {
                partial = true;
                continue;
            }
            String a = calendar(state, optionalLong(trigger, "calendar_id"), start),
                    b = calendar(state, optionalLong(trigger, "calendar_id"), stop.minusNanos(1));
            if (a.equals("UNKNOWN") || b.equals("UNKNOWN")) return unknown("CALENDAR_UNKNOWN");
            if (a.equals("OPEN") && b.equals("OPEN"))
                return new Opportunity(true, false, optionalLong(trigger, "schedule_version"), "OPEN", null);
            if (!a.equals(b)) partial = true;
            else excluded = true;
        }
        return partial ? unknown("DAILY_WINDOW_RANDOM_FIRE_UNCERTAIN") : excluded ? excluded() : no("NO_FIRE_ON_DATE");
    }

    private static String calendar(Map<String, Map<Long, JsonNode>> state, Long id, Instant fire) {
        if (id == null) return "OPEN";
        JsonNode calendar = state.get("job_calendar").get(id);
        if (calendar == null || !enabled(calendar)) return "UNKNOWN";
        LocalDate date = fire.atZone(ZoneId.of(required(calendar, "timezone"))).toLocalDate();
        String result = null;
        for (JsonNode exception : state.get("job_calendar_date").values())
            if (Objects.equals(optionalLong(exception, "calendar_id"), id)
                    && required(exception, "local_date").equals(date.toString())) {
                String action = required(exception, "action");
                String value = Set.of("ALLOW", "INCLUDE").contains(action)
                        ? "OPEN"
                        : Set.of("DENY", "EXCLUDE").contains(action) ? "EXCLUDED" : "UNKNOWN";
                if (result != null && !result.equals(value)) return "UNKNOWN";
                result = value;
            }
        if (result != null) return result;
        JsonNode weekdays = calendar.path("excluded_weekdays");
        if (weekdays.isString()) weekdays = JSON.readTree(weekdays.asString());
        if (!weekdays.isArray()) return "UNKNOWN";
        for (JsonNode day : weekdays) {
            int weekday = day.asInt(-1);
            if (weekday < 1 || weekday > 7) return "UNKNOWN";
            if (weekday == date.getDayOfWeek().getValue()) return "EXCLUDED";
        }
        return "OPEN";
    }

    private static Opportunity no(String reason) {
        return new Opportunity(false, false, null, "OPEN", reason);
    }

    private static Opportunity unknown(String reason) {
        return new Opportunity(false, true, null, "UNKNOWN", reason);
    }

    private static Opportunity excluded() {
        return new Opportunity(false, false, null, "EXCLUDED", "CALENDAR_EXCLUDED");
    }

    private static boolean enabled(JsonNode row) {
        if (!row.path("enabled").isBoolean()) throw invalid("ENABLED_EVIDENCE_MISSING");
        return row.path("enabled").asBoolean();
    }

    private static boolean archived(JsonNode row) {
        return row.has("archived_at") && !row.path("archived_at").isNull();
    }

    private static Long optionalLong(JsonNode row, String key) {
        JsonNode value = row.path(key);
        if (value.isMissingNode() || value.isNull()) return null;
        try {
            long result = Long.parseLong(value.isString() ? value.asString() : value.toString());
            if (result < 1) throw invalid("ROW_ID_INVALID");
            return result;
        } catch (NumberFormatException malformed) {
            throw invalid("ROW_ID_INVALID");
        }
    }

    private static long positive(JsonNode row, String key) {
        Long value = optionalLong(row, key);
        if (value == null) throw invalid("REQUIRED_ROW_FIELD_MISSING");
        return value;
    }

    private static String required(JsonNode row, String key) {
        JsonNode value = row.path(key);
        if (value.isMissingNode() || value.isNull()) throw invalid("REQUIRED_ROW_FIELD_MISSING");
        return value.isString() ? value.asString() : value.toString();
    }

    private static Instant optionalTime(JsonNode row, String key) {
        return row.has(key) && !row.path(key).isNull() ? time(required(row, key)) : null;
    }

    private static Instant time(String value) {
        if (value == null) throw invalid("EVENT_TIME_MISSING");
        try {
            return Instant.parse(value);
        } catch (java.time.DateTimeException noOffset) {
            return LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
        }
    }

    private static Unprovable invalid(String code) {
        return new Unprovable(code);
    }

    private static final class Unprovable extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final String code;

        Unprovable(String code) {
            super(code);
            this.code = code;
        }
    }
}
