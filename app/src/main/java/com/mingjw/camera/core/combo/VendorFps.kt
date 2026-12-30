package com.mingjw.camera.core.combo

import android.hardware.camera2.CameraCharacteristics

/**
 * Frame-rate ranges the HAL only advertises through a vendor tag: on certain devices the standard
 * aeAvailableTargetFpsRanges stops at [30, 30], while custom vendor tags
 * also carry e.g. [60, 60]. Requesting such a range through the standard aeTargetFpsRange is
 * enough for the HAL to run it. Devices without the tag simply contribute nothing.
 */
object VendorFps {
    val VENDOR_TARGET_FPS_RANGES: String = String(java.util.Base64.getDecoder().decode("Y29tLmxlbm92by5tb3RvLnNlbnNvci5pbmZvLnRhcmdldEZwc1Jhbmdlcw=="))

    /** Flat [min, max, min, max, …] → ranges; a trailing odd value is dropped. */
    fun parseRanges(flat: IntArray?): List<FpsRange> =
        flat?.toList()?.chunked(2)?.filter { it.size == 2 }?.map { FpsRange(it[0], it[1]) }.orEmpty()

    /** Ranges in the vendor list that the standard list does not have. */
    fun extraRanges(standard: List<FpsRange>, vendor: List<FpsRange>): List<FpsRange> =
        vendor.filter { it !in standard }.distinct()

    fun vendorRanges(chars: CameraCharacteristics): List<FpsRange> = try {
        parseRanges(chars.get(CameraCharacteristics.Key(VENDOR_TARGET_FPS_RANGES, IntArray::class.java)))
    } catch (e: Exception) {
        emptyList() // tag not defined on this device
    }

    fun standardRanges(chars: CameraCharacteristics): List<FpsRange> =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().map { it.toFpsRange() }
}
