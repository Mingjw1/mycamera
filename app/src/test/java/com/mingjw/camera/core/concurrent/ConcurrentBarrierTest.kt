package com.mingjw.camera.core.concurrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConcurrentBarrierTest {

    private fun startedBarrier() = ConcurrentBarrier().apply { onOpenRequested() }

    @Test
    fun singleOpenedCameraNeverEntersConfigPhaseEvenWithBothSurfacesReady() {
        val barrier = startedBarrier()
        assertEquals(ConcurrentState.OPENING_BOTH, barrier.state)

        barrier.updateSurfaceReady(DualCameraRole.PRIMARY, true)
        barrier.updateSurfaceReady(DualCameraRole.SECONDARY, true)
        assertFalse(barrier.tryEnterConfigPhase())

        assertEquals(1, barrier.onDeviceOpened(DualCameraRole.PRIMARY))
        assertFalse("single opened camera must never configure a session", barrier.tryEnterConfigPhase())
        assertFalse(barrier.isSessionsDispatched)
        assertEquals(ConcurrentState.OPENING_BOTH, barrier.state)
    }

    @Test
    fun bothOpenedButSingleSurfaceReadyStaysAtOpenBarrier() {
        val barrier = startedBarrier()
        assertEquals(1, barrier.onDeviceOpened(DualCameraRole.PRIMARY))
        assertEquals(2, barrier.onDeviceOpened(DualCameraRole.SECONDARY))
        assertEquals(ConcurrentState.BOTH_DEVICES_OPENED, barrier.state)

        barrier.updateSurfaceReady(DualCameraRole.PRIMARY, true)
        assertFalse(barrier.tryEnterConfigPhase())
        assertEquals(ConcurrentState.BOTH_DEVICES_OPENED, barrier.state)

        barrier.updateSurfaceReady(DualCameraRole.SECONDARY, true)
        assertTrue(barrier.tryEnterConfigPhase())
        assertEquals(ConcurrentState.CONFIGURING_SESSIONS, barrier.state)
    }

    @Test
    fun surfacesReadyBeforeOpenTriggersExactlyOnceOnSecondOnOpened() {
        val barrier = startedBarrier()
        barrier.updateSurfaceReady(DualCameraRole.PRIMARY, true)
        barrier.updateSurfaceReady(DualCameraRole.SECONDARY, true)

        assertEquals(1, barrier.onDeviceOpened(DualCameraRole.SECONDARY))
        assertFalse(barrier.tryEnterConfigPhase())

        assertEquals(2, barrier.onDeviceOpened(DualCameraRole.PRIMARY))
        assertTrue(barrier.tryEnterConfigPhase())
        assertTrue(barrier.isSessionsDispatched)
        assertFalse("sessions must be dispatched at most once", barrier.tryEnterConfigPhase())
    }

    @Test
    fun duplicateOpenedCallbacksForSameRoleNeverCountAsTwoCameras() {
        val barrier = startedBarrier()
        barrier.updateSurfaceReady(DualCameraRole.PRIMARY, true)
        barrier.updateSurfaceReady(DualCameraRole.SECONDARY, true)

        assertEquals(1, barrier.onDeviceOpened(DualCameraRole.PRIMARY))
        assertEquals(1, barrier.onDeviceOpened(DualCameraRole.PRIMARY))
        assertEquals(1, barrier.openedCount)
        assertFalse(barrier.tryEnterConfigPhase())
    }

    @Test
    fun failureAbortsConfigPhaseAndPreventsDispatch() {
        val barrier = startedBarrier()
        barrier.updateSurfaceReady(DualCameraRole.PRIMARY, true)
        barrier.updateSurfaceReady(DualCameraRole.SECONDARY, true)
        barrier.onDeviceOpened(DualCameraRole.PRIMARY)
        barrier.onDeviceOpened(DualCameraRole.SECONDARY)

        barrier.onFailure(DualCameraRole.SECONDARY)
        assertTrue(barrier.isFailed)
        assertFalse(barrier.tryEnterConfigPhase())
        assertFalse(barrier.isSessionsDispatched)
    }

    @Test
    fun stateFollowsPreviewingAndClosedTransitions() {
        val barrier = startedBarrier()
        barrier.onPreviewStarted()
        assertEquals(ConcurrentState.OPENING_BOTH, barrier.state)

        barrier.onDeviceOpened(DualCameraRole.PRIMARY)
        barrier.onDeviceOpened(DualCameraRole.SECONDARY)
        barrier.updateSurfaceReady(DualCameraRole.PRIMARY, true)
        barrier.updateSurfaceReady(DualCameraRole.SECONDARY, true)
        assertTrue(barrier.tryEnterConfigPhase())

        barrier.onPreviewStarted()
        assertEquals(ConcurrentState.PREVIEWING, barrier.state)

        barrier.markClosed()
        assertEquals(ConcurrentState.CLOSED, barrier.state)
        assertFalse(barrier.tryEnterConfigPhase())
    }
}
