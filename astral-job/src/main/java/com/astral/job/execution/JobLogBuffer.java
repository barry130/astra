package com.astral.job.execution;

import com.astral.common.util.LogSanitizer;
import com.astral.dao.entity.JobAttempt;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobRunLog;
import com.astral.dao.mapper.JobRunLogMapper;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.metrics.JobMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Node-local detail transport. Durable ordering and authority always belong to the locked database row. */
final class JobLogBuffer implements AutoCloseable {
    private static final int CAPACITY = 10_000;
    // Fifty entries leave headroom for entity ID fill and sequence allocation inside the 500 ms SQL budget.
    private static final int BATCH_SIZE = 50;
    private static final int RESERVED = 1_000;
    private static final int MAX_BYTES = 16_384;
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED", "SKIPPED");
    private final Object gate = new Object();
    private final ArrayDeque<Entry> queue = new ArrayDeque<>();
    private final Map<Source, Loss> dropped = new LinkedHashMap<>();
    private final Set<Long> closing = new TreeSet<>();
    private final Set<Long> sealedPending = new TreeSet<>();
    private final LinkedHashSet<Long> recentlyClosed = new LinkedHashSet<>();
    private final Map<Long, Integer> inFlight = new HashMap<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean expedited = new AtomicBoolean();
    private final ScheduledExecutorService flusher;
    private final int capacity;
    private final JdbcTemplate jdbc;
    private final JobRunLogMapper logs;
    private final JsonMapper json;
    private final JobTransactionTemplate transactions;
    private volatile boolean stopped;
    volatile Runnable beforePersist = () -> {};
    private volatile boolean databaseAvailable = true;
    private volatile boolean unrecordedLoss;
    private List<Entry> retry = List.of();

    JobLogBuffer(JdbcTemplate jdbc, PlatformTransactionManager manager, JobRunLogMapper logs, JsonMapper json) {
        this(
                jdbc,
                manager,
                logs,
                json,
                CAPACITY,
                Executors.newSingleThreadScheduledExecutor(
                        Thread.ofPlatform().daemon().name("job-log-flusher").factory()));
    }

    JobLogBuffer(
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            JobRunLogMapper logs,
            JsonMapper json,
            int capacity,
            ScheduledExecutorService flusher) {
        if (capacity < 1 || capacity > CAPACITY) throw new IllegalArgumentException("Invalid log queue capacity");
        this.capacity = capacity;
        this.flusher = Objects.requireNonNull(flusher);
        this.jdbc = jdbc;
        this.logs = logs;
        this.json = json;
        transactions = new JobTransactionTemplate(manager);
        transactions.setTimeout(1);
        Gauge.builder("astral.job.logs.queue.size", this, JobLogBuffer::queued).register(Metrics.globalRegistry);
    }

    private int queued() {
        synchronized (gate) {
            return queue.size();
        }
    }

    void ensureAvailable() {
        if (stopped || !databaseAvailable)
            throw new TransientDataAccessResourceException("Job detail log database is unavailable");
    }

    void offer(
            JobExecutionKernel.Lease lease,
            boolean reconciliation,
            String code,
            String level,
            Map<String, Object> details) {
        if (code == null
                || !code.matches("[A-Z0-9_]{1,64}")
                || !Set.of("DEBUG", "INFO", "WARN", "ERROR").contains(level)) {
            throw new IllegalArgumentException("Invalid job log event or level");
        }
        Source source =
                new Source(lease.executionId(), lease.attemptId(), lease.ownerId(), lease.epoch(), reconciliation);
        LocalDateTime occurred = LocalDateTime.now(ZoneOffset.UTC);
        Entry entry = new Entry(source, code, level, sanitized(details), occurred);
        boolean fallback = false;
        synchronized (gate) {
            if (stopped
                    || sealedPending.contains(lease.executionId())
                    || recentlyClosed.contains(lease.executionId())) {
                throw new java.util.concurrent.RejectedExecutionException("Job detail logging has closed admission");
            }
            if (queue.size() < capacity) queue.addLast(entry);
            else if ("WARN".equals(level) || "ERROR".equals(level)) fallback = true;
            else {
                Entry victim = evictLowerPriority(entry);
                if (victim != null) {
                    queue.addLast(entry);
                    entry = victim;
                }
                Entry overflow = rememberLoss(entry);
                if (overflow != null) {
                    entry = overflow;
                    fallback = true;
                }
            }
            if (fallback) inFlight.merge(entry.source().executionId(), 1, Integer::sum);
        }
        try {
            if (fallback) persist(List.of(entry), Set.of());
        } catch (RuntimeException unavailable) {
            databaseAvailable = false;
            synchronized (gate) {
                // Reserved losses are bounded too. Exhausting them fails closed until this node restarts.
                if (rememberLoss(entry) != null) unrecordedLoss = true;
            }
            JobMetrics.increment("logs.flush.failure");
            throw unavailable;
        } finally {
            if (fallback) {
                synchronized (gate) {
                    inFlight.computeIfPresent(
                            entry.source().executionId(), (id, count) -> count == 1 ? null : count - 1);
                    gate.notifyAll();
                }
            }
            start();
            if (queued() >= BATCH_SIZE || fallback) expedite();
        }
    }

    /** Called only under gate; DEBUG and superseded progress have the lowest retention priority. */
    private Entry evictLowerPriority(Entry incoming) {
        if ("DEBUG".equals(incoming.level())) return null;
        for (var iterator = queue.iterator(); iterator.hasNext(); ) {
            Entry candidate = iterator.next();
            if ("DEBUG".equals(candidate.level())) {
                iterator.remove();
                return candidate;
            }
        }
        Map<ProgressKey, Entry> progress = new HashMap<>();
        if ("INFO".equals(incoming.level()) && incoming.code().contains("PROGRESS")) {
            progress.put(new ProgressKey(incoming.source(), incoming.code()), incoming);
        }
        Entry repeated = null;
        for (Entry candidate : queue) {
            if (!"INFO".equals(candidate.level()) || !candidate.code().contains("PROGRESS")) continue;
            ProgressKey key = new ProgressKey(candidate.source(), candidate.code());
            Entry prior = progress.putIfAbsent(key, candidate);
            if (prior != null) {
                repeated = prior == incoming ? candidate : prior;
                break;
            }
        }
        if (repeated != null) queue.remove(repeated);
        return repeated;
    }

    /** Returns a synchronous loss record only when the reserved loss slots are full. */
    private Entry rememberLoss(Entry entry) {
        Source source = entry.source();
        Loss previous = dropped.get(source);
        JobMetrics.increment("logs.dropped");
        if (previous != null) {
            LocalDateTime first = previous.first().isBefore(entry.occurred()) ? previous.first() : entry.occurred();
            LocalDateTime last = previous.last().isAfter(entry.occurred()) ? previous.last() : entry.occurred();
            dropped.put(source, new Loss(previous.count() + 1, first, last));
        } else if (dropped.size() < RESERVED) {
            dropped.put(source, new Loss(1, entry.occurred(), entry.occurred()));
        } else return droppedEntry(source, new Loss(1, entry.occurred(), entry.occurred()));
        return null;
    }

    void terminal(long executionId) {
        JobMetrics.committed(() -> {
            synchronized (gate) {
                // Persistent maintenance discovers any terminal overflow after the two-second budget.
                if (!stopped && !recentlyClosed.contains(executionId) && closing.size() < CAPACITY)
                    closing.add(executionId);
            }
            start();
            expedite();
        });
    }

    private void start() {
        synchronized (gate) {
            if (!stopped && started.compareAndSet(false, true)) {
                flusher.scheduleWithFixedDelay(this::flush, 500, 500, TimeUnit.MILLISECONDS);
            }
        }
    }

    private void expedite() {
        synchronized (gate) {
            if (!stopped && expedited.compareAndSet(false, true))
                flusher.execute(() -> {
                    expedited.set(false);
                    flush();
                });
        }
    }

    synchronized void flush() {
        if (!stopped) flushBatch();
    }

    private void flushBatch() {
        List<Entry> batch = retry;
        Set<Long> closeBatch = new TreeSet<>();
        synchronized (gate) {
            if (batch.isEmpty()) {
                batch = new ArrayList<>(BATCH_SIZE);
                var losses = dropped.entrySet().iterator();
                while (losses.hasNext() && batch.size() < BATCH_SIZE) {
                    var loss = losses.next();
                    batch.add(droppedEntry(loss.getKey(), loss.getValue()));
                    losses.remove();
                }
                while (!queue.isEmpty() && batch.size() < BATCH_SIZE) batch.add(queue.removeFirst());
            }
            for (Long id : closing) {
                if (closeBatch.size() >= BATCH_SIZE) break;
                if (inFlight.getOrDefault(id, 0) == 0
                        && queue.stream().noneMatch(entry -> entry.source().executionId() == id)
                        && dropped.keySet().stream().noneMatch(source -> source.executionId() == id)) {
                    closeBatch.add(id);
                    sealedPending.add(id);
                }
            }
        }
        if (batch.isEmpty() && closeBatch.isEmpty()) return;
        try {
            persist(batch, closeBatch);
            retry = List.of();
            databaseAvailable = !unrecordedLoss;
            synchronized (gate) {
                closing.removeAll(closeBatch);
                sealedPending.removeAll(closeBatch);
                recentlyClosed.addAll(closeBatch);
                while (recentlyClosed.size() > CAPACITY) recentlyClosed.removeFirst();
                // Older cache misses remain fenced against persisted CLOSED/epoch state in persist().
            }
            if (queued() >= BATCH_SIZE) expedite();
        } catch (RuntimeException unavailable) {
            // Keep at most one in-flight batch. No success is invented while SQL is unavailable.
            retry = batch;
            databaseAvailable = false;
            JobMetrics.increment("logs.flush.failure");
        }
    }

    private void persist(List<Entry> entries, Set<Long> closeBatch) {
        beforePersist.run();
        transactions.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL lock_timeout='50ms'");
            jdbc.execute("SET LOCAL statement_timeout='500ms'");
            long startedAt = System.nanoTime();
            Set<Long> ids = new TreeSet<>(closeBatch);
            entries.forEach(entry -> ids.add(entry.source().executionId()));
            LocalDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
            for (Long id : ids) {
                applyRemainingBudget(startedAt);
                List<JobExecution> found = jdbc.query(
                        "SELECT * FROM job_execution WHERE id=? FOR UPDATE",
                        BeanPropertyRowMapper.newInstance(JobExecution.class),
                        id);
                if (found.isEmpty()) continue;
                JobExecution execution = found.getFirst();
                Map<Long, JobAttempt> attempts = new HashMap<>();
                for (Entry entry : entries) {
                    if (entry.source().executionId() != id) continue;
                    applyRemainingBudget(startedAt);
                    JobAttempt attempt = attempts.computeIfAbsent(entry.source().attemptId(), attemptId -> {
                        List<JobAttempt> rows = jdbc.query(
                                "SELECT * FROM job_attempt WHERE id=? AND execution_id=?",
                                BeanPropertyRowMapper.newInstance(JobAttempt.class),
                                attemptId,
                                id);
                        return rows.isEmpty() ? null : rows.getFirst();
                    });
                    if (!valid(execution, attempt, entry.source(), now)) {
                        gap(execution, entry.source().attemptId(), "STALE_LOG_SOURCE", now, startedAt);
                        continue;
                    }
                    if ("LOG_DROPPED".equals(entry.code())) execution.setLogState("INCOMPLETE");
                    append(
                            id,
                            entry.source().attemptId(),
                            "STEP",
                            entry.level(),
                            entry.code(),
                            entry.details(),
                            entry.occurred(),
                            now,
                            startedAt);
                }
                applyRemainingBudget(startedAt);
                if (closeBatch.contains(id) && TERMINAL.contains(execution.getState())) {
                    if (execution.getFinishedAt() == null
                            || execution.getFinishedAt().plusSeconds(2).isBefore(now)) {
                        gap(execution, null, "TERMINAL_FLUSH_EXPIRED", now, startedAt);
                    }
                    String state = "INCOMPLETE".equals(execution.getLogState()) ? "INCOMPLETE" : "CLOSED";
                    jdbc.update("UPDATE job_execution SET log_state=?,log_closed_at=? WHERE id=?", state, now, id);
                } else if ("INCOMPLETE".equals(execution.getLogState())) {
                    jdbc.update("UPDATE job_execution SET log_state='INCOMPLETE' WHERE id=?", id);
                }
            }
            // The final INSERT/close update must fit the same budget as every earlier statement.
            if (System.nanoTime() - startedAt > TimeUnit.MILLISECONDS.toNanos(500)) {
                throw new TransientDataAccessResourceException("Job log batch exceeded its SQL budget");
            }
        });
    }

    private void applyRemainingBudget(long startedAt) {
        if (startedAt == 0) return;
        long remaining = TimeUnit.MILLISECONDS.toNanos(500) - (System.nanoTime() - startedAt);
        if (remaining <= 0) throw new TransientDataAccessResourceException("Job log batch exceeded its SQL budget");
        long millis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
        jdbc.queryForObject(
                "SELECT set_config('statement_timeout', ?, true)", String.class, Long.toString(millis) + "ms");
    }

    private boolean valid(JobExecution execution, JobAttempt attempt, Source source, LocalDateTime now) {
        if (attempt == null || "CLOSED".equals(execution.getLogState())) return false;
        long epoch = source.reconciliation() ? execution.getReconcileEpoch() : execution.getOwnerEpoch();
        if (epoch != source.epoch()
                || !Objects.equals(attempt.getOwnerEpoch(), source.epoch())
                || !Objects.equals(attempt.getOwnerId(), source.ownerId())
                || !Objects.equals(attempt.getKind(), source.reconciliation() ? "RECONCILE" : "EXECUTE")) return false;
        if ("RUNNING".equals(attempt.getState())) {
            LocalDateTime until =
                    source.reconciliation() ? execution.getReconcileLeaseUntil() : execution.getLeaseUntil();
            String owner = source.reconciliation() ? execution.getReconcileOwner() : execution.getOwnerId();
            return Objects.equals(owner, source.ownerId()) && until != null && until.isAfter(now);
        }
        return attempt.getFinishedAt() != null
                && !attempt.getFinishedAt().plusSeconds(2).isBefore(now);
    }

    private void gap(JobExecution execution, Long attemptId, String reason, LocalDateTime now) {
        gap(execution, attemptId, reason, now, 0);
    }

    private void gap(JobExecution execution, Long attemptId, String reason, LocalDateTime now, long startedAt) {
        if (!"INCOMPLETE".equals(execution.getLogState())) {
            append(
                    execution.getId(),
                    attemptId,
                    "RECOVERY",
                    "WARN",
                    "LOG_GAP",
                    sanitized(Map.of("lostCount", "unknown", "reason", reason)),
                    now,
                    now,
                    startedAt);
            execution.setLogState("INCOMPLETE");
            JobMetrics.committed(() -> JobMetrics.increment("logs.gap"));
        }
    }

    int expireOpenTerminal(int limit) {
        return Objects.requireNonNull(transactions.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout='50ms'");
            jdbc.execute("SET LOCAL statement_timeout='500ms'");
            LocalDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
            List<JobExecution> overdue =
                    jdbc.query("""
                    SELECT * FROM job_execution
                    WHERE log_state='OPEN'
                      AND state IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED','SKIPPED')
                      AND finished_at < CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - INTERVAL '2 seconds'
                    ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED
                    """, BeanPropertyRowMapper.newInstance(JobExecution.class), Math.min(limit, BATCH_SIZE));
            for (JobExecution execution : overdue) {
                gap(execution, null, "TERMINAL_FLUSH_NOT_CONFIRMED", now);
                jdbc.update(
                        "UPDATE job_execution SET log_state='INCOMPLETE',log_closed_at=? WHERE id=?",
                        now,
                        execution.getId());
            }
            return overdue.size();
        }));
    }

    /** Called inside the same transaction as a state/operation change, never through the asynchronous queue. */
    void critical(
            long executionId,
            Long attemptId,
            String phase,
            String level,
            String eventCode,
            Map<String, Object> details,
            LocalDateTime now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Critical job logs require the state transaction");
        }
        append(executionId, attemptId, phase, level, eventCode, sanitized(details), now, now);
    }

    private void append(
            long executionId,
            Long attemptId,
            String phase,
            String level,
            String code,
            String details,
            LocalDateTime occurred,
            LocalDateTime committed) {
        append(executionId, attemptId, phase, level, code, details, occurred, committed, 0);
    }

    private void append(
            long executionId,
            Long attemptId,
            String phase,
            String level,
            String code,
            String details,
            LocalDateTime occurred,
            LocalDateTime committed,
            long startedAt) {
        applyRemainingBudget(startedAt);
        Map<String, Object> allocated = jdbc.queryForMap("""
                UPDATE job_execution
                SET next_log_seq=next_log_seq+1,log_last_committed_at=?
                WHERE id=?
                RETURNING next_log_seq,
                          COALESCE((snapshot_json::jsonb #>> '{policy,retention,logDays}')::integer,0) AS log_days
                """, committed, executionId);
        long sequence = ((Number) allocated.get("next_log_seq")).longValue();
        int retentionDays = ((Number) allocated.get("log_days")).intValue();
        JobRunLog log = new JobRunLog();
        log.setExecutionId(executionId);
        log.setAttemptId(attemptId);
        log.setSequenceNo(sequence);
        log.setOccurredAt(occurred);
        log.setExpiresAt(retentionDays > 0 ? occurred.plusDays(retentionDays) : null);
        log.setPhase(phase);
        log.setLevel(level);
        log.setEventCode(code);
        log.setDetailJson(details);
        log.setCreateTime(committed);
        log.setUpdateTime(committed);
        applyRemainingBudget(startedAt);
        logs.insert(log);
        JobMetrics.committed(() -> JobMetrics.increment("logs.written"));
    }

    private Entry droppedEntry(Source source, Loss loss) {
        return new Entry(
                source,
                "LOG_DROPPED",
                "WARN",
                sanitized(Map.of(
                        "droppedCount",
                        loss.count(),
                        "from",
                        loss.first().toString(),
                        "to",
                        loss.last().toString())),
                loss.last());
    }

    private String sanitized(Map<String, Object> details) {
        String encoded = json.writeValueAsString(clean(details, 0));
        if (encoded.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES) return encoded;
        String summary = encoded.substring(0, Math.min(encoded.length(), 2_000));
        return json.writeValueAsString(Map.of("truncated", true, "summary", summary));
    }

    private Object clean(Object value, int depth) {
        if (depth > 8) return "[truncated]";
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (var item : map.entrySet()) {
                if (result.size() >= 100) {
                    result.put("truncated", true);
                    break;
                }
                String key = String.valueOf(item.getKey());
                String normalized = key.toLowerCase(Locale.ROOT);
                boolean sensitive = LogSanitizer.isSensitiveKey(key)
                        || normalized.contains("cookie")
                        || normalized.contains("storage")
                        || normalized.contains("codeverifier")
                        || normalized.contains("devicecode")
                        || normalized.contains("usercode")
                        || normalized.contains("verification")
                        || normalized.contains("html")
                        || normalized.contains("body");
                result.put(
                        key.length() > 128 ? key.substring(0, 128) : key,
                        sensitive ? LogSanitizer.MASK : clean(item.getValue(), depth + 1));
            }
            return result;
        }
        if (value instanceof Collection<?> items)
            return items.stream().limit(100).map(item -> clean(item, depth + 1)).toList();
        if (value instanceof Number || value instanceof Boolean || value == null) return value;
        if (!(value instanceof CharSequence)) return "[unsupported]";
        String text = LogSanitizer.mask(value.toString());
        text = text.replaceAll("(?i)Bearer[ ]+[^ ,;]+", "Bearer ******");
        return text;
    }

    @Override
    public synchronized void close() {
        synchronized (gate) {
            if (stopped) return;
            stopped = true;
        }
        flusher.shutdown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        try {
            do {
                flushBatch();
                if (!databaseAvailable) break;
                synchronized (gate) {
                    if (queue.isEmpty()
                            && dropped.isEmpty()
                            && closing.isEmpty()
                            && retry.isEmpty()
                            && inFlight.isEmpty()) break;
                    if (!inFlight.isEmpty() && queue.isEmpty() && dropped.isEmpty() && retry.isEmpty()) {
                        try {
                            gate.wait(20);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            } while (System.nanoTime() < deadline);
        } finally {
            // Persistent maintenance marks any unconfirmed terminal drain as INCOMPLETE.
            flusher.shutdownNow();
        }
    }

    private record Source(long executionId, long attemptId, String ownerId, long epoch, boolean reconciliation) {}

    private record Entry(Source source, String code, String level, String details, LocalDateTime occurred) {}

    private record ProgressKey(Source source, String code) {}

    private record Loss(long count, LocalDateTime first, LocalDateTime last) {}
}
