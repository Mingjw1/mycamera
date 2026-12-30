package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MandatoryStreamCombination
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaCodec
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size

fun Size.toDim() = Dim(width, height)
fun Dim.toSize() = Size(width, height)
fun Range<Int>.toFpsRange() = FpsRange(lower, upper)
fun FpsRange.toRange(): Range<Int> = Range(lower, upper)

data class OutputSizeGroup(val label: String, val sizes: List<Dim>)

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
    val vendorFpsRanges: Set<FpsRange> = emptySet(),
    /** Every reported output format and consumer target, including maximum-resolution streams on API 31+. */
    val outputSizeGroups: List<OutputSizeGroup> = emptyList(),
    /** JPEG sizes available for a recording snapshot stream. */
    val jpegSizes: List<Dim> = emptyList()
)

object ComboCatalog {
    private const val TAG = "ComboCatalog"

    fun query(cameraManager: CameraManager, cameraId: String): Catalog {
        val chars = cameraManager.getCameraCharacteristics(cameraId)

        val formatSizesCache = mutableMapOf<Int, List<Dim>>()
        fun getSizesForFormat(format: Int): List<Dim> = formatSizesCache.getOrPut(format) {
            queryAllOutputSizes(chars, format)
        }

        val raw = mutableListOf<RawCombo>()
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS), CatalogSource.MANDATORY, ::getSizesForFormat)
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_TEN_BIT_OUTPUT_STREAM_COMBINATIONS), CatalogSource.TEN_BIT, ::getSizesForFormat)
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_PREVIEW_STABILIZATION_OUTPUT_STREAM_COMBINATIONS), CatalogSource.PREVIEW_STABILIZATION, ::getSizesForFormat)

        // Ultra HDR: Android CDD mandates that devices supporting JPEG_R must support
        // substituting the JPEG stream with JPEG_R in mandatory stream combinations.
        val jpegRSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            getSizesForFormat(ImageFormat.JPEG_R).ifEmpty { null }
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

        val recorderSizes = queryAllRecorderSizes(chars)
        val mandatoryShapes = ComboCatalogMerge.merge(raw)

        // Verification combo: preview + recording + JPEG + one small YUV analysis stream. It is not
        // guaranteed to be in the mandatory tables, but every size comes from the HAL. The selector
        // still runs it through isSessionConfigurationSupported before opening the camera.
        val extraShape = ExtraComboPreset.build(
            previewSizes = getSizesForFormat(ImageFormat.PRIVATE),
            recorderSizes = recorderSizes,
            jpegSizes = getSizesForFormat(ImageFormat.JPEG),
            yuvSizes = getSizesForFormat(ImageFormat.YUV_420_888),
            tenBitCapable = raw.any { combo ->
                combo.streams.any { it.format == ImageFormat.PRIVATE && it.is10BitCapable }
            }
        )?.takeIf { extra -> mandatoryShapes.none { it.signature == extra.signature } }
        val shapes = if (extraShape != null) mandatoryShapes + extraShape else mandatoryShapes
        Log.d(TAG, "camera $cameraId: ${raw.size} mandatory combos → ${shapes.size} shapes: ${shapes.map { it.signature }}")

        // ITS lists 30/60-capped ranges first (_FPS_30_60); keep that order, then everything else by upper bound.
        // Ranges only the vendor tag lists (Vendor [60, 60]) are offered too and marked as such.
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

        val setupSupported = try {
            cameraManager.isCameraDeviceSetupSupported(cameraId)
        } catch (e: Exception) {
            Log.w(TAG, "isCameraDeviceSetupSupported failed", e); false
        }
        val outputSizeGroups = queryAllOutputSizeGroups(chars)

        return Catalog(
            shapes,
            fpsRanges,
            profiles,
            stab,
            useCases,
            setupSupported,
            recorderSizes,
            vendorFps.toSet(),
            outputSizeGroups,
            getSizesForFormat(ImageFormat.JPEG)
        )
    }

    /**
     * Enumerates format-based streams and common class-based consumers from both camera stream maps.
     * The maximum-resolution map is exposed on API 31+ and must be queried independently.
     */
    fun queryAllOutputSizeGroups(chars: CameraCharacteristics): List<OutputSizeGroup> {
        val maps = mutableListOf<Pair<String, StreamConfigurationMap>>()
        chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.let {
            maps += "standard map" to it
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)?.let {
                maps += "maximum-resolution map" to it
            }
        }

        return maps.flatMap { (source, map) ->
            val formats = try {
                map.outputFormats?.distinct()?.sorted().orEmpty()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read output formats from $source", e)
                emptyList()
            }

            val formatGroups = formats.mapNotNull { format ->
                val formatSizes = queryMapOutputSizes(map, format)
                val surfaceTextureSizes = if (format == ImageFormat.PRIVATE) {
                    queryMapOutputSizes(map, android.graphics.SurfaceTexture::class.java).map { it.toDim() }
                } else {
                    emptyList()
                }
                val sizes = mergeOutputSizes(formatSizes.map { it.toDim() }, surfaceTextureSizes)
                if (sizes.isEmpty()) null else OutputSizeGroup("${formatName(format)} · $source", sizes)
            }

            val consumerGroups = listOf(
                "SurfaceTexture · $source" to queryMapOutputSizes(map, android.graphics.SurfaceTexture::class.java).map { it.toDim() },
                "MediaRecorder · $source" to queryMapOutputSizes(map, MediaRecorder::class.java).map { it.toDim() },
                "MediaCodec · $source" to queryMapOutputSizes(map, MediaCodec::class.java).map { it.toDim() }
            ).mapNotNull { (label, sizes) ->
                val normalized = mergeOutputSizes(sizes)
                if (normalized.isEmpty()) null else OutputSizeGroup(label, normalized)
            }

            formatGroups + consumerGroups
        }
    }

    fun formatOutputSizeGroups(groups: List<OutputSizeGroup>): String =
        groups.joinToString("\n\n") { group ->
            "${group.label} (${group.sizes.size})\n${group.sizes.joinToString(", ")}"
        }

    /**
     * Queries all supported output sizes for a format from SCALER_STREAM_CONFIGURATION_MAP and
     * SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION (API 31+), preserving native orientations
     * (including portrait sizes where width < height).
     */
    fun queryAllOutputSizes(chars: CameraCharacteristics, format: Int): List<Dim> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val mapMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        } else null

        fun extract(m: StreamConfigurationMap?): List<Size> {
            if (m == null) return emptyList()
            val direct = queryMapOutputSizes(m, format)
            val privateFallback = if (format == ImageFormat.PRIVATE) {
                queryMapOutputSizes(m, android.graphics.SurfaceTexture::class.java)
            } else emptyList()
            return (direct + privateFallback).distinct()
        }

        return mergeOutputSizes(extract(map).map { it.toDim() }, extract(mapMax).map { it.toDim() })
    }

    private fun queryAllRecorderSizes(chars: CameraCharacteristics): List<Dim> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val mapMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        } else null

        fun extract(m: StreamConfigurationMap?): List<Size> {
            return queryMapOutputSizes(m, MediaRecorder::class.java)
        }

        return mergeOutputSizes((extract(map) + extract(mapMax)).map { it.toDim() })
            .filter { EncoderSupport.isAvcSizeSupported(it) }
    }

    private fun queryMapOutputSizes(map: StreamConfigurationMap?, format: Int): List<Size> {
        if (map == null) return emptyList()
        return try {
            map.getOutputSizes(format)?.toList().orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query output sizes for format 0x${Integer.toHexString(format)}", e)
            emptyList()
        }
    }

    private fun <T : Any> queryMapOutputSizes(map: StreamConfigurationMap?, klass: Class<T>): List<Size> {
        if (map == null) return emptyList()
        return try {
            map.getOutputSizes(klass)?.toList().orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query output sizes for ${klass.simpleName}", e)
            emptyList()
        }
    }

    internal fun mergeOutputSizes(vararg sizeLists: Iterable<Dim>): List<Dim> =
        sizeLists.asSequence()
            .flatMap { it.asSequence() }
            .distinct()
            .sortedWith(dimComparator)
            .toList()

    private fun formatName(format: Int): String {
        val name = when (format) {
            ImageFormat.PRIVATE -> "PRIVATE"
            ImageFormat.JPEG -> "JPEG"
            ImageFormat.JPEG_R -> "JPEG_R"
            ImageFormat.YUV_420_888 -> "YUV_420_888"
            ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
            ImageFormat.YCBCR_P010 -> "YCBCR_P010"
            else -> "ImageFormat"
        }
        return "$name (0x${Integer.toHexString(format)})"
    }

    private fun flatten(
        combos: Array<MandatoryStreamCombination>?,
        source: CatalogSource,
        sizesProvider: (Int) -> List<Dim> = { emptyList() }
    ): List<RawCombo> =
        combos.orEmpty().map { combo ->
            val infos = combo.streamsInformation
            RawCombo(
                streams = infos.map { info ->
                    val fullSizes = sizesProvider(info.format)
                    val combinedSizes = if (fullSizes.isNotEmpty()) {
                        (fullSizes + info.availableSizes.map { it.toDim() })
                            .distinct()
                            .sortedWith(dimComparator)
                    } else {
                        info.availableSizes.map { it.toDim() }
                            .distinct()
                            .sortedWith(dimComparator)
                    }
                    ShapeStream(info.format, combinedSizes, info.is10BitCapable)
                },
                hasInput = combo.isReprocessable || infos.any { it.isInput },
                source = source
            )
        }
}
