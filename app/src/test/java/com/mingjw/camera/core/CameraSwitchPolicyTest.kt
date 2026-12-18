package com.mingjw.camera.core

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.graphics.ImageFormat
import com.mingjw.camera.core.combo.ConsumerType
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.FpsRange
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CameraSwitchPolicyTest {
    private val facingMap = mapOf(
        "0" to CameraCharacteristics.LENS_FACING_BACK,
        "1" to CameraCharacteristics.LENS_FACING_FRONT
    )

    private val savedBack = SelectionPrefs.Saved(
        combo = FeatureCombo(
            cameraId = "0",
            streams = listOf(
                StreamSpec(
                    ImageFormat.PRIVATE,
                    Dim(1920, 1080),
                    StreamRole.PREVIEW,
                    ConsumerType.SURFACE_TEXTURE
                )
            ),
            fpsRange = FpsRange(30, 60),
            stabilizationMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON,
            dynamicRangeProfile = 2L
        ),
        videoSize = Dim(1280, 720)
    )

    @Test
    fun switchesFromBackToFront() {
        assertEquals("1", CameraSwitchPolicy.findNextCameraId("0", listOf("0", "1"), facingMap))
    }

    @Test
    fun switchesFromFrontToBack() {
        assertEquals("0", CameraSwitchPolicy.findNextCameraId("1", listOf("0", "1"), facingMap))
    }

    @Test
    fun cyclesToNextCameraWhenNoOppositeFacingExists() {
        val all = listOf("0", "1", "2", "3")
        val faces = all.associateWith { CameraCharacteristics.LENS_FACING_BACK }
        assertEquals("1", CameraSwitchPolicy.findNextCameraId("0", all, faces))
        assertEquals("0", CameraSwitchPolicy.findNextCameraId("3", all, faces))
    }

    @Test
    fun prefersSavedPreferencesForTargetCamera() {
        val target = savedBack.copy(combo = savedBack.combo.copy(cameraId = "1"))
        assertSame(
            target,
            CameraSwitchPolicy.resolveConfigForSwitch("1", savedBack, target)
        )
    }

    @Test
    fun adaptsCurrentPreferencesWhenTargetHasNoSavedPreferences() {
        val adapted = CameraSwitchPolicy.resolveConfigForSwitch("1", savedBack, null)
        requireNotNull(adapted)
        assertEquals("1", adapted.combo.cameraId)
        assertEquals(savedBack.combo.fpsRange, adapted.combo.fpsRange)
        assertEquals(savedBack.combo.stabilizationMode, adapted.combo.stabilizationMode)
        assertEquals(savedBack.combo.dynamicRangeProfile, adapted.combo.dynamicRangeProfile)
        assertEquals(savedBack.videoSize, adapted.videoSize)
    }

    @Test
    fun quickSettingsEnableHdrOnDisplayStreamsWithoutChangingRawStream() {
        val manager = LaunchOverrideManager()
        manager.applySaved(savedBack.copy(combo = savedBack.combo.copy(
            streams = listOf(
                savedBack.combo.streams.single(),
                StreamSpec(ImageFormat.RAW_SENSOR, Dim(4096, 3072), StreamRole.ANALYSIS, ConsumerType.IMAGE_READER)
            )
        )))

        manager.applyQuickSettings("0", 2L, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)

        assertEquals(true, manager.featureCombo?.streams?.first()?.hlg10)
        assertEquals(false, manager.featureCombo?.streams?.last()?.hlg10)
        assertEquals(2L, manager.hdrProfile)
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, manager.eisMode)
    }
}
