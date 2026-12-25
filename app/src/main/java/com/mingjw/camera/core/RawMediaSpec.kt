package com.mingjw.camera.core

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata

enum class RawFormat(val code: String, val displayName: String) {
    DNG("dng", "DNG (Standard)"),
    RAW("raw", "RAW (HAL Original)");

    companion object {
        fun fromCode(code: String?): RawFormat =
            values().firstOrNull { it.code.equals(code, ignoreCase = true) } ?: DNG
    }
}

internal object RawMediaSpec {
    const val MIME_TYPE = "image/x-adobe-dng"
    const val RAW_MIME_TYPE = "application/octet-stream"
    const val RAW_RELATIVE_PATH = "Documents/MyCamera/"

    fun fileName(timestamp: Long): String = "RAW_${timestamp}.dng"

    fun rawFileName(width: Int, height: Int, rowStride: Int, cfa: String, timestamp: Long): String =
        "RAW16_${width}x${height}_stride${rowStride}_${cfa}_${timestamp}.raw"

    fun getCfaName(characteristics: CameraCharacteristics?): String =
        getCfaNameForArrangement(characteristics?.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT))

    fun getCfaNameForArrangement(arrangement: Int?): String =
        when (arrangement) {
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO"
            else -> "BAYER"
        }
}
