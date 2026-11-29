package com.astral.job.api;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Namespace-owned mapping from a durable outbox event to executions waiting for an external authorization.
 *
 * <p>The kernel never guesses a wake target from payload shape: a namespace must declare the event types it
 * consumes and resolve the frozen business identity itself. Resolved targets only ever wake executions of the
 * same namespace, the same business key and the same business date; an event from another day never back-fills
 * a closed business date.
 */
public interface JobAuthorizationWakePolicy {
    String namespace();

    /** Event types this policy consumes. Events outside the set are ignored without inspecting the payload. */
    Set<String> eventTypes();

    /** Empty when the event is not a completed authorization or its business date already closed. */
    Optional<Wake> resolve(String eventType, Map<String, Object> payload);

    record Wake(String businessKey, LocalDate businessDate) {
        public Wake {
            if (businessKey == null || businessKey.isBlank() || businessKey.length() > 256)
                throw new IllegalArgumentException("A wake target requires a bounded business key");
            if (businessDate == null) throw new IllegalArgumentException("A wake target requires a business date");
        }
    }
}
