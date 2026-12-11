package com.astral.qt.recommend;

import com.astral.job.api.JobContext;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobResult;
import com.astral.plugin.api.PluginRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public final class EmptyTagSongCleanupHandler implements JobHandler {
    public static final String TYPE = "QT_RECOMMEND_EMPTY_TAG_CLEANUP";
    static final int BATCH_SIZE = 200;
    private final RecommendStore store;
    private final PluginRegistry plugins;

    public EmptyTagSongCleanupHandler(RecommendStore store, PluginRegistry plugins) {
        this.store = store;
        this.plugins = plugins;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public String displayName() {
        return "轻听无标签曲库清理";
    }

    @Override
    public Map<String, Object> parameterSchema() {
        return Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.IDEMPOTENT, Capability.RECONCILABLE);
    }

    @Override
    public void validate(Map<String, Object> parameters) {
        if (parameters == null || !parameters.isEmpty())
            throw new IllegalArgumentException("Cleanup takes no parameters");
    }

    @Override
    public JobResult execute(JobContext context) {
        try {
            context.checkActive();
            if (!plugins.isEnabled("qt")) {
                return result(JobResult.Outcome.ALREADY_DONE, "PLUGIN_DISABLED", null, 0, 0, 0);
            }
            RecommendStore.ArchiveBatch batch = store.archiveEmptyTagSongs(BATCH_SIZE);
            context.checkActive();
            long remaining = store.emptyTagSongCount();
            if (batch.scanned() == BATCH_SIZE) {
                return result(
                        JobResult.Outcome.YIELD,
                        "EMPTY_TAG_CLEANUP_CONTINUE",
                        Instant.now().plusMillis(250),
                        batch.scanned(),
                        batch.archived(),
                        remaining);
            }
            return result(
                    JobResult.Outcome.SUCCESS,
                    "EMPTY_TAG_CLEANUP_COMPLETE",
                    null,
                    batch.scanned(),
                    batch.archived(),
                    remaining);
        } finally {
            context.reportStopped();
        }
    }

    @Override
    public JobResult reconcile(JobContext context) {
        context.checkActive();
        return new JobResult(
                JobResult.Outcome.UNKNOWN,
                "EMPTY_TAG_CLEANUP_STOP_UNCONFIRMED",
                null,
                null,
                Map.of(),
                Map.of("resumeRequired", true, "remaining", store.emptyTagSongCount()));
    }

    private static JobResult result(
            JobResult.Outcome outcome,
            String reason,
            Instant availableAt,
            long scanned,
            long archived,
            long remaining) {
        return new JobResult(
                outcome,
                reason,
                null,
                availableAt,
                Map.of("scanned", scanned, "archived", archived),
                Map.of("remaining", remaining));
    }
}
