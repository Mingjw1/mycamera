package com.mingjw.camera.core.combo

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat

/**
 * Whether the device's H.264 encoder accepts a size. Camera output sizes are not encoder sizes:
 * a HAL may advertise 3264x2448 for MediaRecorder while prepare() rejects it.
 */
object EncoderSupport {
    private val avcCapabilities: MediaCodecInfo.VideoCapabilities? by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .firstOrNull { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } }
            ?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
    }

    /** A Dolby Vision encoder that offers Profile 8 (dvhe.st) — what MediaRecorder.VideoEncoder.DOLBY_VISION needs. */
    val hasDolbyVisionEncoder: Boolean by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { t ->
                t.equals(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION, ignoreCase = true) &&
                    info.getCapabilitiesForType(t).profileLevels.any {
                        it.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt
                    }
            }
        }
    }

    /** True when no encoder information is available, so callers never filter everything out. */
    fun isAvcSizeSupported(size: Dim): Boolean {
        val caps = avcCapabilities ?: return true
        return caps.isSizeSupported(size.width, size.height)
    }
}
