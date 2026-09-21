package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata

data class Defaults(val streams: List<StreamSpec>, val stabilizationMode: Int)

/** Produces the ITS-convention defaults for a shape. The UI may override any field afterwards. */
object StreamRoleAssigner {
    fun assignDefaults(shape: ComboShape, hlg10: Boolean, wantStabilization: Boolean): Defaults {
        val formats = shape.streams.map { it.format }
        val consumers = FeatureCombo.defaultConsumers(formats)
        val streams = shape.streams.mapIndexed { i, s ->
            val consumer = consumers[i]
            StreamSpec(
                format = s.format,
                size = s.sizes.first(),
                role = Formats.roleFor(s.format, consumer),
                consumer = consumer,
                streamUseCase = Formats.STREAM_USE_CASE_DEFAULT,
                hlg10 = hlg10 && s.format == ImageFormat.PRIVATE && s.is10BitCapable
            )
        }
        val videoIndex = streams.indexOfFirst { it.role == StreamRole.VIDEO }.let { if (it < 0) 0 else it }
        val stabilization = when {
            !wantStabilization -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            videoIndex == 0 -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
        }
        return Defaults(streams, stabilization)
    }
}
