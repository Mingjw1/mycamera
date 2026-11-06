package com.mingjw.camera.core.physical

import android.media.ExifInterface
import java.io.File
import java.util.Locale

/**
 * Per-frame values a stream's capture result must carry so they can be written into its JPEG's EXIF.
 * A sensor that actually exposed the frame always reports these; a result without them means the
 * sensor behind the stream did not produce the frame (e.g. the HAL ignored the physical camera ID
 * and filled the stream from another sensor).
 */
data class CaptureExifInfo(
    val exposureTimeNs: Long,
    val iso: Int,
    val focalLengthMm: Float,
    val aperture: Float?
) {
    sealed class Parsed {
        data class Ok(val info: CaptureExifInfo) : Parsed()
        data class Missing(val keys: List<String>) : Parsed()
    }

    companion object {
        fun parse(exposureTimeNs: Long?, iso: Int?, focalLengthMm: Float?, aperture: Float?): Parsed {
            val missing = buildList {
                if (exposureTimeNs == null || exposureTimeNs <= 0) add("SENSOR_EXPOSURE_TIME")
                if (iso == null || iso <= 0) add("SENSOR_SENSITIVITY")
                if (focalLengthMm == null || focalLengthMm <= 0f) add("LENS_FOCAL_LENGTH")
            }
            if (missing.isNotEmpty()) return Parsed.Missing(missing)
            return Parsed.Ok(CaptureExifInfo(exposureTimeNs!!, iso!!, focalLengthMm!!, aperture?.takeIf { it > 0f }))
        }

        /**
         * Overwrites the exposure EXIF tags of [jpeg] with [info]; [tempDir] holds the scratch file ExifInterface needs.
         * [orientationDegrees] is set for JPEGs the app encoded from YUV, which carry no HAL-written orientation.
         */
        fun applyTo(jpeg: ByteArray, info: CaptureExifInfo, tempDir: File, orientationDegrees: Int? = null): ByteArray {
            val tmp = File.createTempFile("exif_", ".jpg", tempDir)
            try {
                tmp.writeBytes(jpeg)
                ExifInterface(tmp.absolutePath).apply {
                    setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.9f", info.exposureTimeNs / 1_000_000_000.0))
                    setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, info.iso.toString())
                    setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${Math.round(info.focalLengthMm * 1000)}/1000")
                    info.aperture?.let { setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", it)) }
                    orientationDegrees?.let { setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(it).toString()) }
                    saveAttributes()
                }
                return tmp.readBytes()
            } finally {
                tmp.delete()
            }
        }

        private fun exifOrientation(degrees: Int): Int = when ((degrees % 360 + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
    }
}
