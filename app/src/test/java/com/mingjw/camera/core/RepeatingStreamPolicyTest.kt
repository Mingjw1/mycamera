package com.mingjw.camera.core

import android.graphics.ImageFormat
import com.mingjw.camera.core.combo.ConsumerType
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatingStreamPolicyTest {

    private val previewSpec = StreamSpec(ImageFormat.PRIVATE, Dim(1920, 1080), StreamRole.PREVIEW, ConsumerType.SURFACE_TEXTURE)
    private val offscreenPreviewSpec = StreamSpec(ImageFormat.PRIVATE, Dim(1280, 720), StreamRole.PREVIEW, ConsumerType.SURFACE_TEXTURE)
    private val analysisSpec = StreamSpec(ImageFormat.YUV_420_888, Dim(640, 480), StreamRole.ANALYSIS, ConsumerType.IMAGE_READER)
    private val videoSpec = StreamSpec(ImageFormat.PRIVATE, Dim(1920, 1080), StreamRole.VIDEO, ConsumerType.MEDIA_RECORDER)
    private val stillSpec = StreamSpec(ImageFormat.JPEG, Dim(4096, 3072), StreamRole.STILL, ConsumerType.IMAGE_READER)

    @Test
    fun legacyIdlePreviewOnlyTargetsPreviewSurface() {
        val previewTarget = "surface:preview"
        val otherTargets = listOf("surface:recorder", "surface:snapshot")
        val stillTargets = setOf("surface:snapshot")

        val targets = RepeatingStreamPolicy.selectLegacyRepeatingTargets(
            previewTarget = previewTarget,
            otherTargets = otherTargets,
            isVideo = true,
            stillTargets = stillTargets,
            isRecordingActive = false
        )

        assertEquals(listOf("surface:preview"), targets)
    }

    @Test
    fun legacyActiveRecordingTargetsPreviewAndRecorder() {
        val previewTarget = "surface:preview"
        val otherTargets = listOf("surface:recorder", "surface:snapshot")
        val stillTargets = setOf("surface:snapshot")

        val targets = RepeatingStreamPolicy.selectLegacyRepeatingTargets(
            previewTarget = previewTarget,
            otherTargets = otherTargets,
            isVideo = true,
            stillTargets = stillTargets,
            isRecordingActive = true
        )

        assertEquals(listOf("surface:preview", "surface:recorder"), targets)
    }

    @Test
    fun legacyPhotoModeNeverAddsRecorderEvenIfActiveFlagTrue() {
        val previewTarget = "surface:preview"
        val otherTargets = listOf("surface:jpeg")
        val stillTargets = setOf("surface:jpeg")

        val targets = RepeatingStreamPolicy.selectLegacyRepeatingTargets(
            previewTarget = previewTarget,
            otherTargets = otherTargets,
            isVideo = false,
            stillTargets = stillTargets,
            isRecordingActive = true
        )

        assertEquals(listOf("surface:preview"), targets)
    }

    @Test
    fun legacyRecordingTargetsSelectedCorrectly() {
        val otherTargets = listOf("surface:recorder", "surface:snapshot")
        val stillTargets = setOf("surface:snapshot")

        val recordingTargets = RepeatingStreamPolicy.selectLegacyRecordingTargets(
            otherTargets = otherTargets,
            stillTargets = stillTargets,
            isVideo = true
        )
        assertEquals(listOf("surface:recorder"), recordingTargets)

        val nonVideoRecordingTargets = RepeatingStreamPolicy.selectLegacyRecordingTargets(
            otherTargets = otherTargets,
            stillTargets = stillTargets,
            isVideo = false
        )
        assertTrue(nonVideoRecordingTargets.isEmpty())
    }

    @Test
    fun comboIdlePreviewIncludesPreviewAndAnalysisExcludesVideoAndStill() {
        val streams = listOf(
            previewSpec to "surface:preview",
            analysisSpec to "surface:analysis",
            videoSpec to "surface:video",
            stillSpec to "surface:still"
        )

        val targets = RepeatingStreamPolicy.selectComboRepeatingTargets(
            streams = streams,
            isRecordingActive = false
        )

        assertEquals(listOf("surface:preview", "surface:analysis"), targets)
    }

    @Test
    fun comboActiveRecordingIncludesPreviewAnalysisAndVideoExcludesStill() {
        val streams = listOf(
            previewSpec to "surface:preview",
            analysisSpec to "surface:analysis",
            videoSpec to "surface:video",
            stillSpec to "surface:still"
        )

        val targets = RepeatingStreamPolicy.selectComboRepeatingTargets(
            streams = streams,
            isRecordingActive = true
        )

        assertEquals(listOf("surface:preview", "surface:analysis", "surface:video"), targets)
    }

    @Test
    fun comboRecordingTargetsSelectedCorrectly() {
        val streams = listOf(
            previewSpec to "surface:preview",
            analysisSpec to "surface:analysis",
            videoSpec to "surface:video",
            stillSpec to "surface:still"
        )

        val recTargets = RepeatingStreamPolicy.selectComboRecordingTargets(streams)
        assertEquals(listOf("surface:video"), recTargets)
    }

    @Test
    fun comboMultiplePreviewStreamsIncludedInBothIdleAndActive() {
        val streams = listOf(
            previewSpec to "surface:preview_on_screen",
            offscreenPreviewSpec to "surface:preview_off_screen",
            videoSpec to "surface:video"
        )

        val idleTargets = RepeatingStreamPolicy.selectComboRepeatingTargets(streams, isRecordingActive = false)
        assertEquals(listOf("surface:preview_on_screen", "surface:preview_off_screen"), idleTargets)

        val activeTargets = RepeatingStreamPolicy.selectComboRepeatingTargets(streams, isRecordingActive = true)
        assertEquals(listOf("surface:preview_on_screen", "surface:preview_off_screen", "surface:video"), activeTargets)
    }

    @Test
    fun comboWithoutVideoHasSameTargetsInIdleAndActive() {
        val streams = listOf(
            previewSpec to "surface:preview",
            stillSpec to "surface:still"
        )

        val idleTargets = RepeatingStreamPolicy.selectComboRepeatingTargets(streams, isRecordingActive = false)
        val activeTargets = RepeatingStreamPolicy.selectComboRepeatingTargets(streams, isRecordingActive = true)

        assertEquals(listOf("surface:preview"), idleTargets)
        assertEquals(listOf("surface:preview"), activeTargets)
        assertTrue(RepeatingStreamPolicy.selectComboRecordingTargets(streams).isEmpty())
    }
}
