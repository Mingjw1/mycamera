package com.mingjw.camera.core

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Log
import android.util.Size
import java.io.File

/**
 * Discovers and exports authoritative Camera2 capabilities and stream sizes
 * across all available formats: JPEG, JPEG_R (Ultra HDR), HEIC, RAW, YUV, etc.
 */
data class CameraDeviceManifest(
    val id: String,
    val facing: String,
    val isLogicalMultiCamera: Boolean,
    val physicalCameraIds: List<String>,
    val hardwareLevel: String,
    val supportedFormats: List<String>,
    val jpegSizes: List<Pair<Int, Int>>,
    val jpegRSizes: List<Pair<Int, Int>>,
    val heicSizes: List<Pair<Int, Int>>,
    val yuvSizes: List<Pair<Int, Int>>,
    val previewSizes: List<Pair<Int, Int>>,
    val rawSizes: List<Pair<Int, Int>>
) {
    fun toJsonString(): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"id\": \"${escapeJson(id)}\",\n")
        sb.append("  \"facing\": \"${escapeJson(facing)}\",\n")
        sb.append("  \"is_logical_multi_camera\": $isLogicalMultiCamera,\n")
        sb.append("  \"physical_camera_ids\": [${physicalCameraIds.joinToString(", ") { "\"${escapeJson(it)}\"" }}],\n")
        sb.append("  \"hardware_level\": \"${escapeJson(hardwareLevel)}\",\n")
        sb.append("  \"supported_formats\": [${supportedFormats.joinToString(", ") { "\"${escapeJson(it)}\"" }}],\n")
        sb.append("  \"jpeg_sizes\": [${jpegSizes.joinToString(", ") { "[${it.first}, ${it.second}]" }}],\n")
        sb.append("  \"jpeg_r_sizes\": [${jpegRSizes.joinToString(", ") { "[${it.first}, ${it.second}]" }}],\n")
        sb.append("  \"heic_sizes\": [${heicSizes.joinToString(", ") { "[${it.first}, ${it.second}]" }}],\n")
        sb.append("  \"yuv_sizes\": [${yuvSizes.joinToString(", ") { "[${it.first}, ${it.second}]" }}],\n")
        sb.append("  \"preview_sizes\": [${previewSizes.joinToString(", ") { "[${it.first}, ${it.second}]" }}],\n")
        sb.append("  \"raw_sizes\": [${rawSizes.joinToString(", ") { "[${it.first}, ${it.second}]" }}]\n")
        sb.append("}")
        return sb.toString()
    }

    private companion object {
        fun escapeJson(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}

data class CameraCapabilityManifest(
    val model: String = Build.MODEL ?: "unknown",
    val manufacturer: String = Build.MANUFACTURER ?: "unknown",
    val androidVersion: String = Build.VERSION.RELEASE ?: "unknown",
    val apiLevel: Int = Build.VERSION.SDK_INT,
    val cameras: Map<String, CameraDeviceManifest>
) {
    fun toJsonString(): String {
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"model\": \"${escapeJson(model)}\",\n")
        sb.append("  \"manufacturer\": \"${escapeJson(manufacturer)}\",\n")
        sb.append("  \"android_version\": \"${escapeJson(androidVersion)}\",\n")
        sb.append("  \"api_level\": $apiLevel,\n")
        sb.append("  \"cameras\": {\n")
        val camEntries = cameras.entries.toList()
        for (i in camEntries.indices) {
            val (cid, dev) = camEntries[i]
            val devJson = dev.toJsonString().lines().joinToString("\n") { "    $it" }.trimStart()
            sb.append("    \"${escapeJson(cid)}\": $devJson")
            if (i < camEntries.size - 1) sb.append(",")
            sb.append("\n")
        }
        sb.append("  }\n")
        sb.append("}")
        return sb.toString()
    }

    fun writeToFile(file: File) {
        file.parentFile?.mkdirs()
        file.writeText(toJsonString())
    }

    companion object {
        private const val TAG = "CameraManifest"

        private fun escapeJson(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

        fun build(cameraManager: CameraManager, requestedIds: List<String>? = null): CameraCapabilityManifest {
            val cameraIds = mutableSetOf<String>()
            try {
                cameraIds.addAll(cameraManager.cameraIdList)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get cameraIdList", e)
            }

            // Also include explicitly requested IDs if any
            if (requestedIds != null) {
                cameraIds.addAll(requestedIds)
            }

            // Also probe common auxiliary/physical camera IDs (0..9)
            for (candidate in 0..9) {
                val cid = candidate.toString()
                try {
                    cameraManager.getCameraCharacteristics(cid)
                    cameraIds.add(cid)
                } catch (e: Exception) {
                    // Candidate ID not present on this hardware
                }
            }

            // Also scan for underlying physical IDs
            val physicalIdsToScan = mutableSetOf<String>()
            for (id in cameraIds.toList()) {
                try {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        physicalIdsToScan.addAll(chars.physicalCameraIds)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to query characteristics for camera $id", e)
                }
            }
            cameraIds.addAll(physicalIdsToScan)

            val cameraMap = mutableMapOf<String, CameraDeviceManifest>()
            for (id in cameraIds) {
                try {
                    val chars = cameraManager.getCameraCharacteristics(id)
                    cameraMap[id] = extractDeviceManifest(id, chars)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to extract manifest for camera $id", e)
                }
            }

            return CameraCapabilityManifest(
                cameras = cameraMap
            )
        }

        private fun extractDeviceManifest(id: String, chars: CameraCharacteristics): CameraDeviceManifest {
            val facingCode = chars.get(CameraCharacteristics.LENS_FACING)
            val facing = when (facingCode) {
                CameraMetadata.LENS_FACING_FRONT -> "FRONT"
                CameraMetadata.LENS_FACING_BACK -> "BACK"
                CameraMetadata.LENS_FACING_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN"
            }

            val isLogical = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            } else false

            val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                chars.physicalCameraIds.toList()
            } else emptyList()

            val hwLevelCode = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val hwLevel = when (hwLevelCode) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN"
            }

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

            val formats = map?.outputFormats ?: intArrayOf()
            val formatNames = formats.map { fmt ->
                when (fmt) {
                    ImageFormat.JPEG -> "JPEG"
                    0x1005 -> "JPEG_R" // ImageFormat.JPEG_R (API 34)
                    0x48454946 -> "HEIC" // ImageFormat.HEIC (API 29)
                    ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
                    ImageFormat.YUV_420_888 -> "YUV_420_888"
                    34 -> "PRIVATE"
                    54 -> "YCBCR_P010"
                    else -> "FORMAT_$fmt"
                }
            }

            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toSortedPairs() ?: emptyList()

            val jpegRSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    map?.getOutputSizes(ImageFormat.JPEG_R)?.toSortedPairs() ?: emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
            } else emptyList()

            val heicSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    map?.getOutputSizes(ImageFormat.HEIC)?.toSortedPairs() ?: emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
            } else emptyList()

            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toSortedPairs() ?: emptyList()
            val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toSortedPairs() ?: emptyList()
            val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toSortedPairs() ?: emptyList()

            return CameraDeviceManifest(
                id = id,
                facing = facing,
                isLogicalMultiCamera = isLogical,
                physicalCameraIds = physicalIds,
                hardwareLevel = hwLevel,
                supportedFormats = formatNames,
                jpegSizes = jpegSizes,
                jpegRSizes = jpegRSizes,
                heicSizes = heicSizes,
                yuvSizes = yuvSizes,
                previewSizes = previewSizes,
                rawSizes = rawSizes
            )
        }

        private fun Array<Size>.toSortedPairs(): List<Pair<Int, Int>> {
            return this.map { Pair(it.width, it.height) }
                .distinct()
                .sortedWith(compareByDescending<Pair<Int, Int>> { it.first * it.second }.thenByDescending { it.first })
        }
    }
}
