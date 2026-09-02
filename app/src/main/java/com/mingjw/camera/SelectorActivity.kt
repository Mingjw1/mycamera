package com.mingjw.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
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

class SelectorActivity : AppCompatActivity() {

    private lateinit var spinnerCameraId: Spinner
    private lateinit var spinnerPreviewRes: Spinner
    private lateinit var spinnerCaptureRes: Spinner
    private lateinit var btnOpenCamera: Button

    private lateinit var cameraManager: CameraManager
    private val cameraPermissionCode = 200

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_selector)

        spinnerCameraId = findViewById(R.id.spinner_camera_id)
        spinnerPreviewRes = findViewById(R.id.spinner_preview_res)
        spinnerCaptureRes = findViewById(R.id.spinner_capture_res)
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
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

            // Preview Resolutions (SurfaceTexture)
            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)?.sortedByDescending { it.width * it.height } ?: emptyList()
            val previewDisplayList = previewSizes.map { "${it.width}x${it.height} (${getRatioString(it)})" }

            val previewAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, previewDisplayList)
            previewAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerPreviewRes.adapter = previewAdapter

            // Capture Resolutions (ImageFormat.JPEG)
            val captureSizes = map.getOutputSizes(ImageFormat.JPEG)?.sortedByDescending { it.width * it.height } ?: emptyList()
            val captureDisplayList = captureSizes.map { "${it.width}x${it.height} (${getRatioString(it)})" }

            val captureAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, captureDisplayList)
            captureAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerCaptureRes.adapter = captureAdapter

        } catch (e: Exception) {
            Toast.makeText(this, "Failed to load resolutions: ${e.message}", Toast.LENGTH_LONG).show()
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

        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", selectedId)
            putExtra("preview_width", pSize[0].toInt())
            putExtra("preview_height", pSize[1].toInt())
            putExtra("capture_width", cSize[0].toInt())
            putExtra("capture_height", cSize[1].toInt())
        }
        startActivity(intent)
    }
}
