package com.mingjw.camera.core.physical

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log

object PhysicalCameraDiscovery {

    private const val TAG = "PhysicalCameraDiscovery"

    /**
     * Checks whether the given camera ID is a logical multi-camera.
     */
    fun isLogicalMultiCamera(characteristics: CameraCharacteristics): Boolean {
        val caps = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        return caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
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
            val physicalIds = chars.physicalCameraIds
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
