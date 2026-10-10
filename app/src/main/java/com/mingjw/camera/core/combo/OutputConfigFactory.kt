package com.mingjw.camera.core.combo

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.media.MediaCodec
import android.media.MediaRecorder
import android.view.Surface
import android.view.SurfaceHolder

/** Single source of truth for turning a StreamSpec into an OutputConfiguration. */
object OutputConfigFactory {

    /** Surface-less config, valid for CameraDeviceSetup.isSessionConfigurationSupported. */
    fun surfaceless(spec: StreamSpec, dynamicRangeProfile: Long): OutputConfiguration {
        val size = spec.size.toSize()
        val cfg = when (spec.consumer) {
            ConsumerType.SURFACE_TEXTURE -> OutputConfiguration(size, SurfaceTexture::class.java)
            ConsumerType.SURFACE_VIEW -> OutputConfiguration(size, SurfaceHolder::class.java)
            ConsumerType.MEDIA_RECORDER -> OutputConfiguration(size, MediaRecorder::class.java)
            ConsumerType.MEDIA_CODEC -> OutputConfiguration(size, MediaCodec::class.java)
            ConsumerType.IMAGE_READER -> OutputConfiguration(spec.format, size)
        }
        return decorate(cfg, spec, dynamicRangeProfile)
    }

    /** Real config for createCaptureSession. */
    fun withSurface(spec: StreamSpec, surface: Surface, dynamicRangeProfile: Long): OutputConfiguration =
        decorate(OutputConfiguration(surface), spec, dynamicRangeProfile)

    private fun decorate(cfg: OutputConfiguration, spec: StreamSpec, dynamicRangeProfile: Long): OutputConfiguration {
        cfg.dynamicRangeProfile = if (spec.hlg10) dynamicRangeProfile else DynamicRangeProfiles.STANDARD // == FeatureCombo.streamProfile
        if (spec.streamUseCase != Formats.STREAM_USE_CASE_DEFAULT) cfg.streamUseCase = spec.streamUseCase
        return cfg
    }

    fun templateFor(combo: FeatureCombo): Int =
        if (combo.hasVideoStream()) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW

    /** The two session parameters ITS passes to is_stream_combination_supported. */
    fun applySessionParams(builder: CaptureRequest.Builder, combo: FeatureCombo) {
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, combo.fpsRange.toRange())
        builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, combo.stabilizationMode)
    }
}
