package com.astral.job.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class JobDeliveryRuntimeTest {
    @Test
    void notifyTransportCannotBlockDependencyEvenWithBatchOne() throws Exception {
        JobDeliveryService delivery = mock(JobDeliveryService.class);
        CountDownLatch notifyStarted = new CountDownLatch(1);
        CountDownLatch releaseNotify = new CountDownLatch(1);
        CountDownLatch dependencyDone = new CountDownLatch(1);
        doAnswer(invocation -> {
                    if ("NOTIFY".equals(invocation.getArgument(1))) {
                        notifyStarted.countDown();
                        assertTrue(releaseNotify.await(5, TimeUnit.SECONDS));
                    } else dependencyDone.countDown();
                    return 1;
                })
                .when(delivery)
                .deliverDue(anyString(), anyString(), eq(1));
        JobDeliveryRuntime runtime =
                new JobDeliveryRuntime(delivery, settings(true, 1, 1), mock(JobAlertService.class));
        runtime.onApplicationEvent(null);
        try {
            assertTrue(notifyStarted.await(3, TimeUnit.SECONDS));
            assertTrue(dependencyDone.await(3, TimeUnit.SECONDS));
        } finally {
            releaseNotify.countDown();
            runtime.destroy();
        }
    }

    @Test
    void maximumConfiguredBatchIsClampedAndUsesAllIndependentWorkers() throws Exception {
        JobDeliveryService delivery = mock(JobDeliveryService.class);
        CountDownLatch planned = new CountDownLatch(1);
        CountDownLatch workers = new CountDownLatch(6);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger notifications = new AtomicInteger();
        AtomicInteger dependencies = new AtomicInteger();
        doAnswer(invocation -> {
                    planned.countDown();
                    return 0;
                })
                .when(delivery)
                .expandDue(anyString(), eq(100));
        doAnswer(invocation -> {
                    if ("NOTIFY".equals(invocation.getArgument(1))) notifications.incrementAndGet();
                    else dependencies.incrementAndGet();
                    workers.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    return 1;
                })
                .when(delivery)
                .deliverDue(anyString(), anyString(), eq(1));
        JobDeliveryRuntime runtime =
                new JobDeliveryRuntime(delivery, settings(true, 1000, 60), mock(JobAlertService.class));
        runtime.onApplicationEvent(null);
        runtime.onApplicationEvent(null);
        try {
            assertTrue(planned.await(3, TimeUnit.SECONDS));
            assertTrue(workers.await(3, TimeUnit.SECONDS));
            assertEquals(4, notifications.get());
            assertEquals(2, dependencies.get());
        } finally {
            release.countDown();
            runtime.destroy();
        }
        runtime.onApplicationEvent(null);
        verify(delivery).expandDue(anyString(), eq(100));
    }

    @Test
    void batchOneAdmitsOnlyOneDeliveryPerScan() throws Exception {
        JobDeliveryService delivery = mock(JobDeliveryService.class);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch extra = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
                    if (calls.incrementAndGet() == 1) first.countDown();
                    else extra.countDown();
                    return 1;
                })
                .when(delivery)
                .deliverDue(anyString(), anyString(), eq(1));
        JobDeliveryRuntime runtime =
                new JobDeliveryRuntime(delivery, settings(true, 1, 60), mock(JobAlertService.class));
        runtime.onApplicationEvent(null);
        try {
            assertTrue(first.await(3, TimeUnit.SECONDS));
            assertFalse(extra.await(250, TimeUnit.MILLISECONDS));
        } finally {
            runtime.destroy();
        }
        assertEquals(1, calls.get());
    }

    @Test
    void pausedDispatchStillCompensatesAndAggregatesAfterRecoveryFailure() throws Exception {
        JobDeliveryService delivery = mock(JobDeliveryService.class);
        CountDownLatch compensated = new CountDownLatch(1);
        CountDownLatch aggregated = new CountDownLatch(1);
        doThrow(new IllegalStateException("recovery fixture")).when(delivery).recoverExpired(anyInt());
        doAnswer(invocation -> {
                    compensated.countDown();
                    return 1;
                })
                .when(delivery)
                .settlePendingQuota(anyInt());
        doAnswer(invocation -> {
                    aggregated.countDown();
                    return 1;
                })
                .when(delivery)
                .aggregateDue(anyInt());
        JobAlertService alerts = mock(JobAlertService.class);
        CountDownLatch alertClosed = new CountDownLatch(1);
        doAnswer(invocation -> {
                    alertClosed.countDown();
                    return 1;
                })
                .when(alerts)
                .closeDue(100);
        JobDeliveryRuntime runtime = new JobDeliveryRuntime(delivery, settings(false, 100, 60), alerts);
        runtime.onApplicationEvent(null);
        try {
            assertTrue(alertClosed.await(3, TimeUnit.SECONDS));
            assertTrue(compensated.await(3, TimeUnit.SECONDS));
            assertTrue(aggregated.await(3, TimeUnit.SECONDS));
        } finally {
            runtime.destroy();
        }
        verify(delivery, never()).expandDue(anyString(), anyInt());
        verify(delivery, never()).deliverDue(anyString(), anyString(), anyInt());
    }

    private JobSettingsService settings(boolean enabled, int batch, int interval) {
        JobSettingsService settings = mock(JobSettingsService.class);
        Map<String, Object> engine = new LinkedHashMap<>(
                JobPolicyRules.object(JobPolicyRules.defaults().get("engine")));
        engine.put("dispatcherEnabled", enabled);
        engine.put("scanBatch", batch);
        engine.put("scanSeconds", interval);
        engine.put("maintenanceSeconds", 60);
        when(settings.current())
                .thenReturn(new JobSettingsService.Settings(
                        1, JobPolicyRules.merge(JobPolicyRules.defaults(), Map.of("engine", engine))));
        return settings;
    }
}
