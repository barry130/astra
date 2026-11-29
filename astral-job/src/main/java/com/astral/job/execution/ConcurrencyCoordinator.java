package com.astral.job.execution;

import com.astral.job.schedule.ConcurrencyPolicy;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Pure decision function; the caller must execute it while holding the definition row lock. */
public final class ConcurrencyCoordinator {
    public Decision decide(ConcurrencyPolicy policy, int maxParallel, List<ActiveExecution> active) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(active, "active");
        if (maxParallel < 1 || maxParallel > 1_000) {
            throw new IllegalArgumentException("maxParallel must be in [1,1000]");
        }
        List<ActiveExecution> occupying = active.stream()
                .filter(item -> item.state().occupiesConcurrencySlot())
                .sorted(Comparator.comparing(ActiveExecution::scheduledFor).thenComparingLong(ActiveExecution::id))
                .toList();
        if (occupying.isEmpty()) {
            return new Decision(Action.START, List.of());
        }
        return switch (policy) {
            case SERIAL -> new Decision(Action.QUEUE, List.of());
            case SKIP_IF_RUNNING -> new Decision(Action.SKIP, List.of());
            case PARALLEL ->
                occupying.size() < maxParallel
                        ? new Decision(Action.START, List.of())
                        : new Decision(Action.QUEUE, List.of());
            case REPLACE ->
                new Decision(
                        Action.REQUEST_CANCEL,
                        occupying.stream().map(ActiveExecution::id).toList());
        };
    }

    public enum Action {
        START,
        QUEUE,
        SKIP,
        REQUEST_CANCEL
    }

    public record ActiveExecution(long id, ExecutionState state, java.time.Instant scheduledFor) {
        public ActiveExecution {
            if (id <= 0) {
                throw new IllegalArgumentException("id must be positive");
            }
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(scheduledFor, "scheduledFor");
        }
    }

    public record Decision(Action action, List<Long> predecessors) {
        public Decision {
            Objects.requireNonNull(action, "action");
            predecessors = List.copyOf(predecessors);
        }
    }
}
