package com.astral.qt.recommend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.astral.job.api.JobContext;
import com.astral.job.api.JobResult;
import com.astral.plugin.api.PluginRegistry;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EmptyTagSongCleanupHandlerTest {
    private static JobContext context(JobContext.Control control) {
        return new JobContext(1L, 2L, 1, Instant.now().plusSeconds(60), Map.of(), Map.of(), false, control);
    }

    @Test
    void returnsAlreadyDoneWhenPluginDisabled() {
        RecommendStore store = mock(RecommendStore.class);
        PluginRegistry plugins = mock(PluginRegistry.class);
        JobContext.Control control = mock(JobContext.Control.class);
        when(plugins.isEnabled("qt")).thenReturn(false);

        EmptyTagSongCleanupHandler handler = new EmptyTagSongCleanupHandler(store, plugins);
        JobResult result = handler.execute(context(control));

        assertEquals(JobResult.Outcome.ALREADY_DONE, result.outcome());
        assertEquals("PLUGIN_DISABLED", result.reasonCode());
        verify(control).reportStopped(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void yieldsWhenFullBatchWasScannedEvenIfFewerRowsArchived() {
        RecommendStore store = mock(RecommendStore.class);
        PluginRegistry plugins = mock(PluginRegistry.class);
        JobContext.Control control = mock(JobContext.Control.class);
        when(plugins.isEnabled("qt")).thenReturn(true);
        when(store.archiveEmptyTagSongs(EmptyTagSongCleanupHandler.BATCH_SIZE))
                .thenReturn(new RecommendStore.ArchiveBatch(EmptyTagSongCleanupHandler.BATCH_SIZE, 198));
        when(store.emptyTagSongCount()).thenReturn(42L);

        EmptyTagSongCleanupHandler handler = new EmptyTagSongCleanupHandler(store, plugins);
        JobResult result = handler.execute(context(control));

        assertEquals(JobResult.Outcome.YIELD, result.outcome());
        assertEquals("EMPTY_TAG_CLEANUP_CONTINUE", result.reasonCode());
        assertNotNull(result.availableAt());
        assertEquals(200L, result.checkpoint().get("scanned"));
        assertEquals(198L, result.checkpoint().get("archived"));
        assertEquals(42L, result.evidence().get("remaining"));
        verify(control).reportStopped(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void completesWhenPartialBatchWasScanned() {
        RecommendStore store = mock(RecommendStore.class);
        PluginRegistry plugins = mock(PluginRegistry.class);
        JobContext.Control control = mock(JobContext.Control.class);
        when(plugins.isEnabled("qt")).thenReturn(true);
        when(store.archiveEmptyTagSongs(EmptyTagSongCleanupHandler.BATCH_SIZE))
                .thenReturn(new RecommendStore.ArchiveBatch(12, 12));
        when(store.emptyTagSongCount()).thenReturn(0L);

        EmptyTagSongCleanupHandler handler = new EmptyTagSongCleanupHandler(store, plugins);
        JobResult result = handler.execute(context(control));

        assertEquals(JobResult.Outcome.SUCCESS, result.outcome());
        assertEquals("EMPTY_TAG_CLEANUP_COMPLETE", result.reasonCode());
        assertNull(result.availableAt());
        assertEquals(12L, result.checkpoint().get("scanned"));
        assertEquals(12L, result.checkpoint().get("archived"));
        assertEquals(0L, result.evidence().get("remaining"));
        verify(control).reportStopped(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void reconcileReportsUnknownStopUnconfirmedInsteadOfFailingOnLiveTraffic() {
        RecommendStore store = mock(RecommendStore.class);
        PluginRegistry plugins = mock(PluginRegistry.class);
        JobContext.Control control = mock(JobContext.Control.class);
        when(store.emptyTagSongCount()).thenReturn(7L);

        EmptyTagSongCleanupHandler handler = new EmptyTagSongCleanupHandler(store, plugins);
        JobResult result = handler.reconcile(context(control));

        assertEquals(JobResult.Outcome.UNKNOWN, result.outcome());
        assertEquals("EMPTY_TAG_CLEANUP_STOP_UNCONFIRMED", result.reasonCode());
        assertEquals(true, result.evidence().get("resumeRequired"));
        assertEquals(7L, result.evidence().get("remaining"));
    }
}
