package com.mingjw.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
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
import com.mingjw.camera.core.stress.AllCamerasSweepRunner
import com.mingjw.camera.core.stress.CameraSwitchStressTester
import com.mingjw.camera.core.stress.FlushStressCommand
import com.mingjw.camera.core.stress.FlushStressCycleResult
import com.mingjw.camera.core.stress.FlushStressResult
import com.mingjw.camera.core.stress.FlushStressSessionHost
import com.mingjw.camera.core.stress.StressReportManager
import com.mingjw.camera.core.stress.VtsSessionStressRunner
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * Reliability & Stress Lab: hosts VTS session stress, camera-switch stress, HAL flush / in-flight
 * stress and burst capture. Report-producing tests acquire a PARTIAL_WAKE_LOCK while running and
 * persist JSON/HTML/summary/logcat artifacts through [StressReportManager].
 */
class StressLabActivity : AppCompatActivity() {

    private data class FlushPreset(
        val label: String,
        val command: FlushStressCommand,
        val description: String
    )

    private companion object {
        const val REQUEST_PERMISSIONS = 200
        const val WAKE_LOCK_TAG = "MyCamera:StressLab"
        const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L
        const val PASS_TEXT_COLOR = 0xFF69F0AE.toInt()
        const val FAIL_TEXT_COLOR = 0xFFFF8A80.toInt()
        const val VTS_START_TINT = 0xFFD84315.toInt()
        const val SWITCH_START_TINT = 0xFF1565C0.toInt()
        const val SWEEP_START_TINT = 0xFF0277BD.toInt()
        const val STOP_TINT = 0xFFB71C1C.toInt()
        val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

        val FLUSH_PRESETS = listOf(
            FlushPreset(
                label = "TC1 · Abort + Repeating",
                command = FlushStressCommand(
                    cycles = 5000, intervalMs = 0, jitterMs = 20, tag = "TC1"
                ),
                description = "TC1: 5000× abortCaptures + immediate repeating (0ms + 0..20ms jitter)"
            ),
            FlushPreset(
                label = "TC2 · EV Sequence + Slow Flush",
                command = FlushStressCommand(
                    cycles = 20, intervalMs = 500, jitterMs = 0,
                    evList = listOf(0, -6, -12), evEvery = 1, tag = "TC2"
                ),
                description = "TC2: 20× EV [0,-6,-12] sequence + slow flush (500ms interval, no jitter)"
            ),
            FlushPreset(
                label = "TC3 · EV Sequence + Fast Abort",
                command = FlushStressCommand(
                    cycles = 5000, intervalMs = 0, jitterMs = 15,
                    evList = listOf(0, -6, -12, -18), evEvery = 1, tag = "TC3"
                ),
                description = "TC3: 5000× EV [0,-6,-12,-18] sequence + fast abort (0ms + 0..15ms jitter)"
            ),
            FlushPreset(
                label = "TC4 · In-flight Capture Abort",
                command = FlushStressCommand(
                    cycles = 1000, intervalMs = 50, jitterMs = 50, captureEvery = 3, tag = "TC4"
                ),
                description = "TC4: 1000× abort with a JPEG still in flight every 3 cycles (50ms + 0..50ms jitter)"
            )
        )
    }

    private lateinit var cameraManager: CameraManager
    private lateinit var prefs: SelectionPrefs
    private lateinit var reportManager: StressReportManager
    private val ui = Handler(Looper.getMainLooper())
    private val reportExecutor = Executors.newSingleThreadExecutor()
    @Volatile
    private var destroyed = false

    private lateinit var spinnerCameraId: Spinner
    private var cameraIds: List<String> = emptyList()

    // WakeLock state
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeTestCount = 0

    // VTS stress card
    private lateinit var spinnerVtsFormat: Spinner
    private lateinit var spinnerVtsCycles: Spinner
    private lateinit var txtVtsStatus: TextView
    private lateinit var progressVts: ProgressBar
    private lateinit var btnStartVts: Button
    private lateinit var btnLaunchVtsActivity: Button
    private lateinit var vtsReportBar: View
    private lateinit var txtVtsReportBanner: TextView
    private lateinit var txtVtsReportPath: TextView
    private lateinit var btnViewVtsReport: Button
    private lateinit var btnShareVtsReport: Button
    private var vtsRunner: VtsSessionStressRunner? = null
    private var vtsActive = false
    private var vtsStopRequested = false
    private var vtsReportSession: StressReportManager.ReportSession? = null
    private var lastVtsResult: StressReportManager.ReportResult? = null

    // Camera switch stress card
    private lateinit var spinnerSwitchMode: Spinner
    private lateinit var lblCameraB: TextView
    private lateinit var spinnerCameraB: Spinner
    private lateinit var spinnerSwitchDelay: Spinner
    private lateinit var spinnerSwitchCycles: Spinner
    private lateinit var switchSyncSwitch: Switch
    private lateinit var txtSwitchStats: TextView
    private lateinit var btnStartSwitchStress: Button
    private lateinit var switchReportBar: View
    private lateinit var txtSwitchReportBanner: TextView
    private lateinit var txtSwitchReportPath: TextView
    private lateinit var btnViewSwitchReport: Button
    private lateinit var btnShareSwitchReport: Button
    private var switchStressTester: CameraSwitchStressTester? = null
    private var switchActive = false
    private var switchStopRequested = false
    private var switchReportSession: StressReportManager.ReportSession? = null
    private var lastSwitchResult: StressReportManager.ReportResult? = null

    // HAL flush stress card
    private lateinit var spinnerFlushPreset: Spinner
    private lateinit var txtFlushPresetDesc: TextView
    private lateinit var editFlushCycles: EditText
    private lateinit var txtFlushStatus: TextView
    private lateinit var progressFlush: ProgressBar
    private lateinit var txtFlushLog: TextView
    private lateinit var btnStartFlush: Button
    private lateinit var btnStopFlush: Button
    private lateinit var flushReportBar: View
    private lateinit var txtFlushReportBanner: TextView
    private lateinit var txtFlushReportPath: TextView
    private lateinit var btnViewFlushReport: Button
    private lateinit var btnShareFlushReport: Button
    private var flushHost: FlushStressSessionHost? = null
    private var flushActive = false
    private var flushStopRequested = false
    private var flushReportSession: StressReportManager.ReportSession? = null
    private var lastFlushResult: StressReportManager.ReportResult? = null
    private val flushLogLock = Any()
    private val flushLogBuffer = ArrayDeque<String>()

    // Burst capture card
    private lateinit var spinnerCaptureTemplate: Spinner
    private lateinit var spinnerBurstCount: Spinner
    private lateinit var spinnerBurstInterval: Spinner
    private lateinit var switchWithRepeating: Switch
    private lateinit var txtBurstTarget: TextView
    private lateinit var btnRunBurst: Button

    // All-cameras & formats capture sweep card
    private lateinit var spinnerSweepFormatScope: Spinner
    private lateinit var txtSweepStatus: TextView
    private lateinit var progressSweep: ProgressBar
    private lateinit var txtSweepLog: TextView
    private lateinit var btnStartSweep: Button
    private lateinit var btnStopSweep: Button
    private lateinit var sweepReportBar: View
    private lateinit var txtSweepReportBanner: TextView
    private lateinit var txtSweepReportPath: TextView
    private lateinit var btnViewSweepReport: Button
    private lateinit var btnShareSweepReport: Button
    private var sweepRunner: AllCamerasSweepRunner? = null
    private var sweepActive = false
    private var sweepStopRequested = false
    private var lastSweepResult: StressReportManager.ReportResult? = null
    private val sweepLogLock = Any()
    private val sweepLogBuffer = ArrayDeque<String>()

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
        reportManager = StressReportManager(this)

        bindViews()
        setupCardTestOptions()
        setupListeners()
        updateCardControls()

        val missingPermissions = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missingPermissions.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPermissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (missingPermissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missingPermissions.toTypedArray(), REQUEST_PERMISSIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            loadCameras()
        }
    }

    private fun bindViews() {
        spinnerCameraId = findViewById(R.id.spinner_stress_camera_id)

        spinnerVtsFormat = findViewById(R.id.spinner_vts_format)
        spinnerVtsCycles = findViewById(R.id.spinner_vts_cycles)
        txtVtsStatus = findViewById(R.id.txt_vts_status)
        progressVts = findViewById(R.id.progress_vts)
        btnStartVts = findViewById(R.id.btn_start_vts)
        btnLaunchVtsActivity = findViewById(R.id.btn_launch_vts_activity)
        vtsReportBar = findViewById(R.id.vts_report_bar)
        txtVtsReportBanner = findViewById(R.id.txt_vts_report_banner)
        txtVtsReportPath = findViewById(R.id.txt_vts_report_path)
        btnViewVtsReport = findViewById(R.id.btn_view_vts_report)
        btnShareVtsReport = findViewById(R.id.btn_share_vts_report)

        spinnerSwitchMode = findViewById(R.id.spinner_switch_mode)
        lblCameraB = findViewById(R.id.lbl_camera_b)
        spinnerCameraB = findViewById(R.id.spinner_camera_b)
        spinnerSwitchDelay = findViewById(R.id.spinner_switch_delay)
        spinnerSwitchCycles = findViewById(R.id.spinner_switch_cycles)
        switchSyncSwitch = findViewById(R.id.switch_sync_switch)
        txtSwitchStats = findViewById(R.id.txt_switch_stats)
        btnStartSwitchStress = findViewById(R.id.btn_start_switch_stress)
        switchReportBar = findViewById(R.id.switch_report_bar)
        txtSwitchReportBanner = findViewById(R.id.txt_switch_report_banner)
        txtSwitchReportPath = findViewById(R.id.txt_switch_report_path)
        btnViewSwitchReport = findViewById(R.id.btn_view_switch_report)
        btnShareSwitchReport = findViewById(R.id.btn_share_switch_report)

        spinnerFlushPreset = findViewById(R.id.spinner_flush_preset)
        txtFlushPresetDesc = findViewById(R.id.txt_flush_preset_desc)
        editFlushCycles = findViewById(R.id.edit_flush_cycles)
        txtFlushStatus = findViewById(R.id.txt_flush_status)
        progressFlush = findViewById(R.id.progress_flush)
        txtFlushLog = findViewById(R.id.txt_flush_log)
        btnStartFlush = findViewById(R.id.btn_start_flush)
        btnStopFlush = findViewById(R.id.btn_stop_flush)
        flushReportBar = findViewById(R.id.flush_report_bar)
        txtFlushReportBanner = findViewById(R.id.txt_flush_report_banner)
        txtFlushReportPath = findViewById(R.id.txt_flush_report_path)
        btnViewFlushReport = findViewById(R.id.btn_view_flush_report)
        btnShareFlushReport = findViewById(R.id.btn_share_flush_report)

        spinnerCaptureTemplate = findViewById(R.id.spinner_capture_template)
        spinnerBurstCount = findViewById(R.id.spinner_burst_count)
        spinnerBurstInterval = findViewById(R.id.spinner_burst_interval)
        switchWithRepeating = findViewById(R.id.switch_with_repeating)
        txtBurstTarget = findViewById(R.id.txt_burst_target)
        btnRunBurst = findViewById(R.id.btn_run_burst)

        spinnerSweepFormatScope = findViewById(R.id.spinner_sweep_format_scope)
        txtSweepStatus = findViewById(R.id.txt_sweep_status)
        progressSweep = findViewById(R.id.progress_sweep)
        txtSweepLog = findViewById(R.id.txt_sweep_log)
        btnStartSweep = findViewById(R.id.btn_start_sweep)
        btnStopSweep = findViewById(R.id.btn_stop_sweep)
        sweepReportBar = findViewById(R.id.sweep_report_bar)
        txtSweepReportBanner = findViewById(R.id.txt_sweep_report_banner)
        txtSweepReportPath = findViewById(R.id.txt_sweep_report_path)
        btnViewSweepReport = findViewById(R.id.btn_view_sweep_report)
        btnShareSweepReport = findViewById(R.id.btn_share_sweep_report)
    }

    private fun setupListeners() {
        btnStartVts.setOnClickListener { toggleVtsStressTest() }
        btnLaunchVtsActivity.setOnClickListener { launchCameraView() }
        btnStartSwitchStress.setOnClickListener { toggleSwitchStressTest() }
        btnStartFlush.setOnClickListener { startFlushStressTest() }
        btnStopFlush.setOnClickListener { stopFlushStressTest() }
        btnRunBurst.setOnClickListener { launchBurstCaptureTest() }
        btnStartSweep.setOnClickListener { startAllCamerasSweep() }
        btnStopSweep.setOnClickListener { stopAllCamerasSweep() }

        btnViewVtsReport.setOnClickListener { lastVtsResult?.let { openReportDirectory(it) } }
        btnShareVtsReport.setOnClickListener { lastVtsResult?.let { shareReport(it) } }
        btnViewSwitchReport.setOnClickListener { lastSwitchResult?.let { openReportDirectory(it) } }
        btnShareSwitchReport.setOnClickListener { lastSwitchResult?.let { shareReport(it) } }
        btnViewFlushReport.setOnClickListener { lastFlushResult?.let { openReportDirectory(it) } }
        btnShareFlushReport.setOnClickListener { lastFlushResult?.let { shareReport(it) } }
        btnViewSweepReport.setOnClickListener { lastSweepResult?.let { openSweepReport(it) } }
        btnShareSweepReport.setOnClickListener { lastSweepResult?.let { shareReport(it) } }
    }

    private fun setupCardTestOptions() {
        spinnerVtsFormat.adapter = adapterOf(listOf(
            "Auto Standard (RAW16 + YUV, or YUV+P010 on Cam 5)",
            "RAW_SENSOR (RAW16 / 0x20)",
            "YUV_420_888 (0x23)",
            "YCBCR_P010 (10-bit HDR / 0x36)",
            "JPEG_R (Ultra HDR / 0x1005)"
        ))
        spinnerVtsCycles.adapter = adapterOf(listOf("10 Cycles", "20 Cycles", "50 Cycles", "100 Cycles"))
        spinnerVtsCycles.setSelection(1)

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
        spinnerSwitchDelay.setSelection(1)
        spinnerSwitchCycles.adapter = adapterOf(listOf("20 Cycles", "50 Cycles", "100 Cycles", "Continuous (∞)"))
        spinnerSwitchCycles.setSelection(1)

        spinnerFlushPreset.adapter = adapterOf(FLUSH_PRESETS.map { it.label })
        spinnerFlushPreset.onItemSelectedListener = onSelected { pos -> applyFlushPreset(pos) }
        applyFlushPreset(0)

        spinnerCaptureTemplate.adapter = adapterOf(listOf(
            "STILL_CAPTURE (Photo Template)",
            "VIDEO_SNAPSHOT (Recording Snapshot Template)"
        ))
        spinnerBurstCount.adapter = adapterOf(listOf("1 Shot", "3 Shots", "5 Shots", "10 Shots", "20 Shots"))
        spinnerBurstCount.setSelection(2)
        spinnerBurstInterval.adapter = adapterOf(listOf("0ms (Immediate Burst)", "100ms", "200ms", "500ms", "1000ms"))
        spinnerBurstInterval.setSelection(2)

        spinnerSweepFormatScope.adapter = adapterOf(
            AllCamerasSweepRunner.SweepFormatScope.values().map { it.label }
        )
        spinnerSweepFormatScope.setSelection(0)
    }

    private fun applyFlushPreset(position: Int) {
        val preset = FLUSH_PRESETS.getOrNull(position) ?: FLUSH_PRESETS.first()
        txtFlushPresetDesc.text = preset.description
        editFlushCycles.setText(preset.command.cycles.toString())
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        val cameraIndex = permissions.indexOf(Manifest.permission.CAMERA)
        val storageIndex = permissions.indexOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val cameraGranted = cameraIndex < 0 || grantResults.getOrNull(cameraIndex) == PackageManager.PERMISSION_GRANTED
        if (cameraGranted) {
            if (cameraIds.isEmpty()) loadCameras()
        } else {
            Toast.makeText(this, "Camera permission is required for stress tests.", Toast.LENGTH_LONG).show()
        }
        if (storageIndex >= 0 && grantResults.getOrNull(storageIndex) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Storage permission denied; reports will use app-specific storage.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!vtsActive) progressVts.visibility = View.GONE
        if (!sweepActive) progressSweep.visibility = View.GONE
        updateBurstTarget()
    }

    override fun onDestroy() {
        destroyed = true
        switchActive = false
        vtsActive = false
        flushActive = false
        sweepActive = false
        switchStressTester?.stop()
        vtsRunner?.stop("Activity destroyed")
        flushHost?.stop("Activity destroyed")
        sweepRunner?.stop("Activity destroyed")
        sweepRunner = null
        submitAbortedReportForDestroy(switchReportSession, "Activity destroyed")
        submitAbortedReportForDestroy(vtsReportSession, "Activity destroyed")
        submitAbortedReportForDestroy(flushReportSession, "Activity destroyed")
        switchReportSession = null
        vtsReportSession = null
        flushReportSession = null
        releaseWakeLockNow()
        ui.removeCallbacksAndMessages(null)
        reportExecutor.shutdown()
        super.onDestroy()
    }

    // ---------- Camera list ----------

    private fun loadCameras() {
        cameraIds = try {
            cameraManager.cameraIdList.toList()
        } catch (_: Exception) {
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
        prefs.lastCameraId?.let { id ->
            cameraIds.indexOf(id).takeIf { it >= 0 }?.let { spinnerCameraId.setSelection(it) }
        }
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

    // ---------- WakeLock ----------

    private fun acquireWakeLockForTest() {
        activeTestCount++
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    private fun releaseWakeLockForTest() {
        activeTestCount = (activeTestCount - 1).coerceAtLeast(0)
        if (activeTestCount == 0) releaseWakeLockNow()
    }

    private fun releaseWakeLockNow() {
        activeTestCount = 0
        val held = wakeLock
        wakeLock = null
        try {
            if (held?.isHeld == true) held.release()
        } catch (_: Throwable) {
            // A timeout or Activity teardown may have already released it.
        }
    }

    // ---------- Report UI helpers ----------

    private fun hideReportBar(bar: View) {
        bar.visibility = View.GONE
    }

    private fun showReportBar(
        bar: View,
        banner: TextView,
        path: TextView,
        result: StressReportManager.ReportResult,
        testLabel: String
    ) {
        val passed = result.status == "PASSED"
        bar.setBackgroundResource(if (passed) R.drawable.bg_report_pass else R.drawable.bg_report_fail)
        bar.visibility = View.VISIBLE
        banner.setTextColor(if (passed) PASS_TEXT_COLOR else FAIL_TEXT_COLOR)
        banner.text = when (result.status) {
            "PASSED" -> "✓ 测试通过 · PASSED · ${result.passed}/${result.totalCycles} · ${result.successRate}"
            "ABORTED" -> "⏹ 测试中止 · ABORTED · ${result.passed}/${result.totalCycles} · ${result.successRate}"
            else -> "✕ 发现失败 · FAILED · ${result.failed}/${result.totalCycles} failed · ${result.successRate}"
        }
        val files = buildList {
            add(result.reportHtml.name)
            add(result.reportJson.name)
            add(result.summaryTxt.name)
            result.failureLogcat?.let { add(it.name) }
        }.joinToString(" · ")
        path.text = "📄 ${result.directory.absolutePath}\n$files"
        Toast.makeText(
            this,
            "$testLabel report saved to ${result.reportHtml.absolutePath}",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun openReportDirectory(result: StressReportManager.ReportResult) {
        try {
            startActivity(reportManager.createOpenDirectoryIntent(this, result))
        } catch (_: Throwable) {
            try {
                startActivity(reportManager.createOpenHtmlIntent(this, result))
            } catch (_: Throwable) {
                Toast.makeText(this, "Report folder: ${result.directory.absolutePath}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun shareReport(result: StressReportManager.ReportResult) {
        try {
            reportManager.shareReport(this, result)
        } catch (t: Throwable) {
            Toast.makeText(this, "Unable to share report: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun finishReportAsync(
        session: StressReportManager.ReportSession,
        aborted: Boolean,
        reason: String?,
        onReady: (StressReportManager.ReportResult?, Throwable?) -> Unit
    ) {
        try {
            reportExecutor.execute {
                val (result, failure) = try {
                    reportManager.finishReport(session, aborted = aborted, abortReason = reason) to null
                } catch (t: Throwable) {
                    null to t
                }
                if (!destroyed) {
                    ui.post {
                        if (!destroyed) onReady(result, failure)
                    }
                }
            }
        } catch (t: Throwable) {
            if (!destroyed) onReady(null, t)
        }
    }

    private fun submitAbortedReportForDestroy(session: StressReportManager.ReportSession?, reason: String) {
        if (session == null) return
        try {
            reportExecutor.execute {
                runCatching { reportManager.finishReport(session, aborted = true, abortReason = reason) }
            }
        } catch (_: Throwable) {
            // Executor already shut down; nothing else to do during teardown.
        }
    }

    private fun updateCardControls() {
        val busy = vtsActive || switchActive || flushActive || sweepActive
        btnRunBurst.isEnabled = !busy
        btnLaunchVtsActivity.isEnabled = !busy
        btnStartVts.isEnabled = !switchActive && !flushActive && !sweepActive
        btnStartSwitchStress.isEnabled = !vtsActive && !flushActive && !sweepActive
        btnStartFlush.isEnabled = !vtsActive && !switchActive && !sweepActive
        btnStopFlush.isEnabled = flushActive
        btnStartSweep.isEnabled = !busy
        btnStopSweep.isEnabled = sweepActive
    }

    // ---------- VTS Rapid Session Stress ----------

    private fun toggleVtsStressTest() {
        if (vtsActive) {
            vtsStopRequested = true
            vtsRunner?.stop("Manually stopped")
            btnStartVts.isEnabled = false
            txtVtsStatus.text = "Status: Stopping VTS session stress..."
            return
        }
        if (switchActive || flushActive || sweepActive) return
        if (cameraIds.isEmpty()) {
            Toast.makeText(this, "Camera list is not ready yet.", Toast.LENGTH_SHORT).show()
            return
        }
        val cameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
        val formatOverride = when (spinnerVtsFormat.selectedItemPosition) {
            1 -> ImageFormat.RAW_SENSOR
            2 -> ImageFormat.YUV_420_888
            3 -> 0x36
            4 -> ImageFormat.JPEG_R
            else -> null
        }
        val totalCycles = when (spinnerVtsCycles.selectedItemPosition) {
            0 -> 10
            1 -> 20
            2 -> 50
            3 -> 100
            else -> 20
        }
        val formatLabel = when (formatOverride) {
            null -> "Auto (RAW+YUV, or YUV+P010 on camera 5)"
            ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
            ImageFormat.YUV_420_888 -> "YUV_420_888"
            0x36 -> "YCBCR_P010"
            ImageFormat.JPEG_R -> "JPEG_R"
            else -> "0x${Integer.toHexString(formatOverride)}"
        }
        val config = VtsSessionStressRunner.Config(
            totalCycles = totalCycles,
            formatOverride = formatOverride
        )
        val session = reportManager.startReport(
            "VtsSessionStress",
            linkedMapOf(
                "cameraId" to cameraId,
                "cycles" to totalCycles,
                "format" to formatLabel,
                "operation" to "Session create+destroy"
            )
        )
        vtsReportSession = session
        lastVtsResult = null
        vtsActive = true
        vtsStopRequested = false
        acquireWakeLockForTest()
        hideReportBar(vtsReportBar)
        btnStartVts.text = "⏹ STOP VTS TEST"
        btnStartVts.backgroundTintList = ColorStateList.valueOf(STOP_TINT)
        progressVts.visibility = View.VISIBLE
        progressVts.isIndeterminate = false
        progressVts.max = totalCycles
        progressVts.progress = 0
        txtVtsStatus.text = "Status: Starting $totalCycles session cycles on Camera $cameraId..."
        updateCardControls()

        val runner = VtsSessionStressRunner(
            cameraManager = cameraManager,
            cameraId = cameraId,
            callback = object : VtsSessionStressRunner.Callback {
                override fun onStatus(message: String) {
                    ui.post { if (vtsActive && !destroyed) txtVtsStatus.text = "Status: $message" }
                }

                override fun onCycle(cycle: VtsSessionStressRunner.CycleResult) {
                    reportManager.recordCycle(
                        session = session,
                        cycle = cycle.cycle,
                        cameraId = cameraId,
                        elapsedMs = cycle.totalElapsedMs,
                        isSuccess = cycle.success,
                        errorMsg = cycle.errorMsg,
                        operation = "Session ${cycle.formatName}",
                        detail = "create=${cycle.createElapsedMs}ms destroy=${cycle.destroyElapsedMs}ms ${cycle.width}x${cycle.height}"
                    )
                    ui.post {
                        if (vtsActive && !destroyed) {
                            progressVts.progress = cycle.cycle
                            txtVtsStatus.text = "Status: Cycle ${cycle.cycle}/$totalCycles · ${cycle.formatName} " +
                                "${cycle.width}x${cycle.height} · create ${cycle.createElapsedMs}ms · " +
                                "destroy ${cycle.destroyElapsedMs}ms · ${if (cycle.success) "PASS" else "FAIL"}"
                        }
                    }
                }

                override fun onFinished(result: VtsSessionStressRunner.Result) {
                    ui.post { handleVtsFinished(result) }
                }
            }
        )
        vtsRunner = runner
        try {
            runner.start(config)
        } catch (t: Throwable) {
            handleVtsFinished(
                VtsSessionStressRunner.Result(
                    cameraId = cameraId,
                    config = config,
                    cycles = emptyList(),
                    aborted = true,
                    abortReason = null,
                    setupError = "${t.javaClass.simpleName}: ${t.message ?: "failed to start"}"
                )
            )
        }
    }

    private fun handleVtsFinished(result: VtsSessionStressRunner.Result) {
        if (!vtsActive) return
        vtsActive = false
        vtsRunner = null
        val stopRequested = vtsStopRequested
        vtsStopRequested = false
        val session = vtsReportSession
        vtsReportSession = null
        val aborted = result.aborted || stopRequested || result.abortReason != null
        val reason = result.abortReason
            ?: if (stopRequested) "Manually stopped" else if (aborted) result.setupError else null
        if (session != null && result.setupError != null) {
            reportManager.recordCycle(
                session = session,
                cycle = (result.cycles.size + 1).coerceAtLeast(1),
                cameraId = result.cameraId,
                elapsedMs = 0L,
                isSuccess = false,
                errorMsg = result.setupError,
                operation = "Setup"
            )
        }
        releaseWakeLockForTest()
        btnStartVts.text = "⚡ START VTS TEST"
        btnStartVts.backgroundTintList = ColorStateList.valueOf(VTS_START_TINT)
        btnStartVts.isEnabled = true
        progressVts.visibility = View.GONE
        updateCardControls()
        if (session == null) return

        finishReportAsync(session, aborted = aborted, reason = reason) { ready, error ->
            if (ready != null) {
                lastVtsResult = ready
                showReportBar(vtsReportBar, txtVtsReportBanner, txtVtsReportPath, ready, "VTS session stress")
                txtVtsStatus.text = "Completed: ${ready.passed}/${ready.totalCycles} cycles passed · ${ready.status} · " +
                    "${ready.directory.absolutePath}"
            } else {
                txtVtsStatus.text = "Status: Report generation failed: ${error?.message ?: "unknown error"}"
                Toast.makeText(this, "VTS report generation failed: ${error?.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun launchCameraView() {
        val selectedCameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", selectedCameraId)
        })
    }

    // ---------- Camera switch stress ----------

    private fun toggleSwitchStressTest() {
        val tester = switchStressTester
        if (switchActive && tester != null) {
            switchStopRequested = true
            tester.stop()
            btnStartSwitchStress.isEnabled = false
            txtSwitchStats.text = "${txtSwitchStats.text} · [STOPPING...]"
            return
        }
        if (vtsActive || flushActive || sweepActive) return
        if (cameraIds.isEmpty()) {
            Toast.makeText(this, "Camera list is not ready yet.", Toast.LENGTH_SHORT).show()
            return
        }

        val isDual = spinnerSwitchMode.selectedItemPosition == 1
        val mode = if (isDual) CameraSwitchStressTester.Mode.DUAL_SWITCH else CameraSwitchStressTester.Mode.SINGLE_CYCLE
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
            mode = mode,
            cameraA = camA,
            cameraB = camB,
            delayMs = delayMs,
            totalCycles = totalCycles,
            syncSwitch = sync
        )
        val session = reportManager.startReport(
            "CameraSwitchStress",
            linkedMapOf(
                "mode" to mode.name,
                "cameraA" to camA,
                "cameraB" to camB,
                "cycles" to totalCycles,
                "delayMs" to delayMs,
                "syncSwitch" to sync
            )
        )
        switchReportSession = session
        lastSwitchResult = null
        switchActive = true
        switchStopRequested = false
        acquireWakeLockForTest()
        hideReportBar(switchReportBar)
        btnStartSwitchStress.text = "⏹ STOP STRESS TEST"
        btnStartSwitchStress.backgroundTintList = ColorStateList.valueOf(STOP_TINT)
        btnStartSwitchStress.isEnabled = true
        txtSwitchStats.text = "Starting ${if (isDual) "dual switch" else "single camera"} stress on Cam $camA" +
            (if (isDual) " ⇄ $camB" else "") + "..."
        updateCardControls()

        val newTester = CameraSwitchStressTester(
            cameraManager = cameraManager,
            listener = object : CameraSwitchStressTester.Listener {
                override fun onCycleStart(cycle: Int, total: Int, targetCameraId: String) {
                    ui.post {
                        if (switchActive && !destroyed) {
                            txtSwitchStats.text = "Cycle $cycle/${if (total > 0) total else "∞"}: Opening Cam $targetCameraId..."
                        }
                    }
                }

                override fun onCycleSuccess(cycle: Int, total: Int, targetCameraId: String, openElapsedMs: Long) {
                    reportManager.recordCycle(
                        session = session,
                        cycle = cycle,
                        cameraId = targetCameraId,
                        elapsedMs = openElapsedMs,
                        isSuccess = true,
                        operation = "Open"
                    )
                    ui.post {
                        if (switchActive && !destroyed) {
                            txtSwitchStats.text = "Cycle $cycle/${if (total > 0) total else "∞"} | " +
                                "Cam $targetCameraId PASS (${openElapsedMs}ms)"
                        }
                    }
                }

                override fun onCycleFailed(cycle: Int, total: Int, targetCameraId: String, errorMsg: String) {
                    onCycleFailed(
                        cycle, total, targetCameraId, errorMsg,
                        CameraSwitchStressTester.OPEN_TIMEOUT_MS
                    )
                }

                override fun onCycleFailed(
                    cycle: Int,
                    total: Int,
                    targetCameraId: String,
                    errorMsg: String,
                    openElapsedMs: Long
                ) {
                    reportManager.recordCycle(
                        session = session,
                        cycle = cycle,
                        cameraId = targetCameraId,
                        elapsedMs = openElapsedMs,
                        isSuccess = false,
                        errorMsg = errorMsg,
                        operation = "Open"
                    )
                    ui.post {
                        if (switchActive && !destroyed) {
                            txtSwitchStats.text = "Cycle $cycle/${if (total > 0) total else "∞"} | " +
                                "Cam $targetCameraId FAIL ($errorMsg)"
                        }
                    }
                }

                override fun onComplete(totalCycles: Int, passed: Int, failed: Int) {
                    ui.post { handleSwitchFinished(totalCycles, passed, failed) }
                }
            }
        )
        switchStressTester = newTester
        try {
            newTester.start(config)
        } catch (t: Throwable) {
            newTester.stop()
            reportManager.recordCycle(
                session = session,
                cycle = 1,
                cameraId = camA,
                elapsedMs = 0L,
                isSuccess = false,
                errorMsg = "${t.javaClass.simpleName}: ${t.message ?: "failed to start"}",
                operation = "Start"
            )
            switchStopRequested = true
            handleSwitchFinished(1, 0, 1)
        }
    }

    private fun handleSwitchFinished(totalCycles: Int, passed: Int, failed: Int) {
        if (!switchActive) return
        switchActive = false
        switchStressTester = null
        val aborted = switchStopRequested
        switchStopRequested = false
        val session = switchReportSession
        switchReportSession = null
        releaseWakeLockForTest()
        btnStartSwitchStress.text = "🔄 START SWITCH STRESS"
        btnStartSwitchStress.backgroundTintList = ColorStateList.valueOf(SWITCH_START_TINT)
        btnStartSwitchStress.isEnabled = true
        updateCardControls()
        txtSwitchStats.text = "Completed: $totalCycles cycles | Pass: $passed | Fail: $failed" +
            if (aborted) " · ABORTED" else ""
        if (session == null) return

        finishReportAsync(
            session = session,
            aborted = aborted,
            reason = if (aborted) "Manually stopped" else null
        ) { ready, error ->
            if (ready != null) {
                lastSwitchResult = ready
                showReportBar(switchReportBar, txtSwitchReportBanner, txtSwitchReportPath, ready, "Switch stress")
                txtSwitchStats.text = "${txtSwitchStats.text} · ${ready.status} ${ready.successRate} · ${ready.directory.absolutePath}"
            } else {
                txtSwitchStats.text = "${txtSwitchStats.text} · Report failed: ${error?.message ?: "unknown error"}"
                Toast.makeText(this, "Switch report generation failed: ${error?.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- HAL Flush & In-flight Stress ----------

    private fun startFlushStressTest() {
        if (flushActive || vtsActive || switchActive || sweepActive) return
        if (cameraIds.isEmpty()) {
            Toast.makeText(this, "Camera list is not ready yet.", Toast.LENGTH_SHORT).show()
            return
        }
        val preset = FLUSH_PRESETS.getOrNull(spinnerFlushPreset.selectedItemPosition) ?: FLUSH_PRESETS.first()
        val cycles = editFlushCycles.text.toString().trim().toIntOrNull()
            ?.coerceIn(1, 100_000) ?: preset.command.cycles
        editFlushCycles.setText(cycles.toString())
        val cmd = preset.command.copy(cycles = cycles)
        val cameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"

        val session = reportManager.startReport(
            "FlushStress",
            linkedMapOf(
                "preset" to cmd.tag,
                "description" to preset.description,
                "cameraId" to cameraId,
                "cycles" to cmd.cycles,
                "intervalMs" to cmd.intervalMs,
                "jitterMs" to cmd.jitterMs,
                "evList" to cmd.evList.joinToString(",").ifEmpty { "-" },
                "evEvery" to cmd.evEvery,
                "captureEvery" to cmd.captureEvery,
                "runner" to "FlushStressRunner"
            )
        )
        flushReportSession = session
        lastFlushResult = null
        flushActive = true
        flushStopRequested = false
        acquireWakeLockForTest()
        hideReportBar(flushReportBar)
        synchronized(flushLogLock) { flushLogBuffer.clear() }
        txtFlushLog.text = "Flush log will appear here..."
        txtFlushStatus.text = "Status: Starting ${cmd.tag} on Camera $cameraId..."
        progressFlush.visibility = View.VISIBLE
        progressFlush.max = cmd.cycles
        progressFlush.progress = 0
        spinnerFlushPreset.isEnabled = false
        editFlushCycles.isEnabled = false
        btnStopFlush.isEnabled = true
        updateCardControls()
        appendFlushLog("START ${cmd.tag} camera=$cameraId ${cmd.describe()}")

        val host = FlushStressSessionHost(
            cameraManager = cameraManager,
            cameraId = cameraId,
            cmd = cmd,
            listener = object : FlushStressSessionHost.Listener {
                override fun onStatus(message: String) {
                    ui.post {
                        if (flushActive && !destroyed) {
                            txtFlushStatus.text = "Status: $message"
                            appendFlushLog(message)
                        }
                    }
                }

                override fun onCycle(cycle: FlushStressCycleResult) {
                    reportManager.recordCycle(
                        session = session,
                        cycle = cycle.cycle,
                        cameraId = cameraId,
                        elapsedMs = cycle.elapsedMs,
                        isSuccess = cycle.success,
                        errorMsg = cycle.errorMsg,
                        operation = cmd.tag,
                        detail = "abort=${cycle.abortElapsedMs}ms"
                    )
                    ui.post {
                        if (flushActive && !destroyed) {
                            val resultText = if (cycle.success) "PASS" else "FAIL"
                            val errorText = cycle.errorMsg?.let { " · $it" }.orEmpty()
                            appendFlushLog(
                                "cycle ${cycle.cycle}/${cmd.cycles} $resultText · elapsed=${cycle.elapsedMs}ms · " +
                                    "abort=${cycle.abortElapsedMs}ms$errorText"
                            )
                        }
                    }
                }

                override fun onProgress(
                    cycle: Int,
                    total: Int,
                    frames: Long,
                    repeatLost: Long,
                    abortElapsedMs: Long
                ) {
                    ui.post {
                        if (flushActive && !destroyed) {
                            progressFlush.max = total.coerceAtLeast(1)
                            progressFlush.progress = cycle
                            txtFlushStatus.text = "Status: ${cmd.tag} cycle $cycle/$total · frames=$frames · " +
                                "repeat_lost=$repeatLost · abort=${abortElapsedMs}ms"
                        }
                    }
                }

                override fun onFinished(result: FlushStressResult?, error: String?) {
                    ui.post { handleFlushFinished(cmd, cameraId, result, error) }
                }
            }
        )
        flushHost = host
        try {
            host.start()
        } catch (t: Throwable) {
            flushHost = null
            handleFlushFinished(cmd, cameraId, null, "${t.javaClass.simpleName}: ${t.message ?: "failed to start"}")
        }
    }

    private fun stopFlushStressTest() {
        if (!flushActive) return
        flushStopRequested = true
        btnStopFlush.isEnabled = false
        txtFlushStatus.text = "Status: Stopping flush stress..."
        appendFlushLog("STOP requested by user")
        flushHost?.stop("Manually stopped")
    }

    private fun handleFlushFinished(
        cmd: FlushStressCommand,
        cameraId: String,
        result: FlushStressResult?,
        error: String?
    ) {
        if (!flushActive) return
        flushActive = false
        flushHost = null
        val stopRequested = flushStopRequested
        flushStopRequested = false
        val session = flushReportSession
        flushReportSession = null
        val aborted = stopRequested || result?.aborted == true
        val reason = when {
            stopRequested -> "Manually stopped"
            result == null -> null
            result.aborted -> result.outcome.removePrefix("ABORTED").trim().ifEmpty { "Aborted" }
            else -> null
        }
        if (session != null && result == null) {
            reportManager.recordCycle(
                session = session,
                cycle = 1,
                cameraId = cameraId,
                elapsedMs = 0L,
                isSuccess = false,
                errorMsg = error ?: "Flush stress failed to start",
                operation = cmd.tag
            )
        }
        releaseWakeLockForTest()
        spinnerFlushPreset.isEnabled = true
        editFlushCycles.isEnabled = true
        btnStopFlush.isEnabled = false
        progressFlush.visibility = View.GONE
        updateCardControls()

        val summary = if (result != null) {
            val failCount = result.cycles.count { !it.success }
            val passCount = result.cycles.size - failCount
            "${cmd.tag} ${if (result.aborted) "ABORTED" else "done"} · cycles=${result.cycles.size} · " +
                "pass=$passCount · fail=$failCount · abort_ms=${result.abortAvgMs}/${result.abortMaxMs} · " +
                "frames=${result.frames} · repeat_lost=${result.repeatLost} · stall=${result.stallCycles} · " +
                "camera_error=${result.cameraError}"
        } else {
            "${cmd.tag} FAILED: ${error ?: "unknown error"}"
        }
        txtFlushStatus.text = "Status: $summary"
        appendFlushLog(summary)
        if (session == null) return

        finishReportAsync(session, aborted = aborted, reason = reason) { ready, reportError ->
            if (ready != null) {
                lastFlushResult = ready
                showReportBar(flushReportBar, txtFlushReportBanner, txtFlushReportPath, ready, "Flush stress")
                txtFlushStatus.text = "Status: $summary · Report: ${ready.directory.absolutePath}"
            } else {
                txtFlushStatus.text = "Status: $summary · Report generation failed: ${reportError?.message ?: "unknown error"}"
                Toast.makeText(this, "Flush report generation failed: ${reportError?.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun appendFlushLog(message: String) {
        val line = "[${LocalTime.now().format(TIME_FORMATTER)}] $message"
        synchronized(flushLogLock) {
            flushLogBuffer.addLast(line)
            while (flushLogBuffer.size > 10) flushLogBuffer.removeFirst()
            if (::txtFlushLog.isInitialized) {
                txtFlushLog.text = flushLogBuffer.joinToString("\n")
            }
        }
    }

    // ---------- All-cameras & formats capture sweep ----------

    private fun startAllCamerasSweep() {
        if (sweepActive || vtsActive || switchActive || flushActive) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQUEST_PERMISSIONS)
            Toast.makeText(this, "Camera permission is required for the all-camera sweep.", Toast.LENGTH_LONG).show()
            return
        }
        val scope = AllCamerasSweepRunner.SweepFormatScope.values()
            .getOrElse(spinnerSweepFormatScope.selectedItemPosition) { AllCamerasSweepRunner.SweepFormatScope.ALL }

        sweepActive = true
        sweepStopRequested = false
        lastSweepResult = null
        acquireWakeLockForTest()
        hideReportBar(sweepReportBar)
        resetSweepLog()
        btnStartSweep.text = "⏳ 巡检中..."
        btnStartSweep.backgroundTintList = ColorStateList.valueOf(STOP_TINT)
        progressSweep.visibility = View.VISIBLE
        progressSweep.isIndeterminate = true
        progressSweep.max = 100
        progressSweep.progress = 0
        txtSweepStatus.text = "Status: Enumerating cameras and formats (${scope.label})..."
        appendSweepLog("Starting all-camera sweep · ${scope.label}")
        updateCardControls()

        val runner = AllCamerasSweepRunner(
            cameraManager = cameraManager,
            reportManager = reportManager,
            callback = object : AllCamerasSweepRunner.Callback {
                override fun onPrepared(cameras: List<AllCamerasSweepRunner.SweepCameraTarget>, total: Int) {
                    ui.post {
                        if (!sweepActive || destroyed) return@post
                        progressSweep.isIndeterminate = false
                        progressSweep.max = total.coerceAtLeast(1)
                        progressSweep.progress = 0
                        txtSweepStatus.text = "Status: Planned $total combinations across ${cameras.size} camera(s)"
                        appendSweepLog("Plan: ${cameras.size} camera(s) × selected formats = $total combinations")
                    }
                }

                override fun onProgress(current: Int, total: Int, item: AllCamerasSweepRunner.SweepItemResult) {
                    ui.post {
                        if (!sweepActive || destroyed) return@post
                        progressSweep.isIndeterminate = false
                        progressSweep.max = total.coerceAtLeast(1)
                        progressSweep.progress = current.coerceIn(0, progressSweep.max)
                        val line = item.progressLine(total)
                        txtSweepStatus.text = "Status: $line"
                        appendSweepLog(line)
                    }
                }

                override fun onComplete(summary: AllCamerasSweepRunner.SweepSummaryResult) {
                    ui.post { handleSweepFinished(summary) }
                }
            }
        )
        sweepRunner = runner
        try {
            runner.start(
                AllCamerasSweepRunner.Config(
                    formatScope = scope,
                    openTimeoutMs = 8_000L,
                    sessionTimeoutMs = 8_000L,
                    captureTimeoutMs = 12_000L,
                    delayBetweenItemsMs = 120L
                )
            )
        } catch (t: Throwable) {
            handleSweepFinished(
                AllCamerasSweepRunner.SweepSummaryResult(
                    items = emptyList(),
                    aborted = true,
                    abortReason = null,
                    setupError = "${t.javaClass.simpleName}: ${t.message ?: "failed to start"}",
                    report = null
                )
            )
        }
    }

    private fun stopAllCamerasSweep() {
        if (!sweepActive) return
        sweepStopRequested = true
        sweepRunner?.stop("Manually stopped")
        btnStopSweep.isEnabled = false
        txtSweepStatus.text = "Status: Stopping all-camera sweep..."
        appendSweepLog("Stop requested")
    }

    private fun handleSweepFinished(summary: AllCamerasSweepRunner.SweepSummaryResult) {
        if (!sweepActive) return
        sweepActive = false
        sweepRunner = null
        sweepStopRequested = false
        releaseWakeLockForTest()
        btnStartSweep.text = "▶ 开始全摄巡检"
        btnStartSweep.backgroundTintList = ColorStateList.valueOf(SWEEP_START_TINT)
        progressSweep.visibility = View.GONE
        updateCardControls()

        val summaryLine = summary.summaryLine()
        txtSweepStatus.text = "Status: $summaryLine"
        appendSweepLog(summaryLine)
        summary.setupError?.let { appendSweepLog("Setup error: $it") }

        val report = summary.report
        if (report != null) {
            lastSweepResult = report
            showReportBar(sweepReportBar, txtSweepReportBanner, txtSweepReportPath, report, "All-cameras sweep")
        } else {
            Toast.makeText(
                this,
                "All-cameras sweep failed: ${summary.setupError ?: summary.abortReason ?: "unknown error"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openSweepReport(result: StressReportManager.ReportResult) {
        try {
            startActivity(reportManager.createOpenHtmlIntent(this, result))
        } catch (_: Throwable) {
            openReportDirectory(result)
        }
    }

    private fun resetSweepLog() {
        val initial = "Sweep log will appear here..."
        synchronized(sweepLogLock) {
            sweepLogBuffer.clear()
            sweepLogBuffer.addLast(initial)
            if (::txtSweepLog.isInitialized) txtSweepLog.text = initial
        }
    }

    private fun appendSweepLog(message: String) {
        val line = "[${LocalTime.now().format(TIME_FORMATTER)}] $message"
        synchronized(sweepLogLock) {
            sweepLogBuffer.addLast(line)
            while (sweepLogBuffer.size > 12) sweepLogBuffer.removeFirst()
            if (::txtSweepLog.isInitialized) {
                txtSweepLog.text = sweepLogBuffer.joinToString("\n")
            }
        }
    }

    // ---------- Burst capture test ----------

    private fun launchBurstCaptureTest() {
        if (vtsActive || switchActive || flushActive || sweepActive) return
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
