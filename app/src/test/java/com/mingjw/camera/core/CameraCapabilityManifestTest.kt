package com.mingjw.camera.core

import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCapabilityManifestTest {

    @Test
    fun cameraDeviceManifestSerializesToJsonCorrectly() {
        val dev = CameraDeviceManifest(
            id = "0",
            facing = "BACK",
            isLogicalMultiCamera = true,
            physicalCameraIds = listOf("2", "3"),
            hardwareLevel = "FULL",
            supportedFormats = listOf("JPEG", "JPEG_R", "HEIC", "RAW_SENSOR"),
            jpegSizes = listOf(Pair(4096, 3072), Pair(1920, 1080)),
            jpegRSizes = listOf(Pair(4096, 3072)),
            heicSizes = listOf(Pair(4096, 3072)),
            yuvSizes = listOf(Pair(1920, 1080)),
            previewSizes = listOf(Pair(1920, 1080)),
            rawSizes = listOf(Pair(4096, 3072))
        )

        val json = dev.toJsonString()
        assertTrue(json.contains("\"id\": \"0\""))
        assertTrue(json.contains("\"facing\": \"BACK\""))
        assertTrue(json.contains("\"is_logical_multi_camera\": true"))
        assertTrue(json.contains("\"physical_camera_ids\": [\"2\", \"3\"]"))
        assertTrue(json.contains("\"hardware_level\": \"FULL\""))
        assertTrue(json.contains("\"supported_formats\": [\"JPEG\", \"JPEG_R\", \"HEIC\", \"RAW_SENSOR\"]"))
        assertTrue(json.contains("\"jpeg_sizes\": [[4096, 3072], [1920, 1080]]"))
        assertTrue(json.contains("\"jpeg_r_sizes\": [[4096, 3072]]"))
        assertTrue(json.contains("\"heic_sizes\": [[4096, 3072]]"))
    }

    @Test
    fun capabilityManifestSerializesCamerasMap() {
        val dev0 = CameraDeviceManifest(
            id = "0",
            facing = "BACK",
            isLogicalMultiCamera = false,
            physicalCameraIds = emptyList(),
            hardwareLevel = "LEVEL_3",
            supportedFormats = listOf("JPEG"),
            jpegSizes = listOf(Pair(3840, 2160)),
            jpegRSizes = emptyList(),
            heicSizes = emptyList(),
            yuvSizes = emptyList(),
            previewSizes = listOf(Pair(1920, 1080)),
            rawSizes = emptyList()
        )
        val dev1 = CameraDeviceManifest(
            id = "1",
            facing = "FRONT",
            isLogicalMultiCamera = false,
            physicalCameraIds = emptyList(),
            hardwareLevel = "FULL",
            supportedFormats = listOf("JPEG"),
            jpegSizes = listOf(Pair(1920, 1080)),
            jpegRSizes = emptyList(),
            heicSizes = emptyList(),
            yuvSizes = emptyList(),
            previewSizes = listOf(Pair(1920, 1080)),
            rawSizes = emptyList()
        )

        val manifest = CameraCapabilityManifest(
            model = "TestModel",
            manufacturer = "TestBrand",
            androidVersion = "17",
            apiLevel = 36,
            cameras = mapOf("0" to dev0, "1" to dev1)
        )

        val json = manifest.toJsonString()
        assertTrue(json.contains("\"model\": \"TestModel\""))
        assertTrue(json.contains("\"manufacturer\": \"TestBrand\""))
        assertTrue(json.contains("\"android_version\": \"17\""))
        assertTrue(json.contains("\"api_level\": 36"))
        assertTrue(json.contains("\"0\": {"))
        assertTrue(json.contains("\"1\": {"))
        assertTrue(json.contains("\"facing\": \"BACK\""))
        assertTrue(json.contains("\"facing\": \"FRONT\""))
    }
}
