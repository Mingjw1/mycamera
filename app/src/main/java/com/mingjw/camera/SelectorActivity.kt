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
import com.mingjw.camera.core.combo.SessionSupportQuery
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamRoleAssigner
import com.mingjw.camera.core.combo.StreamSpec
import com.mingjw.camera.core.combo.SupportResult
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

    private lateinit var spinnerCameraId: Spinner
    private lateinit var txtDeviceSetup: TextView
    private lateinit var spinnerShape: Spinner
    private lateinit var streamRows: LinearLayout
    private lateinit var spinnerFps: Spinner
    private lateinit var spinnerVideoSize: Spinner
    private lateinit var lblVideoSize: TextView
    private lateinit var spinnerDynamicRange: Spinner
    private lateinit var switchStabilized: Switch
    private lateinit var spinnerStabilization: Spinner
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

        spinnerCameraId = findViewById(R.id.spinner_camera_id)
        txtDeviceSetup = findViewById(R.id.txt_device_setup)
        spinnerShape = findViewById(R.id.spinner_shape)
        streamRows = findViewById(R.id.stream_rows)
        spinnerFps = findViewById(R.id.spinner_fps)
        spinnerVideoSize = findViewById(R.id.spinner_video_size)
        lblVideoSize = findViewById(R.id.lbl_video_size)
        spinnerDynamicRange = findViewById(R.id.spinner_dynamic_range)
        switchStabilized = findViewById(R.id.switch_stabilized)
        spinnerStabilization = findViewById(R.id.spinner_stabilization)
        txtComboString = findViewById(R.id.txt_combo_string)
        txtSupport = findViewById(R.id.txt_support)
        btnOpen = findViewById(R.id.btn_open_camera)

        findViewById<ImageButton>(R.id.btn_legacy).setOnClickListener {
            startActivity(Intent(this, LegacySelectorActivity::class.java))
        }
        findViewById<Button>(R.id.btn_physical_test).setOnClickListener {
            val selectedCameraId = cameraIds.getOrNull(spinnerCameraId.selectedItemPosition) ?: "0"
            val intent = Intent(this, PhysicalMultiCameraActivity::class.java).apply {
                putExtra(PhysicalMultiCameraActivity.EXTRA_CAMERA_ID, selectedCameraId)
            }
            startActivity(intent)
        }
        btnOpen.setOnClickListener { openCamera() }
        btnOpen.setOnLongClickListener {
            currentCombo?.let {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("combo", it.toItsString()))
                Toast.makeText(this, "Copied: ${it.toItsString()}", Toast.LENGTH_SHORT).show()
            }
            true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            loadCameras()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 200)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 200 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) loadCameras()
        else Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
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
        prefs.lastCameraId?.let { id -> cameraIds.indexOf(id).takeIf { it >= 0 }?.let { spinnerCameraId.setSelection(it) } }
        spinnerCameraId.onItemSelectedListener = onSelected { loadCatalog(cameraIds[it]) }
    }

    private fun loadCatalog(cameraId: String) {
        txtSupport.text = "loading catalog…"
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
        txtComboString.text = if (notes.isEmpty()) summary else "$summary\nnote: ${notes.joinToString(" · ")}"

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

    /** Queries the PHOTO combo and, when VIDEO mode would add a recorder stream, that effective combo too. */
    private fun runSupportQuery() {
        val combo = currentCombo ?: return
        val videoCombo = selectedVideoSize()?.let { combo.withVideoStream(it) }?.takeIf { it !== combo }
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
            val added = videoCombo.streams.first { it.role == StreamRole.VIDEO }
            lines += "VIDEO mode (+${added.toItsToken()}@recorder): ${verdict(videoResult).first}"
        }
        txtSupport.text = lines.joinToString("\n")
        txtSupport.setTextColor(color)
        btnOpen.text = if (result == SupportResult.NotSupported) "OPEN ANYWAY" else "OPEN CAMERA"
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
