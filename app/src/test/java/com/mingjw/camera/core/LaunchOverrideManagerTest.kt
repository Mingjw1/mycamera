package com.mingjw.camera.core

import com.mingjw.camera.CameraMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LaunchOverrideManagerTest {

    @Test
    fun videoValuesMapToVideo() {
        assertEquals(CameraMode.VIDEO, LaunchOverrideManager.parseTargetModeValue("video"))
        assertEquals(CameraMode.VIDEO, LaunchOverrideManager.parseTargetModeValue("VIDEO"))
        assertEquals(CameraMode.VIDEO, LaunchOverrideManager.parseTargetModeValue(" Video "))
        assertEquals(CameraMode.VIDEO, LaunchOverrideManager.parseTargetModeValue("1"))
        assertEquals(CameraMode.VIDEO, LaunchOverrideManager.parseTargetModeValue(1))
        assertEquals(CameraMode.VIDEO, LaunchOverrideManager.parseTargetModeValue(1L))
        assertEquals(CameraMode.VIDEO, LaunchOverrideManager.parseTargetModeValue(true))
    }

    @Test
    fun photoValuesMapToPhoto() {
        assertEquals(CameraMode.PHOTO, LaunchOverrideManager.parseTargetModeValue("photo"))
        assertEquals(CameraMode.PHOTO, LaunchOverrideManager.parseTargetModeValue("PHOTO"))
        assertEquals(CameraMode.PHOTO, LaunchOverrideManager.parseTargetModeValue("0"))
        assertEquals(CameraMode.PHOTO, LaunchOverrideManager.parseTargetModeValue(0))
        assertEquals(CameraMode.PHOTO, LaunchOverrideManager.parseTargetModeValue(false))
    }

    @Test
    fun absentOrUnknownValuesReturnNullSoCallerDefaultsToPhoto() {
        assertNull(LaunchOverrideManager.parseTargetModeValue(null))
        assertNull(LaunchOverrideManager.parseTargetModeValue(""))
        assertNull(LaunchOverrideManager.parseTargetModeValue("camera"))
        assertNull(LaunchOverrideManager.parseTargetModeValue(22))
    }

    @Test
    fun defaultTargetModeIsPhoto() {
        val manager = LaunchOverrideManager()
        assertEquals(CameraMode.PHOTO, manager.targetMode)
        assertEquals(30, manager.videoFps)
    }
}
