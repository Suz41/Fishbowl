package com.fishbowl.app.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase C resource-aware, generation-bound scheduler for non-critical post-readiness tasks.
 * Ensures deferred work never runs during startup critical path, never duplicates on rapid
 * start/stop cycles, cancels immediately on stop, and defers expensive tasks under playback
 * or resource pressure.
 */
public final class DeferredStartupScheduler {
    public interface Gate {
        boolean isStillActive(int generation);
        boolean shouldDeferHeavyWork();
    }

    public interface CompletionCallback {
        void onBatchStarted(int generation, long nowNano);
        void onBatchCompleted(int generation, long nowNano);
    }

    public static final class Task {
        public final String name;
        public final long delayMs;
        public final boolean heavy;
        public final Runnable action;

        public Task(String name, long delayMs, boolean heavy, Runnable action) {
            this.name = name;
            this.delayMs = Math.max(0L, delayMs);
            this.heavy = heavy;
            this.action = action;
        }
    }

    private static final long HEAVY_DEFER_RETRY_MS = 10_000L;
    private static final int MAX_HEAVY_DEFERS = 6;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "FishbowlDeferredStartup");
        t.setDaemon(true);
        return t;
    });
    private final List<ScheduledFuture<?>> pending = new ArrayList<>();
    private final AtomicInteger activeBatchGen = new AtomicInteger(-1);
    private final AtomicInteger remaining = new AtomicInteger(0);
    private final AtomicInteger startedNotified = new AtomicInteger(-1);

    public synchronized void scheduleBatch(final int generation,
                                           final List<Task> tasks,
                                           final Gate gate,
                                           final CompletionCallback callback) {
        cancelAll();
        if (tasks == null || tasks.isEmpty()) return;
        activeBatchGen.set(generation);
        remaining.set(tasks.size());
        startedNotified.set(-1);
        for (final Task task : tasks) {
            scheduleTask(generation, task, gate, callback, 0);
        }
    }

    private synchronized void scheduleTask(final int generation,
                                           final Task task,
                                           final Gate gate,
                                           final CompletionCallback callback,
                                           final int deferCount) {
        if (activeBatchGen.get() != generation) return;
        long delay = deferCount == 0 ? task.delayMs : HEAVY_DEFER_RETRY_MS;
        ScheduledFuture<?> future = executor.schedule(() -> {
            if (activeBatchGen.get() != generation || (gate != null && !gate.isStillActive(generation))) {
                return;
            }
            if (task.heavy && gate != null && gate.shouldDeferHeavyWork() && deferCount < MAX_HEAVY_DEFERS) {
                scheduleTask(generation, task, gate, callback, deferCount + 1);
                return;
            }
            if (callback != null && startedNotified.compareAndSet(-1, generation)) {
                callback.onBatchStarted(generation, System.nanoTime());
            }
            try {
                if (activeBatchGen.get() == generation && (gate == null || gate.isStillActive(generation))) {
                    task.action.run();
                }
            } catch (Throwable ignored) {
                // Deferred maintenance must never crash the server host.
            } finally {
                if (activeBatchGen.get() == generation && remaining.decrementAndGet() <= 0 && callback != null) {
                    callback.onBatchCompleted(generation, System.nanoTime());
                }
            }
        }, delay, TimeUnit.MILLISECONDS);
        pending.add(future);
    }

    public synchronized void cancelAll() {
        activeBatchGen.set(-1);
        remaining.set(0);
        for (ScheduledFuture<?> f : pending) {
            if (f != null && !f.isDone()) {
                f.cancel(false);
            }
        }
        pending.clear();
    }

    public synchronized int pendingCount() {
        int alive = 0;
        for (ScheduledFuture<?> f : pending) {
            if (f != null && !f.isDone() && !f.isCancelled()) alive++;
        }
        return alive;
    }

    public void shutdown() {
        cancelAll();
        executor.shutdownNow();
    }
}
