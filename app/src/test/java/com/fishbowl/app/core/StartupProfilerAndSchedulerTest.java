package com.fishbowl.app.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class StartupProfilerAndSchedulerTest {

    @Test
    public void computeStatsHandlesEmptySingleOddEvenAndIgnoresInvalidValues() {
        assertNull(StartupProfiler.computeStats(Collections.emptyList()));
        assertNull(StartupProfiler.computeStats(Arrays.asList(null, Double.NaN, -1.0, Double.POSITIVE_INFINITY)));

        StartupProfiler.Stats single = StartupProfiler.computeStats(Collections.singletonList(4.2));
        assertNotNull(single);
        assertEquals(1, single.count);
        assertEquals(4.2, single.min, 0.0001);
        assertEquals(4.2, single.mean, 0.0001);
        assertEquals(4.2, single.median, 0.0001);
        assertEquals(4.2, single.p95, 0.0001);
        assertEquals(4.2, single.max, 0.0001);

        StartupProfiler.Stats odd = StartupProfiler.computeStats(Arrays.asList(10.0, 2.0, 6.0, null, -5.0, 4.0, 8.0));
        assertNotNull(odd);
        assertEquals(5, odd.count);
        assertEquals(2.0, odd.min, 0.0001);
        assertEquals(6.0, odd.mean, 0.0001);
        assertEquals(6.0, odd.median, 0.0001);
        assertEquals(10.0, odd.p95, 0.0001);
        assertEquals(10.0, odd.max, 0.0001);

        StartupProfiler.Stats even = StartupProfiler.computeStats(Arrays.asList(1.0, 2.0, 3.0, 4.0));
        assertNotNull(even);
        assertEquals(4, even.count);
        assertEquals(2.5, even.median, 0.0001);
        assertEquals(4.0, even.p95, 0.0001);
        assertTrue(even.formatLine("HTTP Ready").contains("HTTP Ready (n=4): min 1.00s"));
    }

    @Test
    public void isWarmStartRespectsPriorReadyAndWindow() {
        long sec = 1_000_000_000L;
        assertFalse(StartupProfiler.isWarmStart(false, 0L, 10 * sec, 60 * sec));
        assertTrue(StartupProfiler.isWarmStart(true, 10 * sec, 50 * sec, 60 * sec));
        assertFalse(StartupProfiler.isWarmStart(true, 10 * sec, 80 * sec, 60 * sec));
        assertTrue(StartupProfiler.isWarmStart(true, 0L, 80 * sec, 60 * sec));
    }

    @Test
    public void adaptivePollDelayStartsFastAndBacksOff() {
        assertEquals(100L, StartupProfiler.nextPollDelayMs(false, 500L, 0L));
        assertEquals(180L, StartupProfiler.nextPollDelayMs(false, 5_000L, 0L));
        assertEquals(300L, StartupProfiler.nextPollDelayMs(false, 12_000L, 0L));
        assertEquals(500L, StartupProfiler.nextPollDelayMs(false, 25_000L, 0L));

        assertEquals(80L, StartupProfiler.nextPollDelayMs(true, 1_500L, 200L));
        assertEquals(120L, StartupProfiler.nextPollDelayMs(true, 4_000L, 3_000L));
        assertEquals(220L, StartupProfiler.nextPollDelayMs(true, 12_000L, 10_000L));
        assertEquals(450L, StartupProfiler.nextPollDelayMs(true, 25_000L, 22_000L));
    }

    @Test
    public void schedulerRunsBatchCallbacksAndCancelsOnNewGeneration() throws Exception {
        DeferredStartupScheduler scheduler = new DeferredStartupScheduler();
        try {
            AtomicInteger started = new AtomicInteger(0);
            AtomicInteger completed = new AtomicInteger(0);
            AtomicInteger gen1Runs = new AtomicInteger(0);
            AtomicInteger gen2Runs = new AtomicInteger(0);
            CountDownLatch done = new CountDownLatch(1);

            DeferredStartupScheduler.Gate activeGen1 = new DeferredStartupScheduler.Gate() {
                @Override public boolean isStillActive(int generation) { return generation == 1; }
                @Override public boolean shouldDeferHeavyWork() { return false; }
            };
            DeferredStartupScheduler.CompletionCallback cb = new DeferredStartupScheduler.CompletionCallback() {
                @Override public void onBatchStarted(int generation, long nowNano) { started.incrementAndGet(); }
                @Override public void onBatchCompleted(int generation, long nowNano) {
                    completed.incrementAndGet();
                    done.countDown();
                }
            };

            scheduler.scheduleBatch(1, Collections.singletonList(
                    new DeferredStartupScheduler.Task("slow_gen1", 200L, false, gen1Runs::incrementAndGet)
            ), activeGen1, cb);

            // Supersede immediately with generation 2; generation 1 must be cancelled and never run.
            DeferredStartupScheduler.Gate activeGen2 = new DeferredStartupScheduler.Gate() {
                @Override public boolean isStillActive(int generation) { return generation == 2; }
                @Override public boolean shouldDeferHeavyWork() { return false; }
            };
            List<DeferredStartupScheduler.Task> gen2Tasks = Arrays.asList(
                    new DeferredStartupScheduler.Task("t1", 20L, false, gen2Runs::incrementAndGet),
                    new DeferredStartupScheduler.Task("t2", 40L, true, gen2Runs::incrementAndGet)
            );
            scheduler.scheduleBatch(2, gen2Tasks, activeGen2, cb);

            assertTrue(done.await(3, TimeUnit.SECONDS));
            Thread.sleep(250L);
            assertEquals(0, gen1Runs.get());
            assertEquals(2, gen2Runs.get());
            assertEquals(1, started.get());
            assertEquals(1, completed.get());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    public void schedulerDefersHeavyTaskWhenGateReportsPressure() throws Exception {
        DeferredStartupScheduler scheduler = new DeferredStartupScheduler();
        try {
            AtomicBoolean ranHeavy = new AtomicBoolean(false);
            CountDownLatch lightRan = new CountDownLatch(1);
            DeferredStartupScheduler.Gate busyGate = new DeferredStartupScheduler.Gate() {
                @Override public boolean isStillActive(int generation) { return true; }
                @Override public boolean shouldDeferHeavyWork() { return true; }
            };
            scheduler.scheduleBatch(1, Arrays.asList(
                    new DeferredStartupScheduler.Task("light", 10L, false, lightRan::countDown),
                    new DeferredStartupScheduler.Task("heavy", 10L, true, () -> ranHeavy.set(true))
            ), busyGate, null);

            assertTrue(lightRan.await(2, TimeUnit.SECONDS));
            Thread.sleep(150L);
            // Heavy task must remain deferred (10s retry), NOT executed under pressure.
            assertFalse(ranHeavy.get());
            assertEquals(1, scheduler.pendingCount());

            scheduler.cancelAll();
            assertEquals(0, scheduler.pendingCount());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    public void readinessValidatorsRejectSetupServerAndIncompleteResponses() {
        assertFalse(StartupProfiler.isHealthyBody(null));
        assertFalse(StartupProfiler.isHealthyBody("Degraded"));
        assertFalse(StartupProfiler.isHealthyBody("Jellyfin Server is loading. Please try again shortly."));
        assertFalse(StartupProfiler.isHealthyBody("Not Healthy"));
        assertTrue(StartupProfiler.isHealthyBody("Healthy\n"));

        assertFalse(StartupProfiler.isValidPublicInfoJson("text/html", "<html>jellyfin id version</html>"));
        assertFalse(StartupProfiler.isValidPublicInfoJson("application/json", "{\"ProductName\":\"Jellyfin\"}"));
        assertFalse(StartupProfiler.isValidPublicInfoJson("application/json", "jellyfin \"id\" \"version\""));
        assertTrue(StartupProfiler.isValidPublicInfoJson(
                "application/json; charset=utf-8",
                "{\"LocalAddress\":\"http://127.0.0.1:8096\",\"Version\":\"12.4.0\",\"ProductName\":\"Jellyfin Server\",\"Id\":\"abc\"}"));

        assertFalse(StartupProfiler.isValidUsersPublicJson("text/html", "</html>"));
        assertFalse(StartupProfiler.isValidUsersPublicJson("application/json", "{}"));
        assertFalse(StartupProfiler.isValidUsersPublicJson("application/json", "[garbage]"));
        assertTrue(StartupProfiler.isValidUsersPublicJson("application/json", "[]"));
        assertTrue(StartupProfiler.isValidUsersPublicJson("application/json", "[{\"Name\":\"suz\"}]"));
        assertTrue(StartupProfiler.isValidUsersPublicJson("application/json", "[]"));
    }
}
