package com.mingjw.camera.core.combo

import android.hardware.camera2.CameraCharacteristics

/**
 * Frame-rate ranges the HAL only advertises through a vendor tag: on Moto the standard
 * aeAvailableTargetFpsRanges stops at [30, 30], while com.lenovo.moto.sensor.info.targetFpsRanges
 * also carries e.g. [60, 60]. Requesting such a range through the standard aeTargetFpsRange is
 * enough for the HAL to run it. Devices without the tag simply contribute nothing.
 */
object VendorFps {
    const val MOTO_TARGET_FPS_RANGES = "com.lenovo.moto.sensor.info.targetFpsRanges"

    /** Flat [min, max, min, max, …] → ranges; a trailing odd value is dropped. */
    fun parseRanges(flat: IntArray?): List<FpsRange> =
        flat?.toList()?.chunked(2)?.filter { it.size == 2 }?.map { FpsRange(it[0], it[1]) }.orEmpty()

    /** Ranges in the vendor list that the standard list does not have. */
    fun extraRanges(standard: List<FpsRange>, vendor: List<FpsRange>): List<FpsRange> =
        vendor.filter { it !in standard }.distinct()

    fun vendorRanges(chars: CameraCharacteristics): List<FpsRange> = try {
        parseRanges(chars.get(CameraCharacteristics.Key(MOTO_TARGET_FPS_RANGES, IntArray::class.java)))
    } catch (e: Exception) {
        emptyList() // tag not defined on this device
    }

    fun standardRanges(chars: CameraCharacteristics): List<FpsRange> =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().map { it.toFpsRange() }
}
