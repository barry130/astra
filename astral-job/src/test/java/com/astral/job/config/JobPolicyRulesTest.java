package com.astral.job.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JobPolicyRulesTest {
    @Test
    void notificationWindowDefaultsToThirtyMinutesAndNullInherits() {
        assertEquals(1800, window(JobPolicyRules.effective(Map.of(), Map.of())));
        Map<String, Object> inherit = new LinkedHashMap<>();
        inherit.put("windowSeconds", null);
        assertEquals(
                120,
                window(JobPolicyRules.effective(
                        Map.of("notification", Map.of("windowSeconds", 120)), Map.of("notification", inherit))));
    }

    @Test
    void notificationWindowAllowsOffOrSixtySecondsThroughOneDay() {
        for (int value : new int[] {0, 60, 1800, 86400})
            assertEquals(
                    value,
                    window(JobPolicyRules.effective(Map.of(), Map.of("notification", Map.of("windowSeconds", value)))));
        for (int value : new int[] {-1, 1, 59, 86401}) {
            Map<String, Object> policy = new LinkedHashMap<>(JobPolicyRules.defaults());
            policy.put("notification", Map.of("windowSeconds", value));
            assertThrows(IllegalArgumentException.class, () -> JobPolicyRules.global(policy));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> JobPolicyRules.effective(Map.of(), Map.of("notification", Map.of("windowSeconds", value))));
        }
    }

    private int window(Map<String, Object> policy) {
        return JobPolicyRules.integer(JobPolicyRules.object(policy.get("notification")), "windowSeconds", 0, 86400);
    }
}
