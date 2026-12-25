package com.mingjw.camera

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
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
import com.mingjw.camera.core.combo.Catalog
import com.mingjw.camera.core.combo.RestorePlan
import com.mingjw.camera.core.combo.SelectionRestore
import com.mingjw.camera.core.combo.VideoSizePolicy
import com.mingjw.camera.core.combo.ComboCatalog
import com.mingjw.camera.core.combo.ComboShape
import com.mingjw.camera.core.combo.ConsumerType
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.Formats
import android.widget.ProgressBar
import androidx.appcompat.app.AlertDialog
import com.mingjw.camera.core.combo.ComboSweep
import com.mingjw.camera.core.stress.CameraSwitchStressTester
import com.mingjw.camera.core.combo.SessionSupportQuery
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamRoleAssigner
import com.mingjw.camera.core.combo.StreamSpec
import com.mingjw.camera.core.combo.SupportResult
import java.io.File
import java.util.concurrent.Executors

/**
 * Compliance-mode selector: every option is read from the HAL via ComboCatalog, and the chosen
 * FeatureCombo is checked with CameraDeviceSetup before MainActivity runs it.
 */
class SelectorActivity : AppCompatActivity() {

    private lateinit var cameraManager: CameraManager
    private lateinit var supportQuery: SessionSupportQuery
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    // Card 1
    private lateinit var spinnerCameraId: Spinner
    private lateinit var txtDeviceSetup: TextView
    private lateinit var txtOutputSizeSummary: TextView
    private lateinit var btnShowOutputSizes: Button
    private lateinit var txtComboSummary: TextView
    private lateinit var btnToggleComboAdvanced: Button
    private lateinit var layoutAdvancedCombo: LinearLayout
    private lateinit var spinnerShape: Spinner
    private lateinit var streamRows: LinearLayout
    private lateinit var spinnerFps: Spinner
    private lateinit var spinnerVideoSize: Spinner
    private lateinit var lblVideoSize: TextView
    private lateinit var spinnerDynamicRange: Spinner
    private lateinit var switchStabilized: Switch
    private lateinit var spinnerStabilization: Spinner
    private lateinit var switchFlash: Switch
    private lateinit var btnOpenCameraCard: Button

    // Card 2
    private lateinit var txtPhysicalCamInfo: TextView
    private lateinit var btnLaunchPhysical: Button

    // Card 3
    private lateinit var spinnerVtsFormat: Spinner
    private lateinit var txtVtsStatus: TextView
    private lateinit var progressVts: ProgressBar
    private lateinit var btnStartVts: Button
    private lateinit var btnLaunchVtsActivity: Button

    // Card 4
    private lateinit var spinnerSwitchMode: Spinner
    private lateinit var lblCameraB: TextView
    private lateinit var spinnerCameraB: Spinner
    private lateinit var spinnerSwitchDelay: Spinner
    private lateinit var spinnerSwitchCycles: Spinner
    private lateinit var switchSyncSwitch: Switch
    private lateinit var txtSwitchStats: TextView
    private lateinit var btnStartSwitchStress: Button
    private var switchStressTester: CameraSwitchStressTester? = null

    // Card 5
    private lateinit var spinnerCaptureTemplate: Spinner
    private lateinit var spinnerBurstCount: Spinner
    private lateinit var spinnerBurstInterval: Spinner
    private lateinit var switchWithRepeating: Switch
    private lateinit var btnRunBurst: Button

    // Card 6
    private lateinit var txtSweepSummary: TextView
    private lateinit var btnRunSweep: Button
    private lateinit var btnViewSweepDetails: Button
    private var cachedSweepEntries: List<ComboSweep.Entry>? = null

    // Pinned Bottom Bar
    private lateinit var txtComboString: TextView
    private lateinit var txtSupport: TextView
    private lateinit var btnOpen: Button

    private lateinit var prefs: SelectionPrefs
    /** Saved selection being re-applied to the freshly built spinners; consulted by the default-seeding helpers. */
    private var pendingRestore: RestorePlan? = null

    private var cameraIds: List<String> = emptyList()
    private var catalog: Catalog? = null
    private var rows: List<StreamRow> = emptyList()
    private var currentCombo: FeatureCombo? = null
    private var lastResult: SupportResult? = null
    private var querySeq = 0
    private val queryRunnable = Runnable { runSupportQuery() }

    private class StreamRow(val view: View, val format: Int, val is10BitCapable: Boolean) {
        val size: Spinner = view.findViewById(R.id.spinner_size)
        val consumer: Spinner = view.findViewById(R.id.spinner_consumer)
        val useCase: Spinner = view.findViewById(R.id.spinner_use_case)
        val hlg10: CheckBox = view.findViewById(R.id.chk_hlg10)
        var sizes: List<com.mingjw.camera.core.combo.Dim> = emptyList()
        var consumers: List<ConsumerType> = emptyList()
        var useCases: List<Long> = emptyList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_selector)
        // Edge-to-edge (targetSdk 35+): inset the whole screen so the pinned result bar clears the navigation bar.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        supportQuery = SessionSupportQuery(cameraManager)
        prefs = SelectionPrefs(this)

        // Card 1
        spinnerCameraId = findViewById(R.id.spinner_camera_id)
        txtDeviceSetup = findViewById(R.id.txt_device_setup)
        txtOutputSizeSummary = findViewById(R.id.txt_output_size_summary)
        btnShowOutputSizes = findViewById(R.id.btn_show_output_sizes)
        txtComboSummary = findViewById(R.id.txt_combo_summary)
        btnToggleComboAdvanced = findViewById(R.id.btn_toggle_combo_advanced)
        layoutAdvancedCombo = findViewById(R.id.layout_advanced_combo)
        spinnerShape = findViewById(R.id.spinner_shape)
        streamRows = findViewById(R.id.stream_rows)
        spinnerFps = findViewById(R.id.spinner_fps)
        spinnerVideoSize = findViewById(R.id.spinner_video_size)
        lblVideoSize = findViewById(R.id.lbl_video_size)
        spinnerDynamicRange = findViewById(R.id.spinner_dynamic_range)
        switchStabilized = findViewById(R.id.switch_stabilized)
        spinnerStabilization = findViewById(R.id.spinner_stabilization)
        switchFlash = findViewById(R.id.switch_flash)
        btnOpenCameraCard = findViewById(R.id.btn_open_camera_card)

        // Card 2
        txtPhysicalCamInfo = findViewById(R.id.txt_physical_cam_info)
        btnLaunchPhysical = findViewById(R.id.btn_launch_physical)

        // Card 3
        spinnerVtsFormat = findViewById(R.id.spinner_vts_format)
        txtVtsStatus = findViewById(R.id.txt_vts_status)
        progressVts = findViewById(R.id.progress_vts)
        btnStartVts = findViewById(R.id.btn_start_vts)
        btnLaunchVtsActivity = findViewById(R.id.btn_launch_vts_activity)

        // Card 4
        spinnerSwitchMode = findViewById(R.id.spinner_switch_mode)
        lblCameraB = findViewById(R.id.lbl_camera_b)
        spinnerCameraB = findViewById(R.id.spinner_camera_b)
        spinnerSwitchDelay = findViewById(R.id.spinner_switch_delay)
        spinnerSwitchCycles = findViewById(R.id.spinner_switch_cycles)
        switchSyncSwitch = findViewById(R.id.switch_sync_switch)
        txtSwitchStats = findViewById(R.id.txt_switch_stats)
        btnStartSwitchStress = findViewById(R.id.btn_start_switch_stress)

        // Card 5
        spinnerCaptureTemplate = findViewById(R.id.spinner_capture_template)
        spinnerBurstCount = findViewById(R.id.spinner_burst_count)
        spinnerBurstInterval = findViewById(R.id.spinner_burst_interval)
        switchWithRepeating = findViewById(R.id.switch_with_repeating)
        btnRunBurst = findViewById(R.id.btn_run_burst)

        // Card 6
        txtSweepSummary = findViewById(R.id.txt_sweep_summary)
        btnRunSweep = findViewById(R.id.btn_run_sweep)
        btnViewSweepDetails = findViewById(R.id.btn_view_sweep_details)

        // Pinned Bottom Bar
        txtComboString = findViewById(R.id.txt_combo_string)
        txtSupport = findViewById(R.id.txt_support)
        btnOpen = findViewById(R.id.btn_open_camera)

        setupCardTestOptions()
        setupListeners()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            loadCameras()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 200)
        }
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btn_legacy).setOnClickListener {
            startActivity(Intent(this, LegacySelectorActivity::class.java))
        }

        btnToggleComboAdvanced.setOnClickListener {
            val visible = layoutAdvancedCombo.visibility == View.VISIBLE
            layoutAdvancedCombo.visibility = if (visible) View.GONE else View.VISIBLE
            btnToggleComboAdvanced.text = if (visible) {
                "⚙ Advanced Feature Combo Settings ▾"
            } else {
                "⚙ Advanced Feature Combo Settings ▴"
            }
        }

        btnOpenCameraCard.setOnClickListener { openCamera() }
        btnOpen.setOnClickListener { openCamera() }
        btnShowOutputSizes.setOnClickListener { showAllOutputSizes() }
        val copyAction = View.OnLongClickListener {
            currentCombo?.let {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("combo", it.toItsString()))
                Toast.makeText(this, "Copied: ${it.toItsString()}", Toast.LENGTH_SHORT).show()
            }
            true
        }
        btnOpen.setOnLongClickListener(copyAction)
        btnOpenCameraCard.setOnLongClickListener(copyAction)

        // Card 2
        btnLaunchPhysical.setOnClickListener {
            val selectedCameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
            startActivity(Intent(this, PhysicalMultiCameraActivity::class.java).apply {
                putExtra(PhysicalMultiCameraActivity.EXTRA_CAMERA_ID, selectedCameraId)
            })
        }

        // Card 3: VTS
        val runVtsAction = View.OnClickListener {
            val selectedCameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
            val formatOverride = when (spinnerVtsFormat.selectedItemPosition) {
                1 -> ImageFormat.RAW_SENSOR
                2 -> ImageFormat.YUV_420_888
                3 -> 0x36
                4 -> ImageFormat.JPEG_R
                else -> null
            }
            startActivity(Intent(this, MainActivity::class.java).apply {
                putExtra("camera_id", selectedCameraId)
                putExtra("run_vts_stress", true)
                formatOverride?.let { putExtra("vts_format", it) }
            })
        }
        btnStartVts.setOnClickListener(runVtsAction)
        btnLaunchVtsActivity.setOnClickListener(runVtsAction)

        // Card 4: Switch stress
        btnStartSwitchStress.setOnClickListener { toggleSwitchStressTest() }

        // Card 5: Burst capture
        btnRunBurst.setOnClickListener { launchBurstCaptureTest() }

        // Card 6: Sweep
        btnRunSweep.setOnClickListener { evaluateComboSweep() }
        btnViewSweepDetails.setOnClickListener { viewSweepDetails() }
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

    override fun onDestroy() {
        switchStressTester?.stop()
        ui.removeCallbacks(queryRunnable)
        io.shutdownNow()
        super.onDestroy()
    }

    // ---------- Camera list ----------

    private fun loadCameras() {
        cameraIds = cameraManager.cameraIdList.toList()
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
        spinnerCameraId.onItemSelectedListener = onSelected {
            val selectedId = cameraIds[it]
            loadCatalog(selectedId)
            updatePhysicalCameraBadge(selectedId)
            cachedSweepEntries = null
            txtSweepSummary.text = "Mandatory Combos: Tap Evaluate to test"
        }
    }

    private fun updatePhysicalCameraBadge(cameraId: String) {
        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val physicalIds = chars.physicalCameraIds
            txtPhysicalCamInfo.text = if (physicalIds.isNotEmpty()) {
                "Logical Camera $cameraId: ${physicalIds.size} physical sub-cameras (${physicalIds.joinToString(", ")})"
            } else {
                "Camera $cameraId: Physical Single Sensor (No sub-cameras)"
            }
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            switchFlash.isEnabled = hasFlash
            if (!hasFlash) switchFlash.isChecked = false
            switchFlash.text = if (hasFlash) "⚡ Enable Flash (开启闪光灯拍照)" else "⚡ Flash Unavailable on Camera $cameraId"
        } catch (e: Exception) {
            txtPhysicalCamInfo.text = "Camera $cameraId info unavailable: ${e.message}"
        }
    }

    private fun loadCatalog(cameraId: String) {
        txtSupport.text = "loading catalog…"
        txtOutputSizeSummary.text = "Loading HAL output sizes…"
        btnShowOutputSizes.isEnabled = false
        io.execute {
            val cat = try { ComboCatalog.query(cameraManager, cameraId) } catch (e: Exception) { null }
            ui.post {
                if (cat == null) {
                    Toast.makeText(this, "Failed to read catalog for camera $cameraId", Toast.LENGTH_LONG).show()
                    return@post
                }
                bindCatalog(cat)
            }
        }
    }

    // ---------- Catalog → spinners ----------

    private fun bindCatalog(cat: Catalog) {
        catalog = cat
        txtDeviceSetup.text = "CameraDeviceSetup: ${if (cat.deviceSetupSupported) "available" else "UNAVAILABLE"}"
        val sizeCount = cat.outputSizeGroups.sumOf { it.sizes.size }
        txtOutputSizeSummary.text =
            "HAL outputs: ${cat.outputSizeGroups.size} format/consumer groups, $sizeCount size entries"
        btnShowOutputSizes.isEnabled = cat.outputSizeGroups.isNotEmpty()

        if (cat.shapes.isEmpty()) {
            Toast.makeText(this, "HAL reports no mandatory combinations — use Legacy setup", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, LegacySelectorActivity::class.java))
            return
        }

        spinnerShape.adapter = adapterOf(cat.shapes.map { it.label() })
        spinnerShape.onItemSelectedListener = onSelected { pos ->
            if (pendingRestore?.shapeIndex != pos) pendingRestore = null // user moved away from the saved shape
            buildRows(cat.shapes[pos])
        }

        spinnerFps.adapter = adapterOf(cat.fpsRanges.map { if (it in cat.vendorFpsRanges) "$it (vendor)" else it.toString() })
        spinnerFps.onItemSelectedListener = onSelected { onAnyChange() }

        // Recording size for VIDEO mode when the combo has no recorder stream. Candidates are
        // encoder-checked MediaRecorder sizes; default = largest 16:9 (or any) size ≤ 1920 wide.
        spinnerVideoSize.adapter = adapterOf(cat.recorderSizes.map { it.toString() })
        spinnerVideoSize.isEnabled = cat.recorderSizes.isNotEmpty()
        val defaultVideo = VideoSizePolicy.choose(cat.recorderSizes, 16.0 / 9.0, maxWidth = 1920) { true }
        spinnerVideoSize.setSelection(cat.recorderSizes.indexOf(defaultVideo).coerceAtLeast(0))

        spinnerDynamicRange.adapter = adapterOf(cat.dynamicRangeProfiles.map { profileLabel(it) })
        spinnerDynamicRange.onItemSelectedListener = onSelected { refreshHlgEnabled(); applyDefaultHlg10(); onAnyChange() }

        spinnerStabilization.adapter = adapterOf(cat.stabilizationModes.map { stabLabel(it) })
        spinnerStabilization.onItemSelectedListener = onSelected { onAnyChange() }

        switchStabilized.isEnabled = cat.stabilizationModes.size > 1
        switchStabilized.setOnCheckedChangeListener { _, _ -> applyDefaultStabilization(); onAnyChange() }

        // Bring back the last selection for this camera; anything the HAL no longer offers keeps its default.
        val cameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition)
        val plan = cameraId?.let { prefs.load(it) }?.let { SelectionRestore.plan(cat, it.combo, it.videoSize) }
        pendingRestore = plan
        if (plan != null) {
            plan.fpsIndex?.let { spinnerFps.setSelection(it) }
            plan.videoSizeIndex?.let { spinnerVideoSize.setSelection(it) }
            plan.profileIndex?.let { spinnerDynamicRange.setSelection(it) }
            switchStabilized.isChecked = (plan.stabIndex ?: 0) != 0
            spinnerShape.setSelection(plan.shapeIndex)
            // Deferred spinner callbacks settle within a layout pass; after that, defaults behave normally again.
            ui.postDelayed({ pendingRestore = null }, 1500)
            buildRows(cat.shapes[plan.shapeIndex])
        } else {
            buildRows(cat.shapes[0])
        }
    }

    private fun showAllOutputSizes() {
        val groups = catalog?.outputSizeGroups.orEmpty()
        if (groups.isEmpty()) {
            Toast.makeText(this, "No HAL output sizes were reported for this camera.", Toast.LENGTH_LONG).show()
            return
        }

        val cameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "unknown"
        val report = "Camera ID: $cameraId\n" +
            "Output groups: ${groups.size}, size entries: ${groups.sumOf { it.sizes.size }}\n\n" +
            ComboCatalog.formatOutputSizeGroups(groups)
        val content = ScrollView(this).apply {
            addView(TextView(this@SelectorActivity).apply {
                text = report
                textSize = 12f
                setTextColor(0xFFE0E0E0.toInt())
                setPadding(24, 16, 24, 16)
            })
        }
        AlertDialog.Builder(this)
            .setTitle("HAL output resolutions · Camera $cameraId")
            .setView(content)
            .setPositiveButton("Copy") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Camera $cameraId output sizes", report))
                Toast.makeText(this, "HAL output sizes copied.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Re-applies the saved per-stream choices + stabilization after the rows for the saved shape were built. */
    private fun applyPendingRestore(shape: ComboShape) {
        val cat = catalog ?: return
        val plan = pendingRestore ?: return
        if (cat.shapes.indexOf(shape) != plan.shapeIndex) return
        rows.forEachIndexed { i, r ->
            val s = plan.streams.getOrNull(i) ?: return@forEachIndexed
            s.sizeIndex?.let { r.size.setSelection(it) }
            r.consumers.indexOf(s.consumer).takeIf { it >= 0 }?.let { r.consumer.setSelection(it) }
            s.useCaseIndex?.let { r.useCase.setSelection(it) }
            r.hlg10.isChecked = r.hlg10.isEnabled && s.hlg10
        }
        plan.stabIndex?.let { spinnerStabilization.setSelection(it) }
    }

    private fun buildRows(shape: ComboShape) {
        val cat = catalog ?: return
        streamRows.removeAllViews()
        val defaults = StreamRoleAssigner.assignDefaults(shape, hlg10 = wantHlg10(), wantStabilization = switchStabilized.isChecked)
        val inflater = LayoutInflater.from(this)
        rows = shape.streams.mapIndexed { i, s ->
            val v = inflater.inflate(R.layout.item_stream_row, streamRows, false)
            val row = StreamRow(v, s.format, s.is10BitCapable)
            v.findViewById<TextView>(R.id.txt_stream_label).text = "#$i ${Formats.token(s.format).uppercase()}"

            row.sizes = s.sizes
            row.size.adapter = adapterOf(s.sizes.map { it.toString() })
            row.size.onItemSelectedListener = onSelected { onAnyChange() }

            row.consumers = consumersFor(s.format)
            row.consumer.adapter = adapterOf(row.consumers.map { it.token })
            row.consumer.setSelection(row.consumers.indexOf(defaults.streams[i].consumer).coerceAtLeast(0))
            row.consumer.onItemSelectedListener = onSelected { onAnyChange() }

            row.useCases = cat.streamUseCases
            row.useCase.adapter = adapterOf(cat.streamUseCases.map { "uc ${useCaseLabel(it)}" })
            row.useCase.setSelection(row.useCases.indexOf(defaults.streams[i].streamUseCase).coerceAtLeast(0))
            row.useCase.onItemSelectedListener = onSelected { onAnyChange() }

            row.hlg10.isChecked = defaults.streams[i].hlg10
            row.hlg10.setOnCheckedChangeListener { _, _ -> onAnyChange() }

            streamRows.addView(v)
            row
        }
        refreshHlgEnabled()
        applyDefaultStabilization()
        applyPendingRestore(shape)
        onAnyChange()
    }

    /**
     * Only consumers MainActivity can actually produce (TextureView / SurfaceView / MediaRecorder);
     * the first texture-or-view stream decides which view shows the preview. codec remains query-only via adb.
     */
    private fun consumersFor(format: Int): List<ConsumerType> =
        if (format == ImageFormat.PRIVATE) listOf(ConsumerType.SURFACE_TEXTURE, ConsumerType.SURFACE_VIEW, ConsumerType.MEDIA_RECORDER)
        else listOf(ConsumerType.IMAGE_READER)

    private fun wantHlg10(): Boolean = selectedProfile() != DynamicRangeProfiles.STANDARD

    /**
     * The per-stream box means "apply the selected dynamic-range profile to this stream" (camera2 HDR
     * is per OutputConfiguration), so its label follows the profile: "apply HLG10", "apply DV OEM"…
     */
    private fun refreshHlgEnabled() {
        val hdr = wantHlg10()
        val profileName = profileLabel(selectedProfile())
        rows.forEach { r ->
            val tenBit = r.format == ImageFormat.PRIVATE && r.is10BitCapable
            val enabled = hdr && tenBit
            r.hlg10.isEnabled = enabled
            r.hlg10.text = when {
                !tenBit -> "8-bit only"
                !hdr -> "SDR"
                else -> "apply $profileName"
            }
            if (!enabled) r.hlg10.isChecked = false
        }
    }

    /**
     * Re-seed the HLG10 boxes from the role assigner when the dynamic-range profile changes after the
     * shape was built (rows whose box is disabled stay unchecked). Each isChecked change fires the
     * checkbox listener → onAnyChange(), which the 250 ms debounce collapses into one query.
     */
    private fun applyDefaultHlg10() {
        val cat = catalog ?: return
        val shape = cat.shapes.getOrNull(spinnerShape.selectedItemPosition) ?: return
        pendingRestore?.let { p ->
            if (p.shapeIndex == spinnerShape.selectedItemPosition) {
                rows.forEachIndexed { i, r -> r.hlg10.isChecked = r.hlg10.isEnabled && (p.streams.getOrNull(i)?.hlg10 ?: false) }
                return
            }
        }
        val d = StreamRoleAssigner.assignDefaults(shape, wantHlg10(), switchStabilized.isChecked)
        rows.forEachIndexed { i, r ->
            r.hlg10.isChecked = r.hlg10.isEnabled && (d.streams.getOrNull(i)?.hlg10 ?: false)
        }
    }

    private fun applyDefaultStabilization() {
        val cat = catalog ?: return
        val shape = cat.shapes.getOrNull(spinnerShape.selectedItemPosition) ?: return
        pendingRestore?.let { p ->
            if (p.shapeIndex == spinnerShape.selectedItemPosition && p.stabIndex != null) {
                spinnerStabilization.setSelection(p.stabIndex)
                return
            }
        }
        val d = StreamRoleAssigner.assignDefaults(shape, wantHlg10(), switchStabilized.isChecked)
        val idx = cat.stabilizationModes.indexOf(d.stabilizationMode)
        spinnerStabilization.setSelection(if (idx >= 0) idx else 0)
    }

    // ---------- Combo assembly + support query ----------

    private fun selectedProfile(): Long =
        catalog?.dynamicRangeProfiles?.getOrNull(spinnerDynamicRange.selectedItemPosition) ?: DynamicRangeProfiles.STANDARD

    private fun assembleCombo(): FeatureCombo? {
        val cat = catalog ?: return null
        if (rows.isEmpty()) return null
        val fps = cat.fpsRanges.getOrNull(spinnerFps.selectedItemPosition) ?: return null
        val stab = cat.stabilizationModes.getOrNull(spinnerStabilization.selectedItemPosition)
            ?: CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        val streams = rows.map { r ->
            val consumer = r.consumers.getOrNull(r.consumer.selectedItemPosition) ?: r.consumers[0]
            StreamSpec(
                format = r.format,
                size = r.sizes.getOrNull(r.size.selectedItemPosition) ?: r.sizes[0],
                role = Formats.roleFor(r.format, consumer),
                consumer = consumer,
                streamUseCase = r.useCases.getOrNull(r.useCase.selectedItemPosition) ?: Formats.STREAM_USE_CASE_DEFAULT,
                hlg10 = r.hlg10.isChecked
            )
        }
        return FeatureCombo(cameraIds[spinnerCameraId.selectedItemPosition], streams, fps, stab, selectedProfile())
    }

    private fun selectedVideoSize(): com.mingjw.camera.core.combo.Dim? =
        catalog?.recorderSizes?.getOrNull(spinnerVideoSize.selectedItemPosition)

    private fun onAnyChange() {
        val combo = assembleCombo() ?: return
        currentCombo = combo
        val summary = "${combo.toItsString()} · ${combo.fpsRange} · ${profileLabel(combo.dynamicRangeProfile)} · ${stabLabel(combo.stabilizationMode)}"
        val notes = combo.validationNotes()
        val fullText = if (notes.isEmpty()) summary else "$summary\nnote: ${notes.joinToString(" · ")}"
        txtComboString.text = fullText
        txtComboSummary.text = fullText

        // The recording-size spinner only matters when VIDEO mode has to add a recorder stream.
        val recorderIdx = combo.streams.indexOfFirst { it.role == StreamRole.VIDEO }
        val hasSizes = catalog?.recorderSizes?.isNotEmpty() == true
        spinnerVideoSize.isEnabled = recorderIdx < 0 && hasSizes
        lblVideoSize.text = if (recorderIdx >= 0)
            "VIDEO mode recording size — using stream #$recorderIdx (${combo.streams[recorderIdx].size})"
        else "VIDEO mode recording size (added when no recorder stream)"

        txtSupport.text = "HAL claims support: checking…"
        txtSupport.setTextColor(0xFFAAAAAA.toInt())
        ui.removeCallbacks(queryRunnable)
        ui.postDelayed(queryRunnable, 250)   // debounce: isSessionConfigurationSupported costs ms per call
    }

    /** Queries the PHOTO combo and the effective VIDEO combo (recorder + snapshot still) too. */
    private fun runSupportQuery() {
        val combo = currentCombo ?: return
        val withVideo = selectedVideoSize()?.let { combo.withVideoStream(it) } ?: combo
        val snapshotSize = withVideo.streams.firstOrNull { it.role == StreamRole.STILL }?.size
            ?: catalog?.jpegSizes?.let { VideoSizePolicy.choose(it, 4.0 / 3.0, maxWidth = 4032) { true } }
        val videoCombo = (snapshotSize?.let { withVideo.withStillStream(it) } ?: withVideo)
            .takeIf { it !== combo }
        val seq = ++querySeq
        io.execute {
            val result = supportQuery.check(combo)
            val videoResult = videoCombo?.let { supportQuery.check(it) }
            ui.post { if (seq == querySeq) showResult(result, videoCombo, videoResult) }
        }
    }

    private fun verdict(result: SupportResult): Pair<String, Int> = when (result) {
        SupportResult.Supported -> "✅ SUPPORTED" to 0xFF4CAF50.toInt()
        SupportResult.NotSupported -> "❌ NOT SUPPORTED" to 0xFFFF5252.toInt()
        is SupportResult.Unavailable -> "UNKNOWN — ${result.reason}" to 0xFFAAAAAA.toInt()
    }

    private fun showResult(result: SupportResult, videoCombo: FeatureCombo?, videoResult: SupportResult?) {
        lastResult = result
        val (photoText, color) = verdict(result)
        val lines = mutableListOf("HAL claims support: $photoText  (isSessionConfigurationSupported)")
        if (videoCombo != null && videoResult != null) {
            val base = currentCombo?.streams.orEmpty()
            val added = videoCombo.streams.filter { candidate -> base.none { it == candidate } }
            val suffix = added.joinToString("+") { "${it.toItsToken()}@${it.consumer.token}" }
            lines += "VIDEO mode (+$suffix): ${verdict(videoResult).first}"
        }
        txtSupport.text = lines.joinToString("\n")
        txtSupport.setTextColor(color)
        val openText = if (result == SupportResult.NotSupported) "OPEN ANYWAY" else "📷 OPEN CAMERA"
        btnOpen.text = openText
        btnOpenCameraCard.text = openText
    }

    private fun openCamera() {
        val combo = currentCombo ?: return
        val videoSize = selectedVideoSize()
        prefs.save(combo, videoSize)
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", combo.cameraId)
            putExtra("combo_spec", combo.toSpecString())
            putExtra("fps_min", combo.fpsRange.lower)
            putExtra("fps_max", combo.fpsRange.upper)
            putExtra("eis_mode", combo.stabilizationMode)
            putExtra("hdr_profile", combo.dynamicRangeProfile)
            catalog?.recorderSizes?.getOrNull(spinnerVideoSize.selectedItemPosition)?.let {
                putExtra("video_width", it.width)
                putExtra("video_height", it.height)
            }
            putExtra("flash", switchFlash.isChecked && switchFlash.isEnabled)
        })
    }

    // ---------- Card 4: Switch stress actions ----------

    private fun toggleSwitchStressTest() {
        val tester = switchStressTester
        if (tester != null && tester.isRunning) {
            tester.stop()
            btnStartSwitchStress.text = "🔄 START SWITCH STRESS"
            txtSwitchStats.text = "${txtSwitchStats.text} · [STOPPED]"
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
                    Toast.makeText(this@SelectorActivity, "Switch stress complete: $passed/$totalCycles passed", Toast.LENGTH_LONG).show()
                }
            }
        })

        switchStressTester = newTester
        btnStartSwitchStress.text = "⏹ STOP STRESS TEST"
        newTester.start(config)
    }

    // ---------- Card 5: Burst capture test ----------

    private fun launchBurstCaptureTest() {
        val combo = currentCombo ?: return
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

        prefs.save(combo, selectedVideoSize())
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", combo.cameraId)
            putExtra("combo_spec", combo.toSpecString())
            putExtra("fps_min", combo.fpsRange.lower)
            putExtra("fps_max", combo.fpsRange.upper)
            putExtra("eis_mode", combo.stabilizationMode)
            putExtra("hdr_profile", combo.dynamicRangeProfile)
            catalog?.recorderSizes?.getOrNull(spinnerVideoSize.selectedItemPosition)?.let {
                putExtra("video_width", it.width)
                putExtra("video_height", it.height)
            }
            putExtra("burst_count", count)
            putExtra("burst_interval_ms", intervalMs)
            putExtra("burst_video_snapshot", isVideoSnapshot)
            putExtra("burst_with_repeating", withRepeating)
        })
    }

    // ---------- Card 6: Sweep actions ----------

    private fun evaluateComboSweep() {
        val selectedId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
        txtSweepSummary.text = "Evaluating Camera $selectedId mandatory combinations…"
        io.execute {
            try {
                val entries = ComboSweep.build(cameraManager, selectedId)
                cachedSweepEntries = entries
                val sum = ComboSweep.summarize(entries)
                val dir = File(getExternalFilesDir(null), "sweep")
                ComboSweep.write(entries, File(dir, "combos_$selectedId.txt"))
                ui.post {
                    txtSweepSummary.text = "Cam $selectedId: ${sum.total} combos | ✅ ${sum.supported} supported | ❌ ${sum.notSupported} unsupported | ❓ ${sum.unknown} unk"
                    Toast.makeText(this@SelectorActivity, "Sweep exported to sweep/combos_$selectedId.txt", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                ui.post {
                    txtSweepSummary.text = "Sweep failed: ${e.message}"
                }
            }
        }
    }

    private fun viewSweepDetails() {
        val entries = cachedSweepEntries
        if (entries == null) {
            evaluateComboSweep()
            return
        }
        val selectedId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
        val sum = ComboSweep.summarize(entries)
        val text = buildString {
            append("Camera $selectedId (${sum.total} combos, ${sum.supported} supported, ${sum.notSupported} unsupported):\n\n")
            entries.forEachIndexed { i, e ->
                val sup = when (e.support) {
                    SupportResult.Supported -> "✅ SUPPORTED"
                    SupportResult.NotSupported -> "❌ NOT_SUPPORTED"
                    is SupportResult.Unavailable -> "❓ UNKNOWN"
                }
                append("#$i [${e.source}] $sup\n${e.combo.toSpecString()}\n\n")
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Mandatory Combos (Camera $selectedId)")
            .setMessage(text)
            .setPositiveButton("Copy All") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("sweep", text))
                Toast.makeText(this, "Copied ${entries.size} combos", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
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

    private fun profileLabel(p: Long) = when (p) {
        DynamicRangeProfiles.STANDARD -> "SDR"
        DynamicRangeProfiles.HLG10 -> "HLG10"
        DynamicRangeProfiles.HDR10 -> "HDR10"
        DynamicRangeProfiles.HDR10_PLUS -> "HDR10+"
        DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM -> "DV OEM"
        DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF -> "DV REF"
        else -> "profile $p"
    }

    private fun stabLabel(m: Int) = when (m) {
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> "EIS ON"
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> "EIS PREVIEW"
        else -> "EIS OFF"
    }

    private fun useCaseLabel(u: Long) = when (u) {
        0L -> "DEFAULT"; 1L -> "PREVIEW"; 2L -> "STILL"; 3L -> "VIDEO"; 4L -> "PREVIEW_VIDEO_STILL"; 5L -> "VIDEO_CALL"; 6L -> "CROPPED_RAW"
        else -> u.toString()
    }
}
