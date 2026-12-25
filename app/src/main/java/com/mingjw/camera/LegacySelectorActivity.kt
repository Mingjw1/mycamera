package com.mingjw.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class LegacySelectorActivity : AppCompatActivity() {

    private lateinit var spinnerCameraId: Spinner
    private lateinit var spinnerPreviewRes: Spinner
    private lateinit var spinnerCaptureRes: Spinner
    private lateinit var spinnerStabilization: Spinner
    private lateinit var spinnerDynamicRange: Spinner
    private lateinit var btnOpenCamera: Button

    private lateinit var cameraManager: CameraManager
    private val cameraPermissionCode = 200

    // Dynamic Lists to map spinner selection to actual Camera2 modes
    private val stabilizationModes = mutableListOf<Int>()
    private val dynamicRangeProfiles = mutableListOf<Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_legacy_selector)

        spinnerCameraId = findViewById(R.id.spinner_camera_id)
        spinnerPreviewRes = findViewById(R.id.spinner_preview_res)
        spinnerCaptureRes = findViewById(R.id.spinner_capture_res)
        spinnerStabilization = findViewById(R.id.spinner_stabilization)
        spinnerDynamicRange = findViewById(R.id.spinner_dynamic_range)
        btnOpenCamera = findViewById(R.id.btn_open_camera)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        if (checkPermission()) {
            setupCameraSelector()
        } else {
            requestPermission()
        }

        btnOpenCamera.setOnClickListener {
            openCameraSession()
        }
    }

    private fun checkPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermission() {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), cameraPermissionCode)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == cameraPermissionCode && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            setupCameraSelector()
        } else {
            Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupCameraSelector() {
        try {
            val ids = cameraManager.cameraIdList
            val idDisplayList = mutableListOf<String>()
            val idRealList = mutableListOf<String>()

            for (id in ids) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }
                val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }
                idDisplayList.add("ID: $id ($facing, $hwLevel)")
                idRealList.add(id)
            }

            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, idDisplayList)
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerCameraId.adapter = adapter

            spinnerCameraId.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val selectedId = idRealList[position]
                    updateResolutions(selectedId)
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

        } catch (e: Exception) {
            Toast.makeText(this, "Failed to load cameras: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateResolutions(cameraId: String) {
        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val mapMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            } else null
            if (map == null && mapMax == null) return

            fun getSizes(getter: (android.hardware.camera2.params.StreamConfigurationMap) -> Array<Size>?): List<Size> {
                val s1 = map?.let(getter)?.toList().orEmpty()
                val s2 = mapMax?.let(getter)?.toList().orEmpty()
                return (s1 + s2).distinct().sortedWith(
                    compareByDescending<Size> { it.width.toLong() * it.height }
                        .thenByDescending { it.width }
                        .thenByDescending { it.height }
                )
            }

            // Preview Resolutions (SurfaceTexture)
            val previewSizes = getSizes { it.getOutputSizes(SurfaceTexture::class.java) }
            val previewDisplayList = previewSizes.map { "${it.width}x${it.height} (${getRatioString(it)})" }

            val previewAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, previewDisplayList)
            previewAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerPreviewRes.adapter = previewAdapter

            // Capture Resolutions (ImageFormat.JPEG)
            val captureSizes = getSizes { it.getOutputSizes(ImageFormat.JPEG) }
            val captureDisplayList = captureSizes.map { "${it.width}x${it.height} (${getRatioString(it)})" }

            val captureAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, captureDisplayList)
            captureAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerCaptureRes.adapter = captureAdapter

            // 1. Video Stabilization (EIS/OIS) capabilities
            stabilizationModes.clear()
            val stabDisplayList = mutableListOf<String>()

            stabilizationModes.add(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            stabDisplayList.add("Stabilization: Off")

            val videoStabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            if (videoStabModes != null) {
                if (videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
                    stabilizationModes.add(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    stabDisplayList.add("Standard EIS (On)")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val previewStab = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    if (videoStabModes.contains(previewStab)) {
                        stabilizationModes.add(previewStab)
                        stabDisplayList.add("Preview EIS 2.0 (Movie Co-op)")
                    }
                }
            }
            
            // Check for OIS Co-op availability and append helper label
            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val hasOis = oisModes != null && oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            if (hasOis) {
                for (i in 0 until stabDisplayList.size) {
                    if (stabilizationModes[i] != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF) {
                        stabDisplayList[i] = stabDisplayList[i] + " + OIS"
                    }
                }
            }

            val stabAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, stabDisplayList)
            stabAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerStabilization.adapter = stabAdapter


            // 2. Dynamic Range Profiles (10-bit HDR) capabilities
            dynamicRangeProfiles.clear()
            val hdrDisplayList = mutableListOf<String>()

            // Default SDR Profile
            // DynamicRangeProfiles.STANDARD = 1
            dynamicRangeProfiles.add(1L)
            hdrDisplayList.add("SDR (Standard 8-bit)")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val profilesObj = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                if (profilesObj != null) {
                    val supported = profilesObj.supportedProfiles
                    val hlgProfile = android.hardware.camera2.params.DynamicRangeProfiles.HLG10
                    if (supported.contains(hlgProfile)) {
                        dynamicRangeProfiles.add(hlgProfile)
                        hdrDisplayList.add("HLG10 (10-bit HDR)")
                    }
                    val hdr10Profile = android.hardware.camera2.params.DynamicRangeProfiles.HDR10
                    if (supported.contains(hdr10Profile)) {
                        dynamicRangeProfiles.add(hdr10Profile)
                        hdrDisplayList.add("HDR10 (10-bit Static HDR)")
                    }
                    val hdr10PlusProfile = android.hardware.camera2.params.DynamicRangeProfiles.HDR10_PLUS
                    if (supported.contains(hdr10PlusProfile)) {
                        dynamicRangeProfiles.add(hdr10PlusProfile)
                        hdrDisplayList.add("HDR10+ (10-bit Dynamic HDR)")
                    }
                    val dolbyOem = android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM
                    if (supported.contains(dolbyOem)) {
                        dynamicRangeProfiles.add(dolbyOem)
                        hdrDisplayList.add("Dolby Vision OEM (10-bit HDR)")
                    }
                    val dolbyRef = android.hardware.camera2.params.DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF
                    if (supported.contains(dolbyRef)) {
                        dynamicRangeProfiles.add(dolbyRef)
                        hdrDisplayList.add("Dolby Vision REF (10-bit HDR)")
                    }
                }
            }

            val hdrAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, hdrDisplayList)
            hdrAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerDynamicRange.adapter = hdrAdapter

        } catch (e: Exception) {
            Toast.makeText(this, "Failed to load resolutions/profiles: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun getRatioString(size: Size): String {
        val ratio = size.width.toDouble() / size.height.toDouble()
        return when {
            Math.abs(ratio - 1.7777777777777777) < 0.1 -> "16:9"
            Math.abs(ratio - 1.3333333333333333) < 0.1 -> "4:3"
            Math.abs(ratio - 1.0) < 0.1 -> "1:1"
            else -> String.format("%.2f:1", ratio)
        }
    }

    private fun openCameraSession() {
        val position = spinnerCameraId.selectedItemPosition
        if (position < 0) return

        val ids = cameraManager.cameraIdList
        val selectedId = ids[position]

        // Extract selected dimensions
        val previewStr = spinnerPreviewRes.selectedItem?.toString()?.split(" ")?.get(0) ?: "1920x1080"
        val captureStr = spinnerCaptureRes.selectedItem?.toString()?.split(" ")?.get(0) ?: "1920x1080"

        val pSize = previewStr.split("x")
        val cSize = captureStr.split("x")

        // Read stabilization and HDR profile selections
        val stabPos = spinnerStabilization.selectedItemPosition
        val selectedStab = if (stabPos >= 0 && stabPos < stabilizationModes.size) stabilizationModes[stabPos] else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        
        val hdrPos = spinnerDynamicRange.selectedItemPosition
        val selectedHdr = if (hdrPos >= 0 && hdrPos < dynamicRangeProfiles.size) dynamicRangeProfiles[hdrPos] else 1L // STANDARD

        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", selectedId)
            putExtra("preview_width", pSize[0].toInt())
            putExtra("preview_height", pSize[1].toInt())
            putExtra("capture_width", cSize[0].toInt())
            putExtra("capture_height", cSize[1].toInt())
            putExtra("eis_mode", selectedStab)
            putExtra("hdr_profile", selectedHdr)
        }
        startActivity(intent)
    }
}
