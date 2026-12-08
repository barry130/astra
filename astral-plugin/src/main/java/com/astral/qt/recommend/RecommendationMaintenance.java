package com.astral.qt.recommend;

import com.astral.plugin.api.PluginRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Incremental maintenance, single worker across application instances, bounded work per minute. */
@Slf4j
@Component
@RequiredArgsConstructor
public class RecommendationMaintenance {
    private final RecommendStore store;
    private final PluginRegistry plugins;

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void maintain() {
        if (!plugins.isEnabled("qt")) return;
        try {
            store.transaction().executeWithoutResult(tx -> {
                Boolean acquired = store.getJdbc()
                        .queryForObject(
                                "SELECT pg_try_advisory_xact_lock(hashtextextended('qt-recommend:maintenance',0))",
                                Boolean.class);
                if (!Boolean.TRUE.equals(acquired)) return;
                store.reanalyze(100);
                store.getJdbc()
                        .update(
                                "DELETE FROM qt_rec_result WHERE id IN (SELECT id FROM qt_rec_result WHERE expires_at<? ORDER BY expires_at LIMIT 500)",
                                System.currentTimeMillis() - 7L * 86400000);
            });
        } catch (RuntimeException ex) {
            log.warn("Recommendation maintenance will retry next minute", ex);
        }
    }
}
