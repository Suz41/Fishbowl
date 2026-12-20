package com.fishbowl.app.services;

import com.fishbowl.app.core.RuntimeConfig;
import com.fishbowl.app.diagnostics.SystemResourceSnapshot;
import com.fishbowl.app.process.ProcessResult;
import com.fishbowl.app.storage.StorageOperationResult;

import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unit test suite verifying Kotlin core models, service lifecycle results,
 * health monitoring assessments, and rejection rollback mechanics for Jellyfin.
 */
public class ServiceLifecycleContractsTest {

    @Test
    public void testRuntimeConfigDefaults() {
        RuntimeConfig config = new RuntimeConfig("1.4.11-beta.1", 101418, true, 8096, 3, 3000);
        Assert.assertEquals("1.4.11-beta.1", config.getAppVersionName());
        Assert.assertEquals(101418, config.getAppVersionCode());
        Assert.assertTrue(config.isArm64Supported());
        Assert.assertEquals(8096, config.getDefaultJellyfinPort());
    }

    @Test
    public void testServiceLifecycleResultSealedHierarchy() {
        ServiceLifecycleResult.Success success = new ServiceLifecycleResult.Success("jellyfin", "Started successfully");
        Assert.assertEquals("jellyfin", success.getServiceId());
        Assert.assertEquals("Started successfully", success.getMessage());

        ServiceLifecycleResult.Failure failure = new ServiceLifecycleResult.Failure("jellyfin", "Port occupied", null);
        Assert.assertEquals("jellyfin", failure.getServiceId());
        Assert.assertEquals("Port occupied", failure.getReason());

        ServiceLifecycleResult.Skipped skipped = new ServiceLifecycleResult.Skipped("jellyfin", "Already running");
        Assert.assertEquals("jellyfin", skipped.getServiceId());
        Assert.assertEquals("Already running", skipped.getReason());
    }

    @Test
    public void testServiceLifecycleCallbackIntegration() {
        AtomicReference<ServiceLifecycleResult> ref = new AtomicReference<>();
        java.util.function.Consumer<ServiceLifecycleResult> callback = ref::set;

        ServiceLifecycleResult res = new ServiceLifecycleResult.Success("jellyfin", "Operational");
        callback.accept(res);

        Assert.assertNotNull(ref.get());
        Assert.assertTrue(ref.get() instanceof ServiceLifecycleResult.Success);
        Assert.assertEquals("jellyfin", ref.get().getServiceId());
    }

    @Test
    public void testServiceHealthSnapshotAndStates() {
        ServiceHealthSnapshot snapshot = new ServiceHealthSnapshot(
                "jellyfin",
                ServiceHealthState.READY,
                true,
                true,
                42L,
                200,
                null,
                System.currentTimeMillis()
        );

        Assert.assertEquals("jellyfin", snapshot.getServiceId());
        Assert.assertEquals(ServiceHealthState.READY, snapshot.getState());
        Assert.assertTrue(snapshot.isPortListening());
        Assert.assertTrue(snapshot.isApiResponding());
        Assert.assertEquals(42L, snapshot.getLatencyMs());
        Assert.assertEquals(200, snapshot.getHttpStatusCode());
    }

    @Test
    public void testProcessResult() {
        ProcessResult successResult = new ProcessResult(0, "OK", "", 120L);
        Assert.assertTrue(successResult.isSuccessful());
        Assert.assertEquals(0, successResult.getExitCode());
        Assert.assertEquals("OK", successResult.getStdout());

        ProcessResult failureResult = new ProcessResult(1, "", "Command not found", 45L);
        Assert.assertFalse(failureResult.isSuccessful());
        Assert.assertEquals(1, failureResult.getExitCode());
    }

    @Test
    public void testStorageOperationResult() {
        StorageOperationResult.Success opSuccess = new StorageOperationResult.Success("/path/to/backup.zip", 1024L, "sha256abc");
        Assert.assertEquals("/path/to/backup.zip", opSuccess.getPath());
        Assert.assertEquals(1024L, opSuccess.getBytesTransferred());
        Assert.assertEquals("sha256abc", opSuccess.getChecksumSha256());

        StorageOperationResult.Failure opFailure = new StorageOperationResult.Failure("/path/to/backup.zip", "Disk full", null);
        Assert.assertEquals("Disk full", opFailure.getError());
    }

    @Test
    public void testSystemResourceSnapshotCalculations() {
        SystemResourceSnapshot snap = new SystemResourceSnapshot(
                30000000000L,
                64000000000L,
                1,
                0,
                System.currentTimeMillis()
        );

        Assert.assertEquals(1, snap.getActiveServicesCount());
        Assert.assertFalse(snap.isStorageLow());
        Assert.assertTrue(snap.getStorageFreeMb() > 20000);
    }

    @Test
    public void testServiceReadinessStatusCodes() {
        ServiceHealthMonitor monitor = new ServiceHealthMonitor(1000);

        Assert.assertTrue("Jellyfin 200 is ready", monitor.isReadyStatusCode("jellyfin", 200));
        Assert.assertFalse("Jellyfin 401 is not ready", monitor.isReadyStatusCode("jellyfin", 401));
        Assert.assertFalse("Jellyfin 409 is not ready", monitor.isReadyStatusCode("jellyfin", 409));
        Assert.assertFalse("Jellyfin 500 is not ready", monitor.isReadyStatusCode("jellyfin", 500));
    }

    @Test
    public void testServiceHealthAssessmentGranularity() {
        ServiceHealthMonitor monitor = new ServiceHealthMonitor(1000);

        ServiceHealthSnapshot stoppedSnap = monitor.assessHealth("jellyfin", 59198, null, null, false);
        Assert.assertEquals(ServiceHealthState.STOPPED, stoppedSnap.getState());
        Assert.assertFalse(stoppedSnap.isPortListening());

        ServiceHealthSnapshot runningSnap = monitor.assessHealth("jellyfin", 59198, null, null, true);
        Assert.assertEquals(ServiceHealthState.PROCESS_RUNNING, runningSnap.getState());
        Assert.assertFalse(runningSnap.isPortListening());
    }

    @Test
    public void testLifecycleExecutorRejectionRollbackBehavior() {
        AtomicReference<ServiceLifecycleResult> resultRef = new AtomicReference<>();
        java.util.function.Consumer<ServiceLifecycleResult> callback = resultRef::set;

        ThreadPoolExecutor saturatedExecutor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.AbortPolicy()
        );

        CountDownLatch latch = new CountDownLatch(1);
        try {
            saturatedExecutor.execute(() -> {
                try { latch.await(); } catch (InterruptedException ignored) {}
            });
            saturatedExecutor.execute(() -> {});

            try {
                saturatedExecutor.execute(() -> {});
                Assert.fail("Expected RejectedExecutionException under saturated executor");
            } catch (RejectedExecutionException rex) {
                ServiceLifecycleResult failure = new ServiceLifecycleResult.Failure(
                        "jellyfin",
                        "RESOURCE_EXHAUSTED: Lifecycle executor rejected task under high load",
                        rex
                );
                callback.accept(failure);
            }

            Assert.assertNotNull(resultRef.get());
            Assert.assertTrue(resultRef.get() instanceof ServiceLifecycleResult.Failure);
            ServiceLifecycleResult.Failure fail = (ServiceLifecycleResult.Failure) resultRef.get();
            Assert.assertEquals("jellyfin", fail.getServiceId());
            Assert.assertTrue(fail.getReason().contains("RESOURCE_EXHAUSTED"));
            Assert.assertTrue(fail.getCause() instanceof RejectedExecutionException);
        } finally {
            latch.countDown();
            saturatedExecutor.shutdownNow();
        }
    }

    @Test
    public void testDegradedAndFailedHealthStates() {
        ServiceHealthSnapshot degradedSnapshot = new ServiceHealthSnapshot(
                "jellyfin",
                ServiceHealthState.DEGRADED,
                true,
                true,
                150L,
                500,
                "Internal Server Error",
                System.currentTimeMillis()
        );
        Assert.assertEquals(ServiceHealthState.DEGRADED, degradedSnapshot.getState());
        Assert.assertEquals(500, degradedSnapshot.getHttpStatusCode());

        ServiceHealthSnapshot failedSnapshot = new ServiceHealthSnapshot(
                "jellyfin",
                ServiceHealthState.FAILED,
                false,
                false,
                -1L,
                -1,
                "Process crashed unexpectedly with exit code 139",
                System.currentTimeMillis()
        );
        Assert.assertEquals(ServiceHealthState.FAILED, failedSnapshot.getState());
        Assert.assertFalse(failedSnapshot.isPortListening());
    }
}
