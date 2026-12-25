package com.mingjw.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mingjw.camera.core.SelectionPrefs

/**
 * Test Hub home: a lightweight navigation centre with the four top-level entries. The detailed
 * configuration lives in CameraStudioActivity (Photo/Video), ComboExplorerActivity (HAL combos and
 * mandatory sweep), PhysicalMultiCameraActivity and StressLabActivity.
 */
class SelectorActivity : AppCompatActivity() {

    private lateinit var cameraManager: CameraManager
    private lateinit var txtDeviceSummary: TextView
    private lateinit var txtCameraOverview: TextView
    private val prefs by lazy { SelectionPrefs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_selector)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        txtDeviceSummary = findViewById(R.id.txt_hub_device_summary)
        txtCameraOverview = findViewById(R.id.txt_hub_camera_overview)

        findViewById<ImageButton>(R.id.btn_legacy).setOnClickListener {
            startActivity(Intent(this, LegacySelectorActivity::class.java))
        }
        bindCard(R.id.card_camera_studio, R.id.btn_open_camera_studio) {
            startActivity(Intent(this, CameraStudioActivity::class.java))
        }
        bindCard(R.id.card_combo_explorer, R.id.btn_open_combo_explorer) {
            startActivity(Intent(this, ComboExplorerActivity::class.java))
        }
        bindCard(R.id.card_physical_multi, R.id.btn_open_physical_multi) {
            openPhysicalMultiCamera()
        }
        bindCard(R.id.card_stress_lab, R.id.btn_open_stress_lab) {
            startActivity(Intent(this, StressLabActivity::class.java))
        }

        if (hasCameraPermission()) loadDeviceSummary()
        else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 200)
    }

    private fun bindCard(cardId: Int, buttonId: Int, action: () -> Unit) {
        findViewById<View>(cardId).setOnClickListener { action() }
        findViewById<View>(buttonId).setOnClickListener { action() }
    }

    private fun openPhysicalMultiCamera() {
        val cameraIds = try {
            cameraManager.cameraIdList.toList()
        } catch (e: Exception) {
            emptyList()
        }
        val saved = prefs.lastCameraId?.takeIf { it in cameraIds }
        val targetId = saved ?: cameraIds.firstOrNull() ?: "0"
        startActivity(Intent(this, PhysicalMultiCameraActivity::class.java).apply {
            putExtra(PhysicalMultiCameraActivity.EXTRA_CAMERA_ID, targetId)
        })
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun loadDeviceSummary() {
        val device = listOfNotNull(Build.MANUFACTURER?.takeIf { it.isNotBlank() }, Build.MODEL?.takeIf { it.isNotBlank() })
            .joinToString(" ").ifBlank { "Android device" }
        try {
            val cameraIds = cameraManager.cameraIdList.toList()
            if (cameraIds.isEmpty()) {
                txtDeviceSummary.text = "$device · no cameras reported"
                txtCameraOverview.text = "Camera2 hardware: unavailable"
                return
            }
            var maxLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
            val parts = cameraIds.map { id ->
                val c = cameraManager.getCameraCharacteristics(id)
                val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                if (levelRank(level) > levelRank(maxLevel)) maxLevel = level
                val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }
                "ID:$id $facing/${levelLabel(level)}"
            }
            val saved = prefs.lastCameraId?.takeIf { it in cameraIds } ?: cameraIds.first()
            txtDeviceSummary.text = "$device · ${cameraIds.size} camera(s) · Max HAL: ${levelLabel(maxLevel)} · Last used: ID $saved"
            txtCameraOverview.text = parts.joinToString("  ·  ")
        } catch (e: Exception) {
            txtDeviceSummary.text = "$device · camera info unavailable"
            txtCameraOverview.text = "Camera2 hardware: ${e.message ?: "error"}"
        }
    }

    private fun levelRank(level: Int): Int = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> 3
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> 2
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> 1
        else -> 0
    }

    private fun levelLabel(level: Int): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        else -> "UNKNOWN"
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 200 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            loadDeviceSummary()
        } else if (requestCode == 200) {
            txtDeviceSummary.text = "Camera permission not granted — open a module to grant it when prompted."
            Toast.makeText(this, "Camera permission is required for camera modules.", Toast.LENGTH_SHORT).show()
        }
    }
}
