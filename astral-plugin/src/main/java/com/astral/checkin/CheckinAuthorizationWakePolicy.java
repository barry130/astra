package com.astral.checkin;

import com.astral.job.api.JobAuthorizationWakePolicy;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Resolves the durable {@code checkinAuthorizationCompleted} event into the frozen business identity
 * whose WAITING_AUTH executions may wake. The business key is byte-identical to
 * {@link CheckinOwnerPolicy#freeze}: {@code CHECKIN:{siteId}:{accountId}:{businessDate}}, where the
 * emitting side derives businessDate with the site business timezone and day-reset rule, so a late
 * event from another day never revives a closed business date. Credential generations stay in the
 * payload for audit only: the kernel wake re-validates the live credentials through the full owner
 * gate, so a stale-generation event can never wake an execution that maintenance would block.
 */
@Component
public final class CheckinAuthorizationWakePolicy implements JobAuthorizationWakePolicy {
    static final String EVENT_TYPE = "checkinAuthorizationCompleted";

    @Override
    public String namespace() {
        return CheckinPlugin.ID;
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(EVENT_TYPE);
    }

    @Override
    public Optional<Wake> resolve(String eventType, Map<String, Object> payload) {
        if (!EVENT_TYPE.equals(eventType) || payload == null) return Optional.empty();
        Long siteId = identifier(payload.get("siteId"));
        Long accountId = identifier(payload.get("accountId"));
        String businessDate = text(payload.get("businessDate"));
        if (siteId == null || accountId == null || businessDate == null) return Optional.empty();
        LocalDate date;
        try {
            date = LocalDate.parse(businessDate);
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
        return Optional.of(new Wake("CHECKIN:" + siteId + ":" + accountId + ":" + date, date));
    }

    private static Long identifier(Object value) {
        String raw = text(value);
        if (raw == null) return null;
        try {
            long parsed = Long.parseLong(raw);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    private static String text(Object value) {
        if (value == null) return null;
        String raw = value.toString().trim();
        return raw.isEmpty() ? null : raw;
    }
}
