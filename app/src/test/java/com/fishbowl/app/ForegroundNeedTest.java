package com.fishbowl.app;

import com.fishbowl.app.model.ManagedService;
import com.fishbowl.app.model.ServiceManifest;
import com.fishbowl.app.model.ServiceState;

import org.junit.Assert;
import org.junit.Test;

/**
 * Companion services were frozen in the background because the foreground service
 * stopped itself while they were still starting.
 */
public class ForegroundNeedTest {

    private static ManagedService service() {
        return new ManagedService(new ServiceManifest("test-service", "Test Service", "test", "1", "", 0,
                "/", "/", null, "/nonexistent", null, null, null, null, false, 0, 21));
    }

    @Test
    public void startingRunningAndRecoveringServicesKeepTheForegroundService() {
        ManagedService service = service();
        for (ServiceState state : new ServiceState[] {ServiceState.STARTING, ServiceState.PROCESS_READY,
                ServiceState.SOCKET_READY, ServiceState.API_READY, ServiceState.RUNNING,
                ServiceState.UNHEALTHY, ServiceState.RECOVERING}) {
            service.setState(state);
            Assert.assertTrue(state.name(), service.needsForegroundService());
        }
    }

    @Test
    public void stoppedAndHaltedServicesReleaseIt() {
        ManagedService service = service();
        for (ServiceState state : new ServiceState[] {ServiceState.STOPPED, ServiceState.FAILED,
                ServiceState.ERROR, ServiceState.NOT_INSTALLED, ServiceState.DISABLED,
                ServiceState.BLOCKED, ServiceState.CRASH_LOOP_PROTECTION}) {
            service.setState(state);
            Assert.assertFalse(state.name(), service.needsForegroundService());
        }
    }
}