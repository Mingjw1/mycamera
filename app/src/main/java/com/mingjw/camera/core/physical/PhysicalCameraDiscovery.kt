package com.mingjw.camera.core.physical

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Log

object PhysicalCameraDiscovery {

    private const val TAG = "PhysicalCameraDiscovery"

    /** Pure snapshot of the HAL fields that decide whether a camera is a usable logical multi-camera. */
    data class CameraCapabilitySnapshot(
        val cameraId: String,
        val availableCapabilities: Set<Int>,
        val physicalCameraIds: List<String>
    )

    /** An eligible logical multi-camera entry shown in the Physical Multi-Camera test page. */
    data class LogicalMultiCameraOption(
        val cameraId: String,
        val physicalCameraIds: List<String>
    ) {
        val physicalCount: Int get() = physicalCameraIds.size

        val displayName: String
            get() = "Camera $cameraId (Logical Multi-Cam: $physicalCount Physicals: [${physicalCameraIds.joinToString(", ")}])"
    }

    /**
     * A camera is eligible only when HAL explicitly advertises LOGICAL_MULTI_CAMERA and exposes at
     * least one physical sub-camera. Sending physical streams to a standalone camera crashes HALs.
     */
    fun isEligibleLogicalMultiCamera(
        availableCapabilities: Collection<Int>?,
        physicalCameraIds: Collection<String>
    ): Boolean {
        return availableCapabilities != null &&
            availableCapabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) &&
            physicalCameraIds.isNotEmpty()
    }

    /** Applies the capability whitelist to pure snapshots (kept separate so unit tests can exercise it). */
    fun filterLogicalMultiCameras(
        candidates: List<CameraCapabilitySnapshot>
    ): List<LogicalMultiCameraOption> = candidates.mapNotNull { candidate ->
        if (!isEligibleLogicalMultiCamera(candidate.availableCapabilities, candidate.physicalCameraIds)) {
            null
        } else {
            LogicalMultiCameraOption(
                cameraId = candidate.cameraId,
                physicalCameraIds = candidate.physicalCameraIds.toList()
            )
        }
    }

    /** Enumerates CameraManager camera IDs and returns only logical multi-camera capable entries. */
    fun findLogicalMultiCameraOptions(cameraManager: CameraManager): List<LogicalMultiCameraOption> {
        val ids = try {
            cameraManager.cameraIdList?.toList().orEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read cameraIdList", t)
            emptyList()
        }
        val candidates = mutableListOf<CameraCapabilitySnapshot>()
        for (id in ids) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
                val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    chars.physicalCameraIds.toList()
                } else {
                    emptyList()
                }
                candidates.add(CameraCapabilitySnapshot(id, caps, physicalIds))
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to read characteristics for camera $id", t)
            }
        }
        return filterLogicalMultiCameras(candidates)
    }

    /**
     * Checks whether the given camera ID is a usable logical multi-camera:
     * LOGICAL_MULTI_CAMERA capability AND non-empty physicalCameraIds.
     */
    fun isLogicalMultiCamera(characteristics: CameraCharacteristics): Boolean {
        val caps = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet()
        val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                characteristics.physicalCameraIds.toList()
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        return isEligibleLogicalMultiCamera(caps, physicalIds)
    }

    /**
     * Queries logical and physical camera capabilities for a specific camera ID.
     */
    fun queryCamera(cameraManager: CameraManager, logicalCameraId: String): LogicalCameraInfo {
        val chars = cameraManager.getCameraCharacteristics(logicalCameraId)
        val isLogical = isLogicalMultiCamera(chars)

        // Query logical JPEG sizes
        val logicalMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val logicalSizes = logicalMap?.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()

        val physicalList = mutableListOf<PhysicalCameraInfo>()

        if (isLogical) {
            val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    chars.physicalCameraIds
                } catch (_: Throwable) {
                    emptySet()
                }
            } else {
                emptySet()
            }
            Log.d(TAG, "Logical camera $logicalCameraId has physical IDs: $physicalIds")

            for (physId in physicalIds) {
                try {
                    val physChars = cameraManager.getCameraCharacteristics(physId)
                    val facing = physChars.get(CameraCharacteristics.LENS_FACING)
                        ?: CameraMetadata.LENS_FACING_BACK
                    val focalLengths = physChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()
                        ?: emptyList()
                    val apertures = physChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList()
                        ?: emptyList()
                    val activeArray = physChars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    val physMap = physChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val physJpegSizes = physMap?.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
                    val physYuvSizes = physMap?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()

                    physicalList.add(
                        PhysicalCameraInfo(
                            id = physId,
                            facing = facing,
                            focalLengths = focalLengths,
                            apertures = apertures,
                            activeArraySize = activeArray,
                            supportedJpegSizes = physJpegSizes,
                            supportedYuvSizes = physYuvSizes
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to query physical camera $physId", e)
                }
            }
        }

        return LogicalCameraInfo(
            logicalId = logicalCameraId,
            isLogicalMultiCamera = isLogical,
            physicalCameras = physicalList,
            supportedJpegSizes = logicalSizes
        )
    }
}