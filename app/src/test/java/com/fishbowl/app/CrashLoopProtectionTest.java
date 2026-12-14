package com.fishbowl.app;

import com.fishbowl.app.model.ManagedService;
import com.fishbowl.app.model.ServiceManifest;
import com.fishbowl.app.model.ServiceState;

import org.junit.Assert;
import org.junit.Test;

/**
 * Regression tests for the companion-service crash loop (issue #58).
 */
public class CrashLoopProtectionTest {

    /** Service with a hand-driven clock. */
    private static class ClockedService extends ManagedService {
        long nowMs = 1_000_000L;

        ClockedService() {
            super(new ServiceManifest("test-service", "Test Service", "test", "1", "", 0, "/", "/",
                    null, "/nonexistent", null, null, null, null, false, 0, 21));
        }

        @Override
        protected long now() {
            return nowMs;
        }

        void crashAfter(long runMs) {
            nowMs += runMs;
            recordCrash();
        }
    }

    private static void assertStopsAfterFifthRestart(ClockedService service, boolean reachesRunning) {
        for (int crash = 1; crash <= ManagedService.MAX_CRASHES + 1; crash++) {
            service.setState(ServiceState.STARTING);
            if (reachesRunning) service.setState(ServiceState.RUNNING);
            service.crashAfter(90_000);

            Assert.assertEquals(crash, service.getCrashCount());
            Assert.assertEquals("Only the crash after the fifth restart halts the service",
                    crash > 5, service.isCrashLooping());
            service.setState(ServiceState.RECOVERING);
        }
    }

    @Test
    public void failedStartsNinetySecondsApartStopRestarting() {
        assertStopsAfterFifthRestart(new ClockedService(), false);
    }

    @Test
    public void shortRunsThatReachRunningStillStopRestarting() {
        assertStopsAfterFifthRestart(new ClockedService(), true);
    }

    @Test
    public void healthyRunResetsTheCounter() {
        ClockedService service = new ClockedService();
        for (int i = 0; i < 4; i++) {
            service.setState(ServiceState.STARTING);
            service.crashAfter(90_000);
        }

        service.setState(ServiceState.STARTING);
        service.setState(ServiceState.RUNNING);
        service.crashAfter(ManagedService.HEALTHY_RUN_RESET_MS);

        Assert.assertEquals("Earlier crashes are forgotten", 1, service.getCrashCount());
        Assert.assertFalse(service.isCrashLooping());
    }
}
