package com.mingjw.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mingjw.camera.core.SelectionPrefs
import com.mingjw.camera.core.stress.CameraSwitchStressTester

/**
 * Reliability & Stress Lab: hosts the VTS session stress, camera-switch stress and burst-capture
 * tests that used to be stacked on the selector home page. Owns their lifecycle so switching tests
 * can only be started/stopped here and never by accidental touches on the hub.
 */
class StressLabActivity : AppCompatActivity() {

    private lateinit var cameraManager: CameraManager
    private lateinit var prefs: SelectionPrefs
    private val ui = Handler(Looper.getMainLooper())

    // Shared camera selector (VTS target / switch stress Camera A / burst camera)
    private lateinit var spinnerCameraId: Spinner
    private var cameraIds: List<String> = emptyList()

    // VTS stress card
    private lateinit var spinnerVtsFormat: Spinner
    private lateinit var txtVtsStatus: TextView
    private lateinit var progressVts: ProgressBar
    private lateinit var btnStartVts: Button
    private lateinit var btnLaunchVtsActivity: Button
    private var vtsLaunchPending = false

    // Camera switch stress card
    private lateinit var spinnerSwitchMode: Spinner
    private lateinit var lblCameraB: TextView
    private lateinit var spinnerCameraB: Spinner
    private lateinit var spinnerSwitchDelay: Spinner
    private lateinit var spinnerSwitchCycles: Spinner
    private lateinit var switchSyncSwitch: Switch
    private lateinit var txtSwitchStats: TextView
    private lateinit var btnStartSwitchStress: Button
    private var switchStressTester: CameraSwitchStressTester? = null

    // Burst capture card
    private lateinit var spinnerCaptureTemplate: Spinner
    private lateinit var spinnerBurstCount: Spinner
    private lateinit var spinnerBurstInterval: Spinner
    private lateinit var switchWithRepeating: Switch
    private lateinit var txtBurstTarget: TextView
    private lateinit var btnRunBurst: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_stress_lab)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        prefs = SelectionPrefs(this)

        spinnerCameraId = findViewById(R.id.spinner_stress_camera_id)

        spinnerVtsFormat = findViewById(R.id.spinner_vts_format)
        txtVtsStatus = findViewById(R.id.txt_vts_status)
        progressVts = findViewById(R.id.progress_vts)
        btnStartVts = findViewById(R.id.btn_start_vts)
        btnLaunchVtsActivity = findViewById(R.id.btn_launch_vts_activity)

        spinnerSwitchMode = findViewById(R.id.spinner_switch_mode)
        lblCameraB = findViewById(R.id.lbl_camera_b)
        spinnerCameraB = findViewById(R.id.spinner_camera_b)
        spinnerSwitchDelay = findViewById(R.id.spinner_switch_delay)
        spinnerSwitchCycles = findViewById(R.id.spinner_switch_cycles)
        switchSyncSwitch = findViewById(R.id.switch_sync_switch)
        txtSwitchStats = findViewById(R.id.txt_switch_stats)
        btnStartSwitchStress = findViewById(R.id.btn_start_switch_stress)

        spinnerCaptureTemplate = findViewById(R.id.spinner_capture_template)
        spinnerBurstCount = findViewById(R.id.spinner_burst_count)
        spinnerBurstInterval = findViewById(R.id.spinner_burst_interval)
        switchWithRepeating = findViewById(R.id.switch_with_repeating)
        txtBurstTarget = findViewById(R.id.txt_burst_target)
        btnRunBurst = findViewById(R.id.btn_run_burst)

        setupCardTestOptions()
        setupListeners()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            loadCameras()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 200)
        }
    }

    private fun setupListeners() {
        val runVtsAction = View.OnClickListener {
            val selectedCameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
            val formatOverride = when (spinnerVtsFormat.selectedItemPosition) {
                1 -> ImageFormat.RAW_SENSOR
                2 -> ImageFormat.YUV_420_888
                3 -> 0x36
                4 -> ImageFormat.JPEG_R
                else -> null
            }
            vtsLaunchPending = true
            txtVtsStatus.text = "Status: VTS stress launched on Camera $selectedCameraId — check Camera View for the PASS/FAIL report."
            progressVts.visibility = View.VISIBLE
            startActivity(Intent(this, MainActivity::class.java).apply {
                putExtra("camera_id", selectedCameraId)
                putExtra("run_vts_stress", true)
                formatOverride?.let { putExtra("vts_format", it) }
            })
        }
        btnStartVts.setOnClickListener(runVtsAction)
        btnLaunchVtsActivity.setOnClickListener(runVtsAction)

        btnStartSwitchStress.setOnClickListener { toggleSwitchStressTest() }
        btnRunBurst.setOnClickListener { launchBurstCaptureTest() }
    }

    private fun setupCardTestOptions() {
        // VTS format options
        spinnerVtsFormat.adapter = adapterOf(listOf(
            "Auto Standard (RAW16 + YUV, or YUV+P010 on Cam 5)",
            "RAW_SENSOR (RAW16 / 0x20)",
            "YUV_420_888 (0x23)",
            "YCBCR_P010 (10-bit HDR / 0x36)",
            "JPEG_R (Ultra HDR / 0x1005)"
        ))

        // Switch stress options
        spinnerSwitchMode.adapter = adapterOf(listOf(
            "Single Camera Repeat (Open/Close)",
            "Dual Camera Alternating Switch (A ⇄ B)"
        ))
        spinnerSwitchMode.onItemSelectedListener = onSelected { pos ->
            val isDual = (pos == 1)
            lblCameraB.visibility = if (isDual) View.VISIBLE else View.GONE
            spinnerCameraB.visibility = if (isDual) View.VISIBLE else View.GONE
        }

        spinnerSwitchDelay.adapter = adapterOf(listOf("200ms", "500ms", "1000ms", "2000ms"))
        spinnerSwitchDelay.setSelection(1) // Default 500ms

        spinnerSwitchCycles.adapter = adapterOf(listOf("20 Cycles", "50 Cycles", "100 Cycles", "Continuous (∞)"))
        spinnerSwitchCycles.setSelection(1) // Default 50 Cycles

        // Burst options
        spinnerCaptureTemplate.adapter = adapterOf(listOf(
            "STILL_CAPTURE (Photo Template)",
            "VIDEO_SNAPSHOT (Recording Snapshot Template)"
        ))
        spinnerBurstCount.adapter = adapterOf(listOf("1 Shot", "3 Shots", "5 Shots", "10 Shots", "20 Shots"))
        spinnerBurstCount.setSelection(2) // Default 5 shots

        spinnerBurstInterval.adapter = adapterOf(listOf("0ms (Immediate Burst)", "100ms", "200ms", "500ms", "1000ms"))
        spinnerBurstInterval.setSelection(2) // Default 200ms
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 200 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) loadCameras()
        else Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        if (vtsLaunchPending) {
            vtsLaunchPending = false
            progressVts.visibility = View.GONE
        }
        updateBurstTarget()
    }

    override fun onDestroy() {
        switchStressTester?.stop()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------- Camera list ----------

    private fun loadCameras() {
        cameraIds = try {
            cameraManager.cameraIdList.toList()
        } catch (e: Exception) {
            emptyList()
        }
        if (cameraIds.isEmpty()) {
            Toast.makeText(this, "No cameras available for stress tests.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = cameraIds.map { id ->
            val c = cameraManager.getCameraCharacteristics(id)
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN"
            }
            val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                else -> "UNKNOWN"
            }
            "ID: $id ($facing, $level)"
        }
        spinnerCameraId.adapter = adapterOf(labels)
        spinnerCameraB.adapter = adapterOf(labels)
        if (cameraIds.size > 1) spinnerCameraB.setSelection(1)
        prefs.lastCameraId?.let { id -> cameraIds.indexOf(id).takeIf { it >= 0 }?.let { spinnerCameraId.setSelection(it) } }
        spinnerCameraId.onItemSelectedListener = onSelected { updateBurstTarget() }
        updateBurstTarget()
    }

    private fun updateBurstTarget() {
        if (!::txtBurstTarget.isInitialized || cameraIds.isEmpty()) return
        val cameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
        val saved = prefs.load(cameraId)
        txtBurstTarget.text = if (saved != null) {
            "Burst target: Camera $cameraId · saved combo ${saved.combo.toItsString()}"
        } else {
            "Burst target: Camera $cameraId · legacy preview+capture session (open a combo in HAL Combo Explorer to save one)"
        }
    }

    // ---------- VTS stress ----------

    // VTS runs in MainActivity via run_vts_stress=true; the card owns launch + progress state.

    // ---------- Camera switch stress ----------

    private fun toggleSwitchStressTest() {
        val tester = switchStressTester
        if (tester != null && tester.isRunning) {
            tester.stop()
            btnStartSwitchStress.text = "🔄 START SWITCH STRESS"
            txtSwitchStats.text = "${txtSwitchStats.text} · [STOPPED]"
            return
        }
        if (cameraIds.isEmpty()) {
            Toast.makeText(this, "Camera list is not ready yet.", Toast.LENGTH_SHORT).show()
            return
        }

        val isDual = spinnerSwitchMode.selectedItemPosition == 1
        val camA = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
        val camB = cameraIds.getOrNull(spinnerCameraB.selectedItemPosition) ?: "1"

        val delayMs = when (spinnerSwitchDelay.selectedItemPosition) {
            0 -> 200L
            1 -> 500L
            2 -> 1000L
            3 -> 2000L
            else -> 500L
        }

        val totalCycles = when (spinnerSwitchCycles.selectedItemPosition) {
            0 -> 20
            1 -> 50
            2 -> 100
            3 -> 0 // continuous
            else -> 50
        }

        val sync = switchSyncSwitch.isChecked

        val config = CameraSwitchStressTester.Config(
            mode = if (isDual) CameraSwitchStressTester.Mode.DUAL_SWITCH else CameraSwitchStressTester.Mode.SINGLE_CYCLE,
            cameraA = camA,
            cameraB = camB,
            delayMs = delayMs,
            totalCycles = totalCycles,
            syncSwitch = sync
        )

        val newTester = CameraSwitchStressTester(cameraManager, object : CameraSwitchStressTester.Listener {
            override fun onCycleStart(cycle: Int, total: Int, targetCameraId: String) {
                ui.post {
                    txtSwitchStats.text = "Cycle $cycle/${if (total > 0) total else "∞"}: Opening Cam $targetCameraId..."
                }
            }

            override fun onCycleSuccess(cycle: Int, total: Int, targetCameraId: String, openElapsedMs: Long) {
                ui.post {
                    txtSwitchStats.text = "Cycle $cycle/${if (total > 0) total else "∞"} | Cam $targetCameraId PASS (${openElapsedMs}ms)"
                }
            }

            override fun onCycleFailed(cycle: Int, total: Int, targetCameraId: String, errorMsg: String) {
                ui.post {
                    txtSwitchStats.text = "Cycle $cycle/${if (total > 0) total else "∞"} | Cam $targetCameraId FAIL ($errorMsg)"
                }
            }

            override fun onComplete(totalCycles: Int, passed: Int, failed: Int) {
                ui.post {
                    btnStartSwitchStress.text = "🔄 START SWITCH STRESS"
                    txtSwitchStats.text = "Completed: $totalCycles cycles | Pass: $passed | Fail: $failed"
                    Toast.makeText(this@StressLabActivity, "Switch stress complete: $passed/$totalCycles passed", Toast.LENGTH_LONG).show()
                }
            }
        })

        switchStressTester = newTester
        btnStartSwitchStress.text = "⏹ STOP STRESS TEST"
        newTester.start(config)
    }

    // ---------- Burst capture test ----------

    private fun launchBurstCaptureTest() {
        val cameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
        val isVideoSnapshot = (spinnerCaptureTemplate.selectedItemPosition == 1)
        val count = when (spinnerBurstCount.selectedItemPosition) {
            0 -> 1
            1 -> 3
            2 -> 5
            3 -> 10
            4 -> 20
            else -> 5
        }
        val intervalMs = when (spinnerBurstInterval.selectedItemPosition) {
            0 -> 0
            1 -> 100
            2 -> 200
            3 -> 500
            4 -> 1000
            else -> 200
        }
        val withRepeating = switchWithRepeating.isChecked
        val saved = prefs.load(cameraId)

        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", cameraId)
            saved?.let { s ->
                val combo = s.combo
                putExtra("combo_spec", combo.toSpecString())
                putExtra("fps_min", combo.fpsRange.lower)
                putExtra("fps_max", combo.fpsRange.upper)
                putExtra("eis_mode", combo.stabilizationMode)
                putExtra("hdr_profile", combo.dynamicRangeProfile)
                s.videoSize?.let {
                    putExtra("video_width", it.width)
                    putExtra("video_height", it.height)
                }
            }
            putExtra("burst_count", count)
            putExtra("burst_interval_ms", intervalMs)
            putExtra("burst_video_snapshot", isVideoSnapshot)
            putExtra("burst_with_repeating", withRepeating)
        })
    }

    // ---------- helpers ----------

    private fun adapterOf(items: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun onSelected(block: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = block(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
}
