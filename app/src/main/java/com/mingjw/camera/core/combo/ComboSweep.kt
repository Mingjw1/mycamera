package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MandatoryStreamCombination
import android.os.Build
import android.util.Log
import java.io.File

/**
 * Every stream combination the HAL guarantees for a camera (SCALER_MANDATORY_*_STREAM_COMBINATIONS),
 * one concrete FeatureCombo each (largest size the HAL listed per stream, ITS consumer convention),
 * checked with CameraDeviceSetup.isSessionConfigurationSupported, for the adb-driven combo sweep.
 * Reprocessing combinations are left out (this app has no input stream).
 *
 * File format, one combo per line, tab separated:
 *   index  source  support  fps_min  fps_max  stabilization  dynamic_range_profile  combo_spec
 * combo_spec is the MainActivity `combo_spec` extra (FeatureCombo.toSpecString()).
 */
object ComboSweep {
    private const val TAG = "ComboSweep"

    data class Entry(val combo: FeatureCombo, val source: CatalogSource, val support: SupportResult)

    data class Summary(
        val total: Int,
        val supported: Int,
        val notSupported: Int,
        val unknown: Int
    )

    fun summarize(entries: List<Entry>): Summary {
        var sup = 0
        var notSup = 0
        var unk = 0
        for (e in entries) {
            when (e.support) {
                SupportResult.Supported -> sup++
                SupportResult.NotSupported -> notSup++
                is SupportResult.Unavailable -> unk++
            }
        }
        return Summary(entries.size, sup, notSup, unk)
    }

    fun build(cameraManager: CameraManager, cameraId: String): List<Entry> {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val fps = defaultFps(chars)
        val hdrProfile = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            ?.supportedProfiles?.filter { it != DynamicRangeProfiles.STANDARD }
            ?.let { if (DynamicRangeProfiles.HLG10 in it) DynamicRangeProfiles.HLG10 else it.minOrNull() }

        val combos = linkedMapOf<String, Pair<FeatureCombo, CatalogSource>>()
        fun add(list: Array<MandatoryStreamCombination>?, source: CatalogSource) {
            for (mandatory in list.orEmpty()) {
                val infos = mandatory.streamsInformation
                if (mandatory.isReprocessable || infos.any { it.isInput || it.availableSizes.isEmpty() } ||
                    infos.isEmpty()) {
                    continue
                }
                val formats = infos.map { it.format }
                val consumers = FeatureCombo.defaultConsumers(formats)
                val tenBit = source == CatalogSource.TEN_BIT && hdrProfile != null
                val streams = infos.mapIndexed { i, info ->
                    val size = info.availableSizes.maxBy { it.width.toLong() * it.height }.toDim()
                    val hlg10 = tenBit && info.is10BitCapable
                    // A 10-bit YUV output is YCBCR_P010 (MandatoryStreamInformation.is10BitCapable).
                    val format = if (hlg10 && info.format == ImageFormat.YUV_420_888) ImageFormat.YCBCR_P010 else info.format
                    StreamSpec(format, size, Formats.roleFor(format, consumers[i]), consumers[i], hlg10 = hlg10)
                }
                val stab = if (source == CatalogSource.PREVIEW_STABILIZATION) {
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                } else {
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                }
                val profile = if (tenBit) hdrProfile!! else DynamicRangeProfiles.STANDARD
                val combo = FeatureCombo(cameraId, streams, fps, stab, profile)
                val key = "${combo.toSpecString()}|$stab|$profile"
                if (key !in combos) {
                    combos[key] = combo to source
                }
            }
        }
        add(chars.get(CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS), CatalogSource.MANDATORY)
        add(chars.get(CameraCharacteristics.SCALER_MANDATORY_TEN_BIT_OUTPUT_STREAM_COMBINATIONS), CatalogSource.TEN_BIT)
        add(chars.get(CameraCharacteristics.SCALER_MANDATORY_PREVIEW_STABILIZATION_OUTPUT_STREAM_COMBINATIONS),
            CatalogSource.PREVIEW_STABILIZATION)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegRSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            map?.getOutputSizes(ImageFormat.JPEG_R)?.map { it.toDim() }?.sortedByDescending { it.area }
        } else null

        if (!jpegRSizes.isNullOrEmpty()) {
            val maxJpegR = jpegRSizes.first()
            val baseCombos = combos.values.toList()
            for ((combo, _) in baseCombos) {
                if (combo.streams.any { it.format == ImageFormat.JPEG }) {
                    val ultraStreams = combo.streams.map { s ->
                        if (s.format == ImageFormat.JPEG) {
                            s.copy(format = ImageFormat.JPEG_R, size = maxJpegR)
                        } else {
                            s
                        }
                    }
                    val ultraCombo = combo.copy(streams = ultraStreams)
                    val key = "${ultraCombo.toSpecString()}|${ultraCombo.stabilizationMode}|${ultraCombo.dynamicRangeProfile}"
                    if (key !in combos) {
                        combos[key] = ultraCombo to CatalogSource.ULTRA_HDR
                    }
                }
            }
        }

        val query = SessionSupportQuery(cameraManager)
        return combos.values.map { (combo, source) -> Entry(combo, source, query.check(combo)) }
    }

    fun write(entries: List<Entry>, file: File) {
        file.parentFile?.mkdirs()
        file.printWriter().use { out ->
            entries.forEachIndexed { i, e ->
                val support = when (e.support) {
                    SupportResult.Supported -> "supported"
                    SupportResult.NotSupported -> "not_supported"
                    is SupportResult.Unavailable -> "unknown"
                }
                val c = e.combo
                out.println(listOf(i, e.source, support, c.fpsRange.lower, c.fpsRange.upper, c.stabilizationMode,
                    c.dynamicRangeProfile, c.toSpecString()).joinToString("\t"))
            }
        }
        Log.i(TAG, "${entries.size} combos -> ${file.absolutePath}")
    }

    /** [30, 30] like the selector default, else the fixed range with the highest fps. */
    private fun defaultFps(chars: CameraCharacteristics): FpsRange {
        val ranges = VendorFps.standardRanges(chars)
        return ranges.firstOrNull { it.lower == 30 && it.upper == 30 }
            ?: ranges.filter { it.lower == it.upper }.maxByOrNull { it.upper }
            ?: ranges.firstOrNull()
            ?: FpsRange(30, 30)
    }
}
