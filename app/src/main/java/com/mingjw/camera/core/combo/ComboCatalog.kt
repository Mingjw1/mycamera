package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MandatoryStreamCombination
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size

fun Size.toDim() = Dim(width, height)
fun Dim.toSize() = Size(width, height)
fun Range<Int>.toFpsRange() = FpsRange(lower, upper)
fun FpsRange.toRange(): Range<Int> = Range(lower, upper)

/** Everything the selector UI may offer for one camera, all read from the HAL. */
data class Catalog(
    val shapes: List<ComboShape>,
    val fpsRanges: List<FpsRange>,
    val dynamicRangeProfiles: List<Long>,
    val stabilizationModes: List<Int>,
    val streamUseCases: List<Long>,
    val deviceSetupSupported: Boolean,
    /** MediaRecorder output sizes the device's H.264 encoder accepts, largest first (VIDEO-mode recording stream). */
    val recorderSizes: List<Dim> = emptyList(),
    /** Entries of [fpsRanges] that only a vendor tag advertises (see VendorFps). */
    val vendorFpsRanges: Set<FpsRange> = emptySet()
)

object ComboCatalog {
    private const val TAG = "ComboCatalog"

    fun query(cameraManager: CameraManager, cameraId: String): Catalog {
        val chars = cameraManager.getCameraCharacteristics(cameraId)

        val raw = mutableListOf<RawCombo>()
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS), CatalogSource.MANDATORY)
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_TEN_BIT_OUTPUT_STREAM_COMBINATIONS), CatalogSource.TEN_BIT)
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_PREVIEW_STABILIZATION_OUTPUT_STREAM_COMBINATIONS), CatalogSource.PREVIEW_STABILIZATION)

        // Ultra HDR: Android CDD mandates that devices supporting JPEG_R must support
        // substituting the JPEG stream with JPEG_R in mandatory stream combinations.
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegRSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            map?.getOutputSizes(ImageFormat.JPEG_R)?.map { it.toDim() }?.sortedByDescending { it.area }
        } else null

        if (!jpegRSizes.isNullOrEmpty()) {
            val ultraHdrCombos = raw.filter { combo ->
                combo.streams.any { it.format == ImageFormat.JPEG }
            }.map { combo ->
                RawCombo(
                    streams = combo.streams.map { s ->
                        if (s.format == ImageFormat.JPEG) {
                            ShapeStream(ImageFormat.JPEG_R, jpegRSizes, is10BitCapable = false)
                        } else {
                            s
                        }
                    },
                    hasInput = combo.hasInput,
                    source = CatalogSource.ULTRA_HDR
                )
            }
            raw += ultraHdrCombos
        }

        val shapes = ComboCatalogMerge.merge(raw)
        Log.d(TAG, "camera $cameraId: ${raw.size} mandatory combos → ${shapes.size} shapes: ${shapes.map { it.signature }}")

        // ITS lists 30/60-capped ranges first (_FPS_30_60); keep that order, then everything else by upper bound.
        // Ranges only the vendor tag lists (Moto [60, 60]) are offered too and marked as such.
        val standardFps = VendorFps.standardRanges(chars)
        val vendorFps = VendorFps.extraRanges(standardFps, VendorFps.vendorRanges(chars))
        if (vendorFps.isNotEmpty()) Log.d(TAG, "camera $cameraId: vendor-only fps ranges $vendorFps")
        val fpsRanges = (standardFps + vendorFps)
            .sortedWith(compareBy({ if (it.upper == 30 || it.upper == 60) 0 else 1 }, { it.upper }, { it.lower }))

        val profiles = mutableListOf(DynamicRangeProfiles.STANDARD)
        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles
            ?.filter { it != DynamicRangeProfiles.STANDARD }?.sorted()?.let { profiles += it }

        val stab = mutableListOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.filter { it != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF }?.sorted()?.let { stab += it }

        val useCases = chars.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)?.toList()
            ?.ifEmpty { null } ?: listOf(Formats.STREAM_USE_CASE_DEFAULT)

        val recorderSizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(MediaRecorder::class.java).orEmpty()
            .map { it.toDim() }
            .filter { EncoderSupport.isAvcSizeSupported(it) }
            .sortedByDescending { it.area }

        val setupSupported = try {
            cameraManager.isCameraDeviceSetupSupported(cameraId)
        } catch (e: Exception) {
            Log.w(TAG, "isCameraDeviceSetupSupported failed", e); false
        }

        return Catalog(shapes, fpsRanges, profiles, stab, useCases, setupSupported, recorderSizes, vendorFps.toSet())
    }

    private fun flatten(combos: Array<MandatoryStreamCombination>?, source: CatalogSource): List<RawCombo> =
        combos.orEmpty().map { combo ->
            val infos = combo.streamsInformation
            RawCombo(
                streams = infos.map { info ->
                    ShapeStream(info.format, info.availableSizes.map { it.toDim() }, info.is10BitCapable)
                },
                hasInput = combo.isReprocessable || infos.any { it.isInput },
                source = source
            )
        }
}
