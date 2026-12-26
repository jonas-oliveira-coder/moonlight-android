package com.limelight;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class StreamKeepAliveStateTest {

    @Test
    public void stopBeforeForegroundedDefersStopToService() {
        StreamKeepAliveService.LifecycleCoordinator coordinator =
                new StreamKeepAliveService.LifecycleCoordinator();

        coordinator.onStartRequested();

        // Stop requested before service reaches startForeground():
        // must NOT call external stopService() (returns false).
        assertFalse(coordinator.onStopRequested());

        // When service finishes promoteToForeground(), it learns a stop was pending (returns true).
        assertTrue(coordinator.onServiceForegrounded());

        // After stopping, subsequent stop requests do nothing.
        coordinator.onServiceDestroyed();
        assertFalse(coordinator.onStopRequested());
    }

    @Test
    public void stopAfterForegroundedStopsImmediately() {
        StreamKeepAliveService.LifecycleCoordinator coordinator =
                new StreamKeepAliveService.LifecycleCoordinator();

        coordinator.onStartRequested();
        assertFalse(coordinator.onServiceForegrounded());

        // Service is already in foreground, so caller can stop it immediately.
        assertTrue(coordinator.onStopRequested());
    }

    @Test
    public void stopWhenNeverStartedIsNoOp() {
        StreamKeepAliveService.LifecycleCoordinator coordinator =
                new StreamKeepAliveService.LifecycleCoordinator();

        assertFalse(coordinator.onStopRequested());
    }

    @Test
    public void newStartRequestClearsPendingStop() {
        StreamKeepAliveService.LifecycleCoordinator coordinator =
                new StreamKeepAliveService.LifecycleCoordinator();

        coordinator.onStartRequested();
        assertFalse(coordinator.onStopRequested());

        // User backgrounds again before the service even finished starting.
        coordinator.onStartRequested();
        assertFalse(coordinator.onServiceForegrounded());
    }
}
