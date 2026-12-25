package com.mingjw.camera.core.combo

import android.graphics.ImageFormat

/**
 * A synthetic verification combo that is not necessarily present in the HAL mandatory tables:
 * preview + recording + JPEG still + one small YUV analysis stream.
 *
 * Every size still comes from the HAL output lists, so the combo can be handed to
 * CameraDeviceSetup like any mandatory shape. The small YUV stream is deliberate: it models the
 * extra consumer (barcode scanning, scene detection, ...) without asking the HAL for another
 * full-resolution buffer.
 */
object ExtraComboPreset {
    const val SIGNATURE = "priv+priv+jpeg+yuv"

    private const val PREFERRED_STREAM_MAX_AREA = 1920L * 1080L
    private const val SMALL_YUV_MAX_AREA = 640L * 480L

    fun build(
        previewSizes: List<Dim>,
        recorderSizes: List<Dim>,
        jpegSizes: List<Dim>,
        yuvSizes: List<Dim>,
        tenBitCapable: Boolean = false
    ): ComboShape? {
        val preview = preferredMainStreamSizes(previewSizes) ?: return null
        val recording = preferredMainStreamSizes(recorderSizes) ?: return null
        val jpeg = jpegSizes.distinct().sortedWith(dimComparator).ifEmpty { return null }
        val smallYuv = smallAnalysisSizes(yuvSizes).ifEmpty { return null }

        return ComboShape(
            signature = SIGNATURE,
            streams = listOf(
                ShapeStream(ImageFormat.PRIVATE, preview, tenBitCapable),
                ShapeStream(ImageFormat.PRIVATE, recording, tenBitCapable),
                ShapeStream(ImageFormat.JPEG, jpeg, is10BitCapable = false),
                ShapeStream(ImageFormat.YUV_420_888, smallYuv, is10BitCapable = false)
            ),
            sources = setOf(CatalogSource.EXTRA)
        )
    }

    /** Largest size at or below 1080p first, so the selector opens on a practical default. */
    private fun preferredMainStreamSizes(sizes: List<Dim>): List<Dim>? {
        val ordered = sizes.distinct().sortedWith(dimComparator)
        if (ordered.isEmpty()) return null
        val preferred = ordered.firstOrNull { it.area <= PREFERRED_STREAM_MAX_AREA } ?: ordered.last()
        return listOf(preferred) + ordered.filter { it != preferred }
    }

    /** Prefer 640x480 and smaller; if the HAL only lists larger YUV sizes, take the smallest one. */
    private fun smallAnalysisSizes(sizes: List<Dim>): List<Dim> {
        val ordered = sizes.distinct().sortedWith(dimComparator)
        val small = ordered.filter { it.area <= SMALL_YUV_MAX_AREA }
        return small.ifEmpty { ordered.takeLast(1) }
    }
}
