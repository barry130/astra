package com.astral.job.schedule;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.random.RandomGenerator;
import org.springframework.scheduling.support.CronExpression;

/** Pure time planner shared by preview and persistence materialization. */
public final class JobTriggerPlanner {
    private static final int MAX_CRON_SEARCH = 4_000;
    private static final int MAX_CATCH_UP = 1_000;

    public PlannedTime next(JobSchedule schedule, Instant after, RandomGenerator jitter) {
        Objects.requireNonNull(schedule, "schedule");
        Objects.requireNonNull(after, "after");
        Objects.requireNonNull(jitter, "jitter");
        Instant scheduled = switch (schedule.type()) {
            case CRON -> nextCron(schedule.expression(), schedule.zone(), after).orElse(null);
            case FIXED_RATE -> nextFixedRate(schedule.anchor(), schedule.intervalSeconds(), after);
            case FIXED_DELAY -> throw new IllegalStateException("FIXED_DELAY requires predecessor terminal time");
            case DAILY_WINDOW -> nextDailyWindow(schedule.windowStart(), schedule.windowEnd(), schedule.zone(), after);
            case ONCE -> schedule.onceAt().isAfter(after) ? schedule.onceAt() : null;
            case DEPENDENCY -> null;
        };
        if (scheduled == null) {
            return null;
        }
        long delay = schedule.jitterSeconds() == 0 ? 0 : jitter.nextLong(schedule.jitterSeconds() + 1);
        return new PlannedTime(scheduled, scheduled.plusSeconds(delay));
    }

    public PlannedTime nextFixedDelay(Instant predecessorFinishedAt, long delaySeconds, ZoneId zone) {
        Objects.requireNonNull(predecessorFinishedAt, "predecessorFinishedAt");
        Objects.requireNonNull(zone, "zone");
        if (delaySeconds <= 0 || delaySeconds > 31_536_000) {
            throw new IllegalArgumentException("delaySeconds must be in [1,31536000]");
        }
        Instant candidate = predecessorFinishedAt.plusSeconds(delaySeconds);
        return new PlannedTime(candidate, candidate);
    }

    /** Optional.empty means that the parser proved no successor; a search limit is never that proof. */
    public Optional<Instant> nextCron(String expression, ZoneId zone, Instant after) {
        CronSearchResult result = searchCron(expression, zone, after, MAX_CRON_SEARCH, Instant.MAX);
        if (result.status() == CronSearchStatus.PREVIEW_LIMIT_REACHED) {
            throw new IllegalStateException(result.status().name());
        }
        return Optional.ofNullable(result.fireAt());
    }

    /** Bounded preview contract: callers retain prior results and report the exact stopping reason. */
    public CronSearchResult searchCron(
            String expression, ZoneId zone, Instant after, int maximumCandidates, Instant horizon) {
        Objects.requireNonNull(zone, "zone");
        Objects.requireNonNull(after, "after");
        Objects.requireNonNull(horizon, "horizon");
        if (maximumCandidates < 1 || maximumCandidates > MAX_CRON_SEARCH || horizon.isBefore(after)) {
            throw new IllegalArgumentException("Invalid cron search budget");
        }
        String normalized = normalizeCron(expression);
        CronExpression cron = CronExpression.parse(normalized);
        LocalDateTime cursor = LocalDateTime.ofInstant(after, zone);
        for (int scanned = 1; scanned <= maximumCandidates; scanned++) {
            LocalDateTime candidate = cron.next(cursor);
            if (candidate == null) {
                return new CronSearchResult(normalized, CronSearchStatus.NO_NEXT_FIRE, null, scanned);
            }
            Optional<Instant> resolved = resolveLocal(candidate, zone);
            if (resolved.isPresent() && resolved.get().isAfter(after)) {
                if (resolved.get().isAfter(horizon)) {
                    return new CronSearchResult(normalized, CronSearchStatus.PREVIEW_LIMIT_REACHED, null, scanned);
                }
                return new CronSearchResult(normalized, CronSearchStatus.FOUND, resolved.get(), scanned);
            }
            // A gap has no Instant; its local candidate still consumes the caller's finite horizon.
            if (!horizon.equals(Instant.MAX) && candidate.isAfter(LocalDateTime.ofInstant(horizon, zone))) {
                return new CronSearchResult(normalized, CronSearchStatus.PREVIEW_LIMIT_REACHED, null, scanned);
            }
            cursor = candidate;
        }
        return new CronSearchResult(normalized, CronSearchStatus.PREVIEW_LIMIT_REACHED, null, maximumCandidates);
    }

    public static String normalizeCron(String expression) {
        try {
            if (expression == null || expression.isBlank() || expression.length() > 256) {
                throw new IllegalArgumentException("expression is required and must not exceed 256 characters");
            }
            java.util.StringTokenizer tokenizer = new java.util.StringTokenizer(expression);
            List<String> fields = new ArrayList<>();
            while (tokenizer.hasMoreTokens()) fields.add(tokenizer.nextToken());
            String normalized = switch (fields.size()) {
                case 5 -> "0 " + String.join(" ", fields);
                case 6 -> String.join(" ", fields);
                default -> throw new IllegalArgumentException("expression requires five or six fields");
            };
            CronExpression.parse(normalized);
            return normalized;
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("INVALID_CRON: expression", failure);
        }
    }

    public enum CronSearchStatus {
        FOUND,
        NO_NEXT_FIRE,
        PREVIEW_LIMIT_REACHED
    }

    public record CronSearchResult(
            String normalizedExpression, CronSearchStatus status, Instant fireAt, int scannedCandidates) {}

    public Instant nextFixedRate(Instant anchor, long intervalSeconds, Instant after) {
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(after, "after");
        if (intervalSeconds <= 0) {
            throw new IllegalArgumentException("intervalSeconds must be positive");
        }
        if (anchor.isAfter(after)) {
            return anchor;
        }
        long elapsed = Duration.between(anchor, after).getSeconds();
        long n = Math.floorDiv(elapsed, intervalSeconds) + 1;
        try {
            return anchor.plusSeconds(Math.multiplyExact(n, intervalSeconds));
        } catch (ArithmeticException | java.time.DateTimeException ex) {
            throw new IllegalArgumentException("FIXED_RATE occurrence overflows supported time", ex);
        }
    }

    public Instant nextDailyWindow(LocalTime start, LocalTime end, ZoneId zone, Instant after) {
        return nextDailyWindow(start, end, 0, zone, after, new java.util.Random());
    }

    public Instant nextDailyWindow(
            LocalTime start,
            LocalTime end,
            long maximumOffsetSeconds,
            ZoneId zone,
            Instant after,
            RandomGenerator jitter) {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        Objects.requireNonNull(zone, "zone");
        Objects.requireNonNull(after, "after");
        Objects.requireNonNull(jitter, "jitter");
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("DAILY_WINDOW must not cross midnight");
        }
        Duration window = Duration.between(start, end);
        if (maximumOffsetSeconds < 0 || maximumOffsetSeconds > window.toSeconds()) {
            throw new IllegalArgumentException("window jitter exceeds daily window");
        }
        LocalDate localDate = LocalDateTime.ofInstant(after, zone).toLocalDate();
        for (int i = 0; i < 3_660; i++) {
            long offset = maximumOffsetSeconds == 0 ? 0 : jitter.nextLong(maximumOffsetSeconds + 1);
            LocalDateTime candidate = localDate.plusDays(i).atTime(start).plusSeconds(offset);
            Optional<Instant> resolved = resolveLocal(candidate, zone);
            if (resolved.isPresent() && resolved.get().isAfter(after)) {
                return resolved.get();
            }
        }
        throw new IllegalStateException("No daily window occurrence within ten years");
    }

    public MisfireResult applyMisfire(
            List<Instant> planned,
            Instant now,
            Duration misfireGrace,
            MisfirePolicy policy,
            int catchUpLimit,
            Duration catchUpAgeLimit) {
        Objects.requireNonNull(planned, "planned");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(misfireGrace, "misfireGrace");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(catchUpAgeLimit, "catchUpAgeLimit");
        if (misfireGrace.isNegative() || catchUpAgeLimit.isNegative()) {
            throw new IllegalArgumentException("Grace and catch-up age must be non-negative");
        }
        if (planned.size() > MAX_CATCH_UP || catchUpLimit < 0 || catchUpLimit > MAX_CATCH_UP) {
            throw new IllegalArgumentException("Misfire candidate count exceeds limit");
        }
        List<Instant> ordered = planned.stream().sorted().distinct().toList();
        List<Instant> future = ordered.stream().filter(t -> t.isAfter(now)).toList();
        List<Instant> withinGrace = ordered.stream()
                .filter(t -> !t.isAfter(now) && !t.plus(misfireGrace).isBefore(now))
                .toList();
        List<Instant> missed = ordered.stream()
                .filter(t -> !t.isAfter(now) && t.plus(misfireGrace).isBefore(now))
                .toList();
        Instant nextFuture = future.isEmpty() ? null : future.getFirst();
        return switch (policy) {
            case SKIP -> new MisfireResult(withinGrace, missed.size(), nextFuture);
            case FIRE_ONCE -> {
                List<Instant> selected = new ArrayList<>(withinGrace);
                if (!missed.isEmpty()) {
                    selected.add(missed.getLast());
                }
                selected.sort(Instant::compareTo);
                yield new MisfireResult(selected, Math.max(0, missed.size() - 1), nextFuture);
            }
            case CATCH_UP -> {
                Instant oldestAllowed = now.minus(catchUpAgeLimit);
                List<Instant> eligible =
                        missed.stream().filter(t -> !t.isBefore(oldestAllowed)).toList();
                List<Instant> selected = new ArrayList<>(withinGrace);
                selected.addAll(eligible.subList(0, Math.min(catchUpLimit, eligible.size())));
                selected.sort(Instant::compareTo);
                int skipped = missed.size() - Math.min(catchUpLimit, eligible.size());
                yield new MisfireResult(selected, skipped, nextFuture);
            }
        };
    }

    /** Exponential retry with cap before optional full jitter. */
    public Instant retryAt(Instant now, int retryNumber, long baseSeconds, long maxSeconds, RandomGenerator random) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(random, "random");
        if (retryNumber < 1 || baseSeconds < 1 || maxSeconds < baseSeconds || maxSeconds > 31_536_000) {
            throw new IllegalArgumentException("Invalid retry policy");
        }
        long multiplier = 1L << Math.min(retryNumber - 1, 62);
        long capped;
        try {
            capped = Math.min(maxSeconds, Math.multiplyExact(baseSeconds, multiplier));
        } catch (ArithmeticException ex) {
            capped = maxSeconds;
        }
        long delay = capped == 1 ? 1 : random.nextLong(1, capped + 1);
        return now.plusSeconds(delay);
    }

    /** Gap local times are skipped; overlap resolves only to the earlier instant (first offset). */
    private Optional<Instant> resolveLocal(LocalDateTime local, ZoneId zone) {
        ZoneRules rules = zone.getRules();
        List<ZoneOffset> offsets = rules.getValidOffsets(local);
        if (offsets.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(local.toInstant(offsets.getFirst()));
    }

    public record PlannedTime(Instant scheduledFor, Instant availableAt) {
        public PlannedTime {
            Objects.requireNonNull(scheduledFor, "scheduledFor");
            Objects.requireNonNull(availableAt, "availableAt");
            if (availableAt.isBefore(scheduledFor)) {
                throw new IllegalArgumentException("availableAt must not precede scheduledFor");
            }
        }
    }

    public record MisfireResult(List<Instant> materialize, int skippedCount, Instant nextFuture) {
        public MisfireResult {
            materialize = List.copyOf(materialize);
            if (skippedCount < 0) {
                throw new IllegalArgumentException("skippedCount must not be negative");
            }
        }
    }
}
