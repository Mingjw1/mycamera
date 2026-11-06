package com.mingjw.camera.core.physical

import android.graphics.Rect
import android.util.Size
import java.util.Locale

/**
 * Representation of an individual physical sub-camera within a logical multi-camera.
 */
data class PhysicalCameraInfo(
    val id: String,
    val facing: Int,
    val focalLengths: List<Float>,
    val apertures: List<Float>,
    val activeArraySize: Rect?,
    val supportedJpegSizes: List<Size>,
    /** YUV_420_888 output sizes; physical still streams use YUV because HALs may route a physical JPEG stream to the logical pipeline. */
    val supportedYuvSizes: List<Size> = emptyList()
) {
    /**
     * Approximate 35mm-equivalent focal length classification or description.
     */
    val lensDescription: String
        get() {
            val focal = focalLengths.firstOrNull() ?: return "Camera #$id"
            return when {
                focal < 3.0f -> "Ultra-Wide (${String.format(Locale.US, "%.1f", focal)}mm)"
                focal <= 6.5f -> "Wide (${String.format(Locale.US, "%.1f", focal)}mm)"
                else -> "Telephoto (${String.format(Locale.US, "%.1f", focal)}mm)"
            }
        }

    val displayName: String
        get() {
            val apertureStr = apertures.firstOrNull()?.let { String.format(Locale.US, " f/%.1f", it) } ?: ""
            return "Physical #$id · $lensDescription$apertureStr"
        }
}

/**
 * Encapsulates the capabilities of a camera, including its physical sub-cameras if logical.
 */
data class LogicalCameraInfo(
    val logicalId: String,
    val isLogicalMultiCamera: Boolean,
    val physicalCameras: List<PhysicalCameraInfo>,
    val supportedJpegSizes: List<Size>
)

/**
 * Capture mode for physical camera testing.
 */
sealed class PhysicalCaptureTarget {
    /** Output to standard logical stream (no setPhysicalCameraId). HAL decides physical sensor. */
    object Logical : PhysicalCaptureTarget() {
        override fun toString(): String = "Logical Stream (HAL Fusion)"
    }

    /** Output to a physical stream bound specifically to [physicalCameraId]. */
    data class SinglePhysical(val physicalCameraId: String) : PhysicalCaptureTarget() {
        override fun toString(): String = "Physical #$physicalCameraId Stream"
    }

    /** Output to all physical streams concurrently in the same session and request. */
    object ConcurrentAll : PhysicalCaptureTarget() {
        override fun toString(): String = "Concurrent All Physical Streams"
    }
}

/**
 * Per-physical lens metadata retrieved from TotalCaptureResult.getPhysicalCameraResults().
 */
data class PhysicalLensMetadata(
    val physicalCameraId: String,
    val exposureTimeNs: Long?,
    val iso: Int?,
    val focalLength: Float?,
    val aperture: Float?
) {
    val formattedExposure: String
        get() {
            val ns = exposureTimeNs ?: return "--"
            if (ns <= 0) return "--"
            val seconds = ns.toDouble() / 1_000_000_000.0
            return if (seconds >= 0.2) {
                String.format(Locale.US, "%.2fs", seconds)
            } else {
                val denom = Math.round(1.0 / seconds)
                "1/${denom}s"
            }
        }

    val formattedSummary: String
        get() {
            val isoStr = iso?.let { "ISO $it" } ?: "ISO --"
            val focalStr = focalLength?.let { String.format(Locale.US, "%.1fmm", it) } ?: "--mm"
            val apStr = aperture?.let { String.format(Locale.US, "f/%.1f", it) } ?: ""
            return "ID $physicalCameraId: $isoStr · $formattedExposure · $focalStr $apStr"
        }
}

/**
 * Image item captured from an ImageReader.
 */
data class CapturedImageItem(
    val cameraId: String,
    val width: Int,
    val height: Int,
    val bytes: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as CapturedImageItem
        return cameraId == other.cameraId && width == other.width && height == other.height && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = cameraId.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

/**
 * Complete report of a still capture event.
 */
data class PhysicalCaptureReport(
    val target: PhysicalCaptureTarget,
    val activePhysicalId: String?,
    val latencyMs: Long,
    val timestampNs: Long,
    val physicalMetadata: Map<String, PhysicalLensMetadata>,
    val images: List<CapturedImageItem>,
    val isSuccess: Boolean,
    val errorMessage: String? = null
)
