package com.mingjw.camera.core.concurrent

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import com.mingjw.camera.core.combo.Dim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DualCameraControllerTest {

    @Test
    fun previewPrefers1080pThen720p() {
        val sizes = listOf(
            Dim(3840, 2160),
            Dim(1920, 1080),
            Dim(1280, 720),
            Dim(640, 480)
        )
        assertEquals(Dim(1920, 1080), PreviewSizePolicy.choosePreviewDim(sizes))

        val without1080p = sizes.filter { it != Dim(1920, 1080) }
        assertEquals(Dim(1280, 720), PreviewSizePolicy.choosePreviewDim(without1080p))
    }

    @Test
    fun previewPicksLargest16By9AtOrBelow1080p() {
        val sizes = listOf(Dim(1440, 1080), Dim(1600, 900), Dim(2560, 1440))
        assertEquals(Dim(1600, 900), PreviewSizePolicy.choosePreviewDim(sizes))
    }

    @Test
    fun previewFallsBackTo4By3AndDefaultsTo1080p() {
        val fourByThree = listOf(Dim(4032, 3024), Dim(1440, 1080), Dim(640, 480))
        assertEquals(Dim(1440, 1080), PreviewSizePolicy.choosePreviewDim(fourByThree))
        assertEquals(Dim(1920, 1080), PreviewSizePolicy.choosePreviewDim(emptyList()))
    }

    @Test
    fun stillPrefersLargestMatchingAspectUnder4kCap() {
        val jpegs = listOf(
            Dim(4032, 3024),
            Dim(7680, 4320),
            Dim(4000, 2250),
            Dim(3840, 2160),
            Dim(1920, 1080)
        )
        assertEquals(Dim(4000, 2250), PreviewSizePolicy.chooseStillDim(jpegs, Dim(1280, 720)))
    }

    @Test
    fun stillRespectsConcurrentWidthCap() {
        val jpegs = listOf(Dim(4000, 2250), Dim(1920, 1080), Dim(1280, 720))
        assertEquals(
            Dim(1920, 1080),
            PreviewSizePolicy.chooseStillDim(
                jpegs,
                Dim(1280, 720),
                PreviewSizePolicy.CONCURRENT_STILL_MAX_WIDTH
            )
        )
    }

    @Test
    fun stillFallsBackToLargestAvailableWhenAspectDoesNotMatch() {
        val jpegs = listOf(Dim(4032, 3024), Dim(1920, 1440))
        assertEquals(Dim(4032, 3024), PreviewSizePolicy.chooseStillDim(jpegs, Dim(1280, 720)))
        assertEquals(Dim(1280, 720), PreviewSizePolicy.chooseStillDim(emptyList(), Dim(1280, 720)))
    }

    @Test
    fun stateErrorsAndAccessReasonsMapWithoutNumericCollision() {
        // CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE == 2,
        // whereas CameraAccessException.CAMERA_DISCONNECTED == 2.
        val stateError = DualCameraError.fromStateError(
            DualCameraRole.PRIMARY,
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
        )
        assertEquals(DualCameraFailureKind.MAX_CAMERAS_IN_USE, stateError.kind)
        assertTrue(stateError.isConcurrencyLimit)
        assertTrue(stateError.friendlyMessage().contains("ERROR_MAX_CAMERAS_IN_USE"))

        val accessError = DualCameraError.fromAccessReason(
            DualCameraRole.SECONDARY,
            CameraAccessException.CAMERA_IN_USE
        )
        assertEquals(DualCameraFailureKind.CAMERA_IN_USE, accessError.kind)
        assertTrue(accessError.isConcurrencyLimit)

        val stateCameraInUse = DualCameraError.fromStateError(
            DualCameraRole.PRIMARY,
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
        )
        assertEquals(DualCameraFailureKind.CAMERA_IN_USE, stateCameraInUse.kind)

        val accessMax = DualCameraError.fromAccessReason(
            DualCameraRole.PRIMARY,
            CameraAccessException.MAX_CAMERAS_IN_USE
        )
        assertEquals(DualCameraFailureKind.MAX_CAMERAS_IN_USE, accessMax.kind)
    }
}
