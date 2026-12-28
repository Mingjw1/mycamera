package com.mingjw.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mingjw.camera.core.ImageUtils
import com.mingjw.camera.core.MediaRepository
import com.mingjw.camera.core.ThumbnailPolicy
import com.mingjw.camera.core.combo.JpegOrientation
import com.mingjw.camera.core.combo.PreviewTransform
import com.mingjw.camera.core.combo.ZoomMapping
import com.mingjw.camera.core.physical.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PhysicalMultiCameraActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CAMERA_ID = "extra_camera_id"
        private const val TAG = "PhysicalMultiCamAct"
        /** Every Camera2 call and callback is traced under this tag: `adb logcat -s PhysCamApi` gives the full flow. */
        private const val API_TAG = "PhysCamApi"
        private const val PERMISSIONS_REQUEST_CODE = 2001
        /** How long after onCaptureCompleted a stream's image may still arrive before it counts as a buffer error. */
        private const val IMAGE_ARRIVAL_TIMEOUT_MS = 3000L
        private const val YUV_JPEG_QUALITY = 95
    }

    private lateinit var cameraManager: CameraManager
    private lateinit var mediaRepo: MediaRepository

    // UI elements
    private lateinit var spinnerBaseCamera: Spinner
    private lateinit var txtEmptyMultiCameraWarning: TextView
    private lateinit var txtCameraStatusBadge: TextView
    private lateinit var texturePreview: TextureView
    private lateinit var txtActivePhysicalLens: TextView
    private lateinit var txtPreviewMeta: TextView
    private lateinit var txtZoomLabel: TextView
    private lateinit var txtZoomMin: TextView
    private lateinit var txtZoomMax: TextView
    private lateinit var seekZoom: SeekBar
    private lateinit var btnQuickZoom1: Button
    private lateinit var btnQuickZoom2: Button
    private lateinit var btnQuickZoom3: Button
    private lateinit var rgCaptureTargets: RadioGroup
    private lateinit var spinnerStillResolution: Spinner
    private lateinit var btnTakePicture: Button
    private lateinit var txtCaptureSummary: TextView
    private lateinit var txtPhysicalMetadataDetails: TextView
    private lateinit var containerThumbnails: LinearLayout
    private lateinit var txtLogConsole: TextView
    private lateinit var btnClearLog: Button
    private lateinit var txtAuxBanner: TextView

    // AUX camera whitelist state
    private val auxIo = Executors.newSingleThreadExecutor()
    private var auxGrantInProgress = false
    private var auxDialogLoading = false
    private var auxStatusSeq = 0
    private var lastAuxStatus: AuxCameraManager.AuxCameraStatus? = null
    private var auxRefreshRunnable: Runnable? = null

    // Camera2 State
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentLogicalId: String = "0"
    private var logicalInfo: LogicalCameraInfo? = null
    private var eligibleMultiCameraOptions: List<PhysicalCameraDiscovery.LogicalMultiCameraOption> = emptyList()
    private var hasEligibleMultiCamera: Boolean = false
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null

    // Streams & Readers
    private var previewSurface: Surface? = null
    private var previewSize = Size(1920, 1080)
    private var selectedTarget: PhysicalCaptureTarget = PhysicalCaptureTarget.Logical
    private var selectedStillSize: Size = Size(1920, 1080)

    // Image Readers pool: Map of target key -> ImageReader
    private val activeImageReaders = mutableMapOf<String, ImageReader>()

    // Zoom state
    private var zoomRange = Range(1.0f, 10.0f)
    private var currentZoom = 1.0f

    // Time formatter for log console
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_physical_multi_camera)

        // Edge-to-edge support
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        mediaRepo = MediaRepository(this)

        initViews()
        setupListeners()

        val initialId = intent.getStringExtra(EXTRA_CAMERA_ID) ?: "0"
        loadCameraList(initialId)
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (texturePreview.isAvailable) {
            setupPreviewTransform(texturePreview.width, texturePreview.height)
            reopenCameraAndSession()
        } else {
            texturePreview.surfaceTextureListener = surfaceTextureListener
        }
        refreshAuxStatus()
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    override fun onDestroy() {
        auxStatusSeq++
        auxRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        auxIo.shutdownNow()
        super.onDestroy()
    }

    private fun startBackgroundThread() {
        val thread = HandlerThread("PhysicalCameraBg").also { it.start() }
        backgroundThread = thread
        backgroundHandler = Handler(thread.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (e: InterruptedException) {
            Log.e(TAG, "Error stopping background thread", e)
        }
    }

    private fun initViews() {
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        spinnerBaseCamera = findViewById(R.id.spinner_base_camera)
        txtEmptyMultiCameraWarning = findViewById(R.id.txt_multi_camera_empty_warning)
        txtCameraStatusBadge = findViewById(R.id.txt_camera_status_badge)
        texturePreview = findViewById(R.id.texture_preview)
        txtActivePhysicalLens = findViewById(R.id.txt_active_physical_lens)
        txtPreviewMeta = findViewById(R.id.txt_preview_meta)
        txtZoomLabel = findViewById(R.id.txt_zoom_label)
        txtZoomMin = findViewById(R.id.txt_zoom_min)
        txtZoomMax = findViewById(R.id.txt_zoom_max)
        seekZoom = findViewById(R.id.seek_zoom)
        btnQuickZoom1 = findViewById(R.id.btn_quick_zoom_1)
        btnQuickZoom2 = findViewById(R.id.btn_quick_zoom_2)
        btnQuickZoom3 = findViewById(R.id.btn_quick_zoom_3)
        rgCaptureTargets = findViewById(R.id.rg_capture_targets)
        spinnerStillResolution = findViewById(R.id.spinner_still_resolution)
        btnTakePicture = findViewById(R.id.btn_take_picture)
        txtCaptureSummary = findViewById(R.id.txt_capture_summary)
        txtPhysicalMetadataDetails = findViewById(R.id.txt_physical_metadata_details)
        containerThumbnails = findViewById(R.id.container_thumbnails)
        txtLogConsole = findViewById(R.id.txt_log_console)
        btnClearLog = findViewById(R.id.btn_clear_log)
        txtAuxBanner = findViewById(R.id.txt_aux_banner)
    }

    private fun setupListeners() {
        txtAuxBanner.setOnClickListener { showAuxUnlockDialog() }
        btnClearLog.setOnClickListener { txtLogConsole.text = "" }

        seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val ratio = ZoomMapping.toZoom(progress, seekZoom.max, zoomRange.lower, zoomRange.upper)
                    applyZoom(ratio)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnTakePicture.setOnClickListener {
            performStillCapture()
        }
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            setupPreviewTransform(width, height)
            reopenCameraAndSession()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            setupPreviewTransform(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private fun setupPreviewTransform(viewWidth: Int, viewHeight: Int) {
        val rotation = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val transform = PreviewTransform.centerCrop(viewWidth, viewHeight, previewSize.width, previewSize.height, rotation)
        val matrix = Matrix().apply {
            setScale(transform.scaleX, transform.scaleY, viewWidth / 2f, viewHeight / 2f)
            postRotate(transform.rotation, viewWidth / 2f, viewHeight / 2f)
        }
        texturePreview.setTransform(matrix)
    }

    // ---------- AUX camera whitelist ----------

    private fun refreshAuxStatus() {
        if (auxGrantInProgress || !::txtAuxBanner.isInitialized) return
        val seq = ++auxStatusSeq
        auxIo.execute {
            val status = AuxCameraManager.queryAuxStatus(this, cameraManager)
            mainHandler.post {
                if (seq != auxStatusSeq || isFinishing || isDestroyed) return@post
                lastAuxStatus = status
                applyAuxStatus(status)
            }
        }
    }

    private fun applyAuxStatus(status: AuxCameraManager.AuxCameraStatus) {
        when {
            status.inAuxWhitelist -> setAuxBanner(
                "✅ AUX 辅摄已公开 · 可访问全部物理摄",
                0xFF00E676.toInt(),
                R.drawable.bg_aux_banner_ok
            )
            !status.cameraListReadable -> setAuxBanner(
                "⏳ 等待相机权限以检测 AUX 辅摄状态…",
                0xFF80D8FF.toInt(),
                R.drawable.bg_aux_banner_busy
            )
            status.hiddenPhysicalIds.isNotEmpty() -> setAuxBanner(
                "⚠️ 辅摄未公开 (点击一键 Root 解锁)",
                0xFFFFB300.toInt(),
                R.drawable.bg_aux_banner_warn
            )
            else -> setAuxBanner(
                "✅ AUX 辅摄已公开 · 可访问全部物理摄",
                0xFF00E676.toInt(),
                R.drawable.bg_aux_banner_ok
            )
        }
    }

    private fun setAuxBanner(message: String, color: Int, backgroundRes: Int) {
        txtAuxBanner.text = message
        txtAuxBanner.setTextColor(color)
        txtAuxBanner.setBackgroundResource(backgroundRes)
    }

    private fun showAuxUnlockDialog() {
        if (auxGrantInProgress || auxDialogLoading || !::txtAuxBanner.isInitialized) return
        auxDialogLoading = true
        val appPkg = packageName
        val statusSnapshot = lastAuxStatus
        auxIo.execute {
            val plans = runCatching { AuxCameraManager.getAuxPropPlan(appPkg) }.getOrElse { emptyList() }
            val backupExists = AuxCameraManager.hasBackup(this)
            mainHandler.post {
                auxDialogLoading = false
                if (isFinishing || isDestroyed) return@post
                if (plans.isEmpty()) {
                    Toast.makeText(this, "❌ 无法读取 AUX 属性，请稍后重试", Toast.LENGTH_LONG).show()
                    return@post
                }
                showAuxUnlockDialog(plans, backupExists, statusSnapshot)
            }
        }
    }

    private fun showAuxUnlockDialog(
        plans: List<AuxCameraManager.AuxPropPlan>,
        backupExists: Boolean,
        status: AuxCameraManager.AuxCameraStatus?
    ) {
        val hiddenIds = status?.hiddenPhysicalIds.orEmpty()
        val message = buildString {
            append("应用包名：").append(packageName).append('\n')
            if (hiddenIds.isNotEmpty()) {
                append("检测到隐藏物理摄：").append(hiddenIds.joinToString(", ")).append('\n')
            }
            append("将安全写入以下系统属性（每项 ≤ ").append(AuxCameraManager.MAX_PROP_LENGTH).append(" 字符）：\n\n")
            plans.forEach { plan ->
                append(plan.key).append('\n')
                append("→ ").append(plan.safeValue).append(" [").append(plan.safeValue.length).append("/")
                    .append(AuxCameraManager.MAX_PROP_LENGTH).append("]\n\n")
            }
            append("写入前会自动备份原始值，随后执行 ")
                .append("pkill -f cameraserver || killall cameraserver")
                .append(" 使白名单立即生效。")
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("一键 Root 解锁 AUX 辅摄")
            .setMessage(message)
            .setPositiveButton("确认写入 (Root)") { _, _ -> performAuxGrant() }
            .setNegativeButton("取消", null)

        if (backupExists) {
            builder.setNeutralButton("恢复原厂值") { _, _ -> performAuxRestore() }
        } else {
            builder.setNeutralButton("复制 ADB 命令") { _, _ ->
                val adbCmd = AuxCameraManager.buildAdbShellCommand(this)
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("ADB Command", adbCmd))
                Toast.makeText(this, "✅ 已复制 ADB 命令到剪贴板，可在电脑终端粘贴执行", Toast.LENGTH_LONG).show()
            }
        }
        builder.show()
    }

    private fun showAdbRootRequiredDialog(errorMessage: String?) {
        val adbCmd = AuxCameraManager.buildAdbShellCommand(this)
        val message = buildString {
            append("手机内部直接执行提权失败（userdebug 固件限制应用内部运行 su，或未授予 Root 权限）。\n\n")
            append("💡 解决方案（连着电脑 ADB 直接生效）：\n")
            append("请将手机连接电脑，并在电脑终端执行以下命令（已自动完成 91 字符安全精简与重启）：\n\n")
            append(adbCmd)
            append("\n\n或者在代码库根目录下直接运行脚本：\n")
            append("• Windows: enable_aux_cameras.bat\n")
            append("• Mac/Linux: ./enable_aux_cameras.sh\n\n")
            if (!errorMessage.isNullOrBlank()) {
                append("（底层报错: ").append(errorMessage.take(120)).append("）")
            }
        }

        AlertDialog.Builder(this)
            .setTitle("🔌 需连接 ADB 并具有 Root 权限")
            .setMessage(message)
            .setPositiveButton("📋 复制 ADB 命令") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("ADB Command", adbCmd))
                Toast.makeText(this, "✅ 已复制 ADB 命令到剪贴板，可在电脑终端粘贴执行", Toast.LENGTH_LONG).show()
                refreshAuxStatus()
            }
            .setNegativeButton("我知道了") { _, _ ->
                refreshAuxStatus()
            }
            .show()
    }

    private fun performAuxGrant() {
        if (auxGrantInProgress) return
        auxGrantInProgress = true
        auxStatusSeq++
        setAuxBanner(
            "⏳ 正在请求 Root 权限并写入 AUX 白名单…",
            0xFF80D8FF.toInt(),
            R.drawable.bg_aux_banner_busy
        )
        auxIo.execute {
            val result = AuxCameraManager.grantAuxWithRoot(this)
            mainHandler.post {
                auxGrantInProgress = false
                if (isFinishing || isDestroyed) return@post
                result.fold(
                    onSuccess = {
                        Toast.makeText(
                            this,
                            "✅ AUX 白名单写入成功，正在等待 cameraserver 重启并刷新…",
                            Toast.LENGTH_LONG
                        ).show()
                        log("AUX whitelist granted; waiting for cameraserver restart before refreshing camera list.")
                        setAuxBanner(
                            "⏳ cameraserver 正在重启，准备刷新相机列表…",
                            0xFF80D8FF.toInt(),
                            R.drawable.bg_aux_banner_busy
                        )
                        scheduleRefreshAfterAux(attempt = 0, delayMs = 1000L)
                    },
                    onFailure = { error ->
                        showAdbRootRequiredDialog(error.message ?: error.javaClass.simpleName)
                    }
                )
            }
        }
    }

    private fun performAuxRestore() {
        if (auxGrantInProgress) return
        auxGrantInProgress = true
        auxStatusSeq++
        setAuxBanner(
            "⏳ 正在恢复原始 AUX 属性…",
            0xFF80D8FF.toInt(),
            R.drawable.bg_aux_banner_busy
        )
        auxIo.execute {
            val result = AuxCameraManager.restoreOriginalAux(this)
            mainHandler.post {
                auxGrantInProgress = false
                if (isFinishing || isDestroyed) return@post
                result.fold(
                    onSuccess = {
                        Toast.makeText(
                            this,
                            "✅ 已恢复原厂 AUX 属性，正在等待 cameraserver 重启并刷新…",
                            Toast.LENGTH_LONG
                        ).show()
                        log("Original AUX whitelist restored; waiting for cameraserver restart.")
                        setAuxBanner(
                            "⏳ cameraserver 正在重启，准备刷新相机列表…",
                            0xFF80D8FF.toInt(),
                            R.drawable.bg_aux_banner_busy
                        )
                        scheduleRefreshAfterAux(attempt = 0, delayMs = 1000L)
                    },
                    onFailure = { error ->
                        Toast.makeText(
                            this,
                            "❌ 恢复原厂属性失败: ${error.message ?: error.javaClass.simpleName}",
                            Toast.LENGTH_LONG
                        ).show()
                        log("Restore AUX properties failed: ${error.message}")
                        refreshAuxStatus()
                    }
                )
            }
        }
    }

    private fun scheduleRefreshAfterAux(attempt: Int, delayMs: Long) {
        auxRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            auxRefreshRunnable = null
            refreshAfterAuxChange(attempt)
        }
        auxRefreshRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun refreshAfterAuxChange(attempt: Int) {
        if (isFinishing || isDestroyed) return
        try {
            cameraManager.cameraIdList
            loadCameraList(currentLogicalId)
            refreshAuxStatus()
        } catch (e: Exception) {
            if (attempt < 5) {
                scheduleRefreshAfterAux(attempt + 1, 700L)
            } else {
                Toast.makeText(
                    this,
                    "相机服务仍在重启，请稍后重试: ${e.message ?: e.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
                refreshAuxStatus()
            }
        }
    }

    // ---------- Camera Enumeration & Target Population ----------

    private fun loadCameraList(initialId: String) {
        val options = try {
            PhysicalCameraDiscovery.findLogicalMultiCameraOptions(cameraManager)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to enumerate logical multi-camera options", t)
            emptyList()
        }
        eligibleMultiCameraOptions = options

        if (options.isEmpty()) {
            showEmptyMultiCameraState()
            return
        }

        hasEligibleMultiCamera = true
        txtEmptyMultiCameraWarning.visibility = View.GONE
        spinnerBaseCamera.isEnabled = true
        setMultiCameraControlsEnabled(true)

        val ids = options.map { it.cameraId }
        val labels = options.map { it.displayName }
        spinnerBaseCamera.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)

        val initialIdx = ids.indexOf(initialId).takeIf { it >= 0 } ?: 0
        spinnerBaseCamera.setSelection(initialIdx)

        spinnerBaseCamera.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selectedId = ids.getOrNull(position) ?: return
                if (selectedId != currentLogicalId) {
                    currentLogicalId = selectedId
                    switchLogicalCamera(selectedId)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        currentLogicalId = ids[initialIdx]
        switchLogicalCamera(currentLogicalId)
    }

    private fun showEmptyMultiCameraState() {
        hasEligibleMultiCamera = false
        logicalInfo = null
        currentLogicalId = ""
        closeCamera()

        spinnerBaseCamera.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("No Logical Multi-Camera")
        )
        spinnerBaseCamera.isEnabled = false
        txtEmptyMultiCameraWarning.text =
            "⚠ 当前设备 HAL 未声明 LOGICAL_MULTI_CAMERA 能力（或未暴露物理子摄），物理多摄测试与 Session 配置已禁用。"
        txtEmptyMultiCameraWarning.visibility = View.VISIBLE
        txtCameraStatusBadge.text = "✕ NO LOGICAL MULTI-CAMERA"
        txtCameraStatusBadge.setTextColor(0xFFFF5252.toInt())
        rgCaptureTargets.removeAllViews()
        txtCaptureSummary.text = "当前设备不支持逻辑多摄流；已禁用拍照与会话配置，避免向单摄下发物理流导致 HAL Crash。"
        txtCaptureSummary.setTextColor(0xFFFFB300.toInt())
        setMultiCameraControlsEnabled(false)
        log("No eligible LOGICAL_MULTI_CAMERA camera with physical IDs found. Physical capture disabled.")
    }

    private fun setMultiCameraControlsEnabled(enabled: Boolean) {
        btnTakePicture.isEnabled = enabled
        spinnerStillResolution.isEnabled = enabled
        rgCaptureTargets.isEnabled = enabled
        for (i in 0 until rgCaptureTargets.childCount) {
            rgCaptureTargets.getChildAt(i).isEnabled = enabled
        }
        seekZoom.isEnabled = enabled
        btnQuickZoom1.isEnabled = enabled
        btnQuickZoom2.isEnabled = enabled
        btnQuickZoom3.isEnabled = enabled
    }

    private fun switchLogicalCamera(cameraId: String) {
        if (eligibleMultiCameraOptions.none { it.cameraId == cameraId }) {
            showEmptyMultiCameraState()
            return
        }
        log("Inspecting Camera ID $cameraId...")
        val info = PhysicalCameraDiscovery.queryCamera(cameraManager, cameraId)
        logicalInfo = info

        // Update zoom range
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            ?: Range(1.0f, chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f)
        currentZoom = 1.0f.coerceIn(zoomRange.lower, zoomRange.upper)
        syncZoomUi()

        if (zoomRange.lower < 1.0f) {
            btnQuickZoom1.text = ZoomMapping.label(zoomRange.lower)
            btnQuickZoom1.setOnClickListener { applyZoom(zoomRange.lower) }
            btnQuickZoom2.text = "1x"
            btnQuickZoom2.setOnClickListener { applyZoom(1.0f) }
            btnQuickZoom3.text = "2x"
            btnQuickZoom3.setOnClickListener { applyZoom(2.0f.coerceIn(zoomRange.lower, zoomRange.upper)) }
        } else {
            btnQuickZoom1.text = "1x"
            btnQuickZoom1.setOnClickListener { applyZoom(1.0f) }
            btnQuickZoom2.text = "2x"
            btnQuickZoom2.setOnClickListener { applyZoom(2.0f.coerceIn(zoomRange.lower, zoomRange.upper)) }
            btnQuickZoom3.text = "5x"
            btnQuickZoom3.setOnClickListener { applyZoom(5.0f.coerceIn(zoomRange.lower, zoomRange.upper)) }
        }

        // Update status badge
        if (info.isLogicalMultiCamera) {
            txtCameraStatusBadge.text = "✓ LOGICAL MULTI-CAM (${info.physicalCameras.size} Physicals: [${info.physicalCameras.joinToString(", ") { it.id }}])"
            txtCameraStatusBadge.setTextColor(0xFF00E676.toInt())
            log("Camera $cameraId is LOGICAL. Physical sub-cameras: ${info.physicalCameras.map { it.displayName }}")
        } else {
            txtCameraStatusBadge.text = "✕ STANDALONE SENSOR (Not a logical multi-camera)"
            txtCameraStatusBadge.setTextColor(0xFFFFB300.toInt())
            log("Camera $cameraId is NOT a logical multi-camera. Only standard capture supported.")
        }

        populateTargetOptions(info)
        reopenCameraAndSession()
    }

    private fun populateTargetOptions(info: LogicalCameraInfo) {
        rgCaptureTargets.removeAllViews()

        // 1. Logical Option
        val rbLogical = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Logical Camera (Default HAL Fusion)"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            tag = PhysicalCaptureTarget.Logical
            isChecked = true
        }
        rgCaptureTargets.addView(rbLogical)

        // 2. Physical Sub-Camera Options
        for (phys in info.physicalCameras) {
            val rbPhys = RadioButton(this).apply {
                id = View.generateViewId()
                text = "${phys.displayName} [setPhysicalCameraId('${phys.id}')]"
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                tag = PhysicalCaptureTarget.SinglePhysical(phys.id)
            }
            rgCaptureTargets.addView(rbPhys)
        }

        // 3. Concurrent All Option (if at least 2 physical cameras)
        if (info.physicalCameras.size >= 2) {
            val rbConcurrent = RadioButton(this).apply {
                id = View.generateViewId()
                text = "Concurrent Sync Capture (All ${info.physicalCameras.size} Physical Cameras)"
                setTextColor(0xFFFFCC00.toInt())
                textSize = 13f
                tag = PhysicalCaptureTarget.ConcurrentAll
            }
            rgCaptureTargets.addView(rbConcurrent)
        }

        selectedTarget = PhysicalCaptureTarget.Logical
        updateResolutionSpinner()

        rgCaptureTargets.setOnCheckedChangeListener { group, checkedId ->
            val checkedRb = group.findViewById<RadioButton>(checkedId) ?: return@setOnCheckedChangeListener
            val target = checkedRb.tag as? PhysicalCaptureTarget ?: PhysicalCaptureTarget.Logical
            selectedTarget = target
            log("Selected target changed: $target")
            updateResolutionSpinner()
            reconfigureSession()
        }
    }

    private fun updateResolutionSpinner() {
        val info = logicalInfo ?: return
        val availableSizes = when (val target = selectedTarget) {
            is PhysicalCaptureTarget.Logical -> info.supportedJpegSizes
            // Physical stills are YUV streams (see reconfigureSession), so offer YUV sizes
            is PhysicalCaptureTarget.SinglePhysical -> {
                info.physicalCameras.firstOrNull { it.id == target.physicalCameraId }?.supportedYuvSizes ?: emptyList()
            }
            is PhysicalCaptureTarget.ConcurrentAll -> {
                // Intersect or find compatible sizes across all physical cameras
                val allSizes = info.physicalCameras.map { it.supportedYuvSizes.toSet() }
                if (allSizes.isNotEmpty()) allSizes.reduce { acc, set -> acc.intersect(set) }.toList() else emptyList()
            }
        }.sortedByDescending { it.width * it.height }

        val sizeStrings = availableSizes.map { "${it.width}x${it.height} (${String.format(Locale.US, "%.1fMP", it.width * it.height / 1_000_000f)})" }
        spinnerStillResolution.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, sizeStrings)

        // Select sensible default (e.g. 12MP or first)
        val defaultIdx = availableSizes.indexOfFirst { it.width in 3840..4200 }.coerceAtLeast(0)
        spinnerStillResolution.setSelection(defaultIdx)
        selectedStillSize = availableSizes.getOrNull(defaultIdx) ?: Size(1920, 1080)

        spinnerStillResolution.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val newSize = availableSizes.getOrNull(position) ?: return
                if (newSize != selectedStillSize) {
                    selectedStillSize = newSize
                    log("Resolution changed to ${newSize.width}x${newSize.height}")
                    reconfigureSession()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    // ---------- Camera Opening & Session Setup ----------

    private fun reopenCameraAndSession() {
        closeCamera()
        if (!hasEligibleMultiCamera || currentLogicalId.isBlank()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), PERMISSIONS_REQUEST_CODE)
            return
        }
        openCamera()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val handler = backgroundHandler ?: return
        if (!hasEligibleMultiCamera || currentLogicalId.isBlank()) return
        log("Opening camera $currentLogicalId...")
        try {
            apiLog("CameraManager.openCamera(cameraId=$currentLogicalId)")
            cameraManager.openCamera(currentLogicalId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    apiLog("CameraDevice.StateCallback.onOpened(cameraId=${camera.id})")
                    cameraDevice = camera
                    log("Camera $currentLogicalId opened successfully.")
                    mainHandler.post { reconfigureSession() }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    apiLog("CameraDevice.StateCallback.onDisconnected(cameraId=${camera.id})")
                    log("Camera $currentLogicalId disconnected.")
                    closeCamera()
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    apiLog("CameraDevice.StateCallback.onError(cameraId=${camera.id}, error=${Camera2ApiNames.deviceError(error)})")
                    log("Camera $currentLogicalId onError: $error")
                    closeCamera()
                }
                override fun onClosed(camera: CameraDevice) {
                    apiLog("CameraDevice.StateCallback.onClosed(cameraId=${camera.id})")
                }
            }, handler)
        } catch (e: Exception) {
            apiLog("CameraManager.openCamera(cameraId=$currentLogicalId) threw ${e.javaClass.simpleName}: ${e.message}")
            log("Failed to open camera $currentLogicalId: ${e.message}")
        }
    }

    private fun reconfigureSession() {
        val camera = cameraDevice ?: return
        val texture = texturePreview.surfaceTexture ?: return
        val handler = backgroundHandler ?: return

        // Clean up previous readers & session
        captureSession?.let {
            apiLog("CameraCaptureSession.close() (previous session, before reconfigure)")
            it.close()
        }
        captureSession = null
        activeImageReaders.values.forEach { it.close() }
        activeImageReaders.clear()

        log("Configuring session for Target: $selectedTarget, Still Size: ${selectedStillSize.width}x${selectedStillSize.height}...")

        // 1. Preview OutputConfiguration (Logical stream)
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(texture)
        previewSurface = surface
        val previewConfig = OutputConfiguration(surface)

        val outputConfigs = mutableListOf(previewConfig)
        // Human-readable description of each OutputConfiguration, in the same order, for the API trace
        val outputDescs = mutableListOf("preview: SurfaceTexture ${previewSize.width}x${previewSize.height}, physicalCameraId=<none>")

        // 2. Still OutputConfigurations
        when (val target = selectedTarget) {
            is PhysicalCaptureTarget.Logical -> {
                val reader = ImageReader.newInstance(selectedStillSize.width, selectedStillSize.height, ImageFormat.JPEG, 2)
                activeImageReaders["logical"] = reader
                val stillConfig = OutputConfiguration(reader.surface)
                outputConfigs.add(stillConfig)
                outputDescs.add("logical: ImageReader ${selectedStillSize.width}x${selectedStillSize.height} JPEG, physicalCameraId=<none>")
                log("Added logical still stream: ${selectedStillSize.width}x${selectedStillSize.height}")
            }
            // Physical stills use YUV, not JPEG: the MTK HAL files every BLOB stream under the logical JPEG slot and
            // ignores its physicalCameraId, so a physical JPEG stream silently gets the master sensor's image.
            // Physical YUV streams go through the HAL's real physical-stream path; the app encodes JPEG itself.
            is PhysicalCaptureTarget.SinglePhysical -> {
                val reader = ImageReader.newInstance(selectedStillSize.width, selectedStillSize.height, ImageFormat.YUV_420_888, 2)
                activeImageReaders[target.physicalCameraId] = reader
                val stillConfig = OutputConfiguration(reader.surface).apply {
                    setPhysicalCameraId(target.physicalCameraId)
                }
                outputConfigs.add(stillConfig)
                outputDescs.add("${target.physicalCameraId}: ImageReader ${selectedStillSize.width}x${selectedStillSize.height} YUV_420_888, physicalCameraId=${target.physicalCameraId}")
                log("Added physical YUV still stream bound to ID ${target.physicalCameraId}: ${selectedStillSize.width}x${selectedStillSize.height}")
            }
            is PhysicalCaptureTarget.ConcurrentAll -> {
                val info = logicalInfo
                info?.physicalCameras?.forEach { phys ->
                    val size = phys.supportedYuvSizes.firstOrNull { it == selectedStillSize }
                        ?: phys.supportedYuvSizes.maxByOrNull { it.width * it.height } ?: selectedStillSize
                    val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
                    activeImageReaders[phys.id] = reader
                    val stillConfig = OutputConfiguration(reader.surface).apply {
                        setPhysicalCameraId(phys.id)
                    }
                    outputConfigs.add(stillConfig)
                    outputDescs.add("${phys.id}: ImageReader ${size.width}x${size.height} YUV_420_888, physicalCameraId=${phys.id}")
                    log("Added concurrent physical YUV stream for ID ${phys.id}: ${size.width}x${size.height}")
                }
            }
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputConfigs,
            mainExecutor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    apiLog("CameraCaptureSession.StateCallback.onConfigured()")
                    captureSession = session
                    log("CaptureSession CONFIGURED successfully!")
                    startRepeatingPreview()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    apiLog("CameraCaptureSession.StateCallback.onConfigureFailed()")
                    val errorMsg = "CaptureSession configuration FAILED on Camera $currentLogicalId with target $selectedTarget! HAL rejected physical stream combination."
                    log("ERROR: $errorMsg")
                    mainHandler.post { showCaptureError(errorMsg) }
                }
                override fun onReady(session: CameraCaptureSession) {
                    apiLog("CameraCaptureSession.StateCallback.onReady()")
                }
                override fun onActive(session: CameraCaptureSession) {
                    apiLog("CameraCaptureSession.StateCallback.onActive()")
                }
                override fun onClosed(session: CameraCaptureSession) {
                    apiLog("CameraCaptureSession.StateCallback.onClosed()")
                }
            }
        )

        val outputsTrace = outputDescs.mapIndexed { i, d -> "    [$i] $d" }.joinToString("\n")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val supported = camera.isSessionConfigurationSupported(sessionConfig)
                apiLog("CameraDevice.isSessionConfigurationSupported(SESSION_REGULAR) = $supported, outputs:\n$outputsTrace")
            } catch (e: Exception) {
                apiLog("CameraDevice.isSessionConfigurationSupported(SESSION_REGULAR) threw ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        try {
            apiLog("CameraDevice.createCaptureSession(SESSION_REGULAR), outputs:\n$outputsTrace")
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            apiLog("CameraDevice.createCaptureSession() threw ${e.javaClass.simpleName}: ${e.message}")
            log("Exception creating session: ${e.message}")
        }
    }

    private fun startRepeatingPreview() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = previewSurface ?: return
        val handler = backgroundHandler ?: return

        try {
            apiLog("CameraDevice.createCaptureRequest(${Camera2ApiNames.template(CameraDevice.TEMPLATE_PREVIEW)})")
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom)
            previewRequestBuilder = builder

            val sequenceId = session.setRepeatingRequest(builder.build(), previewCaptureCallback, handler)
            apiLog("CameraCaptureSession.setRepeatingRequest(targets=[preview], zoom=$currentZoom) -> sequenceId=$sequenceId")
        } catch (e: Exception) {
            apiLog("CameraCaptureSession.setRepeatingRequest() threw ${e.javaClass.simpleName}: ${e.message}")
            log("Failed to start repeating preview: ${e.message}")
        }
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val activePhysicalId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            val zoom = result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: currentZoom
            val aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: -1

            mainHandler.post {
                val activeLensText = if (activePhysicalId != null) {
                    val phys = logicalInfo?.physicalCameras?.firstOrNull { it.id == activePhysicalId }
                    "Active Preview Lens: Physical #$activePhysicalId (${phys?.lensDescription ?: "Sub-Camera"})"
                } else {
                    "Active Preview Lens: Default (Camera $currentLogicalId)"
                }
                txtActivePhysicalLens.text = activeLensText

                val aeStr = when (aeState) {
                    CaptureResult.CONTROL_AE_STATE_CONVERGED -> "AE Converged"
                    CaptureResult.CONTROL_AE_STATE_SEARCHING -> "AE Searching"
                    CaptureResult.CONTROL_AE_STATE_LOCKED -> "AE Locked"
                    CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> "Flash Req"
                    else -> "AE --"
                }
                txtPreviewMeta.text = "Preview: ${previewSize.width}x${previewSize.height} · Zoom ${ZoomMapping.label(zoom)} · $aeStr"
            }
        }

        // Per-frame preview completions are not traced (too noisy); only the abnormal callbacks are
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            apiLog("[preview] CaptureCallback.onCaptureFailed(${describeFailure(failure)})")
        }

        override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            apiLog("[preview] CaptureCallback.onCaptureBufferLost(stream=${streamKeyOf(target)}, frameNumber=$frameNumber)")
        }

        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            apiLog("[preview] CaptureCallback.onCaptureSequenceAborted(sequenceId=$sequenceId)")
        }
    }

    // ---------- Zoom Management ----------

    private fun syncZoomUi() {
        txtZoomMin.text = ZoomMapping.label(zoomRange.lower)
        txtZoomMax.text = ZoomMapping.label(zoomRange.upper)
        txtZoomLabel.text = ZoomMapping.label(currentZoom)
        seekZoom.progress = ZoomMapping.toProgress(currentZoom, seekZoom.max, zoomRange.lower, zoomRange.upper)
    }

    private fun applyZoom(zoom: Float) {
        currentZoom = zoom.coerceIn(zoomRange.lower, zoomRange.upper)
        txtZoomLabel.text = ZoomMapping.label(currentZoom)
        seekZoom.progress = ZoomMapping.toProgress(currentZoom, seekZoom.max, zoomRange.lower, zoomRange.upper)

        val builder = previewRequestBuilder ?: return
        val session = captureSession ?: return
        val handler = backgroundHandler ?: return
        try {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom)
            val sequenceId = session.setRepeatingRequest(builder.build(), previewCaptureCallback, handler)
            apiLog("CameraCaptureSession.setRepeatingRequest(targets=[preview], zoom=$currentZoom) -> sequenceId=$sequenceId")
        } catch (e: Exception) {
            apiLog("CameraCaptureSession.setRepeatingRequest() threw ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "Failed to apply zoom", e)
        }
    }

    // ---------- Still Capture Implementation ----------

    private fun performStillCapture() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val handler = backgroundHandler ?: return

        btnTakePicture.isEnabled = false
        val startTimeMs = SystemClock.elapsedRealtime()
        log("-----------------------------------------")
        log("Triggering still capture for $selectedTarget...")

        val builder = try {
            apiLog("CameraDevice.createCaptureRequest(${Camera2ApiNames.template(CameraDevice.TEMPLATE_STILL_CAPTURE)})")
            camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        } catch (e: Exception) {
            apiLog("CameraDevice.createCaptureRequest() threw ${e.javaClass.simpleName}: ${e.message}")
            log("Failed to create capture request: ${e.message}")
            btnTakePicture.isEnabled = hasEligibleMultiCamera
            return
        }

        // Apply zoom and JPEG orientation
        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom)
        val jpegOrientation = calculateJpegOrientation()
        builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)

        // Set target surfaces
        when (selectedTarget) {
            is PhysicalCaptureTarget.Logical -> {
                val reader = activeImageReaders["logical"]
                if (reader == null) {
                    log("Error: Logical ImageReader not configured!")
                    btnTakePicture.isEnabled = hasEligibleMultiCamera
                    return
                }
                builder.addTarget(reader.surface)
            }
            is PhysicalCaptureTarget.SinglePhysical -> {
                val targetPhysId = (selectedTarget as PhysicalCaptureTarget.SinglePhysical).physicalCameraId
                val reader = activeImageReaders[targetPhysId]
                    ?: run {
                        val errorMsg = "Physical ImageReader for ID $targetPhysId not configured!"
                        log("Error: $errorMsg")
                        btnTakePicture.isEnabled = hasEligibleMultiCamera
                        return
                    }
                builder.addTarget(reader.surface)
                log("Target Surface explicitly added for Physical ID: $targetPhysId")

                // Explicitly inject physical settings into native physicalCameraSettings map
                try {
                    builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON, targetPhysId)
                    builder.setPhysicalCameraKey(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE, targetPhysId)
                    apiLog("CaptureRequest.Builder.setPhysicalCameraKey(AE_MODE, AF_MODE, physicalCameraId=$targetPhysId) ok")
                    log("Injected physicalCameraSettings for Physical ID: $targetPhysId")
                } catch (e: Exception) {
                    apiLog("CaptureRequest.Builder.setPhysicalCameraKey(physicalCameraId=$targetPhysId) threw ${e.javaClass.simpleName}: ${e.message}")
                    log("setPhysicalCameraKey note: ${e.message}")
                }
            }
            is PhysicalCaptureTarget.ConcurrentAll -> {
                activeImageReaders.values.forEach { reader ->
                    builder.addTarget(reader.surface)
                }
                log("Added ${activeImageReaders.size} physical surfaces to concurrent capture request")
            }
        }

        // Setup image listeners for each reader
        val receivedImages = mutableListOf<CapturedImageItem>()
        val expectedImagesCount = activeImageReaders.size
        // Set on the main thread once the result arrives; the capture only succeeds when every stream also delivered its image
        var pendingReport: PhysicalCaptureReport? = null
        // EXIF values per stream key, taken from that stream's own (logical or physical) capture result
        var pendingExif: Map<String, CaptureExifInfo> = emptyMap()

        fun finishIfAllImagesReceived() {
            val report = pendingReport ?: return
            val images = synchronized(receivedImages) {
                if (receivedImages.size < expectedImagesCount) return
                receivedImages.toList()
            }
            val exifByStream = pendingExif
            pendingReport = null
            btnTakePicture.isEnabled = hasEligibleMultiCamera
            updateReportUI(report.copy(images = images))

            handler.post {
                for (item in images) {
                    val info = exifByStream.getValue(item.cameraId)
                    val tagged = try {
                        // Physical streams are YUV encoded by the app, so their JPEG needs the orientation too
                        val orientation = if (item.cameraId == "logical") null else jpegOrientation
                        CaptureExifInfo.applyTo(item.bytes, info, cacheDir, orientation)
                    } catch (e: Exception) {
                        val errorMsg = "Capture FAILED: could not write EXIF for stream '${item.cameraId}': ${e.message}"
                        log("FATAL: $errorMsg")
                        mainHandler.post { showCaptureError(errorMsg) }
                        return@post
                    }
                    log("EXIF written for stream '${item.cameraId}': $info")
                    mediaRepo.saveImage(tagged) { }
                }
            }
        }

        activeImageReaders.forEach { (targetKey, reader) ->
            reader.setOnImageAvailableListener({ r ->
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                apiLog("ImageReader.onImageAvailable(stream=$targetKey, ${image.width}x${image.height}, " +
                    "format=${Camera2ApiNames.imageFormat(image.format)}, timestamp=${image.timestamp})")
                val bytes = if (image.format == ImageFormat.YUV_420_888) ImageUtils.yuvToJpeg(image, YUV_JPEG_QUALITY)
                    else ImageUtils.imageToByteArray(image)
                val width = image.width
                val height = image.height
                image.close()

                synchronized(receivedImages) {
                    receivedImages.add(CapturedImageItem(targetKey, width, height, bytes))
                    log("Image buffer received from $targetKey: ${width}x$height (${bytes.size / 1024} KB)")

                    if (receivedImages.size == expectedImagesCount) {
                        mainHandler.post {
                            displayCapturedImages(receivedImages)
                            finishIfAllImagesReceived()
                        }
                    }
                }
            }, handler)
        }

        try {
            val request = builder.build()
            val sequenceId = session.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    apiLog("CaptureCallback.onCaptureStarted(frameNumber=$frameNumber, timestamp=$timestamp)")
                    log("Capture STARTED: Frame #$frameNumber (ts=$timestamp)")
                }

                override fun onCaptureProgressed(session: CameraCaptureSession, request: CaptureRequest, partialResult: CaptureResult) {
                    apiLog("CaptureCallback.onCaptureProgressed(frameNumber=${partialResult.frameNumber})")
                }

                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    val latencyMs = SystemClock.elapsedRealtime() - startTimeMs
                    val previewActiveId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                    val physResults = physicalCaptureResults(result)
                    val physicalTrace = physResults.map { (id, r) ->
                        "$id{exposure=${r.get(CaptureResult.SENSOR_EXPOSURE_TIME)}, iso=${r.get(CaptureResult.SENSOR_SENSITIVITY)}, " +
                            "focal=${r.get(CaptureResult.LENS_FOCAL_LENGTH)}, timestamp=${r.get(CaptureResult.SENSOR_TIMESTAMP)}}"
                    }
                    apiLog("CaptureCallback.onCaptureCompleted(frameNumber=${result.frameNumber}, sequenceId=${result.sequenceId}, " +
                        "LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID=$previewActiveId, physicalCameraResults=$physicalTrace)")
                    log("Capture COMPLETED in ${latencyMs}ms!")
                    log(" -> Target Stream: $selectedTarget")
                    log(" -> Preview Logical Stream Active Sensor: ID ${previewActiveId ?: "$currentLogicalId (Primary)"}")

                    // Extract physical metadata from TotalCaptureResult.physicalCameraResults
                    val physicalMetaMap = mutableMapOf<String, PhysicalLensMetadata>()
                    val selectedPhysicalId = (selectedTarget as? PhysicalCaptureTarget.SinglePhysical)?.physicalCameraId
                    val selectedPhysicalResult = selectedPhysicalId?.let { physResults[it] }
                    if (selectedPhysicalId != null) {
                        val detail = if (selectedPhysicalResult == null) {
                            "<missing>"
                        } else {
                            "{exposure=${selectedPhysicalResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)}, " +
                                "iso=${selectedPhysicalResult.get(CaptureResult.SENSOR_SENSITIVITY)}, " +
                                "focal=${selectedPhysicalResult.get(CaptureResult.LENS_FOCAL_LENGTH)}, " +
                                "aperture=${selectedPhysicalResult.get(CaptureResult.LENS_APERTURE)}}"
                        }
                        apiLog("TotalCaptureResult.physicalCameraResults[physicalCameraId=$selectedPhysicalId]=$detail")
                    }
                    log(" -> Physical Results returned in TotalCaptureResult.physicalCameraResults: ${physResults.keys}")

                    for ((physId, physRes) in physResults) {
                        val expTime = physRes.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                        val iso = physRes.get(CaptureResult.SENSOR_SENSITIVITY)
                        val focal = physRes.get(CaptureResult.LENS_FOCAL_LENGTH)
                        val aperture = physRes.get(CaptureResult.LENS_APERTURE)
                        val lensMeta = PhysicalLensMetadata(physId, expTime, iso, focal, aperture)
                        physicalMetaMap[physId] = lensMeta
                        log("    * Physical Camera #$physId Metadata: ${lensMeta.formattedSummary}")
                    }

                    // Every stream's image gets its EXIF from that stream's own result; a result that can't supply it fails the capture
                    val exifByStream = mutableMapOf<String, CaptureExifInfo>()
                    for (streamKey in activeImageReaders.keys) {
                        val streamResult: CaptureResult? = if (streamKey == "logical") result else physResults[streamKey]
                        val failReason = if (streamResult == null) {
                            "no physical result for requested Physical Camera '$streamKey' (keys returned: ${physResults.keys})"
                        } else {
                            when (val parsed = CaptureExifInfo.parse(
                                streamResult.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                                streamResult.get(CaptureResult.SENSOR_SENSITIVITY),
                                streamResult.get(CaptureResult.LENS_FOCAL_LENGTH),
                                streamResult.get(CaptureResult.LENS_APERTURE)
                            )) {
                                is CaptureExifInfo.Parsed.Ok -> { exifByStream[streamKey] = parsed.info; null }
                                is CaptureExifInfo.Parsed.Missing ->
                                    "EXIF unavailable: result for stream '$streamKey' lacks ${parsed.keys}, sensor '$streamKey' did not produce this frame"
                            }
                        }
                        if (failReason != null) {
                            failCapture(failReason, result.frameNumber)
                            return
                        }
                    }

                    mainHandler.post {
                        pendingExif = exifByStream
                        pendingReport = PhysicalCaptureReport(
                            target = selectedTarget,
                            activePhysicalId = previewActiveId,
                            latencyMs = latencyMs,
                            timestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L,
                            physicalMetadata = physicalMetaMap,
                            images = emptyList(),
                            isSuccess = true
                        )
                        finishIfAllImagesReceived()
                        if (pendingReport == null) return@post

                        // A requested stream that never delivers its image is a buffer error, even if the HAL didn't report one
                        mainHandler.postDelayed({
                            if (pendingReport == null) return@postDelayed
                            val receivedKeys = synchronized(receivedImages) { receivedImages.map { it.cameraId }.toSet() }
                            val missing = activeImageReaders.keys - receivedKeys
                            failCapture("buffer error: no image for stream(s) $missing within ${IMAGE_ARRIVAL_TIMEOUT_MS}ms after capture completed", result.frameNumber)
                        }, IMAGE_ARRIVAL_TIMEOUT_MS)
                    }
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    apiLog("CaptureCallback.onCaptureFailed(${describeFailure(failure)})")
                    failCapture("HAL CaptureFailure ${describeFailure(failure)}", failure.frameNumber)
                }

                // A physical stream the HAL could not produce shows up here (buffer error) instead of an image
                override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
                    val streamKey = streamKeyOf(target)
                    apiLog("CaptureCallback.onCaptureBufferLost(stream=$streamKey, frameNumber=$frameNumber)")
                    failCapture("buffer lost for stream '$streamKey'", frameNumber)
                }

                override fun onCaptureSequenceCompleted(session: CameraCaptureSession, sequenceId: Int, frameNumber: Long) {
                    apiLog("CaptureCallback.onCaptureSequenceCompleted(sequenceId=$sequenceId, frameNumber=$frameNumber)")
                }

                override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                    apiLog("CaptureCallback.onCaptureSequenceAborted(sequenceId=$sequenceId)")
                }

                /**
                 * Single capture-fail path: HAL failures and the checks done here (missing EXIF metadata, missing image)
                 * all end the capture the same way: nothing is saved and a dialog explains why. Every callback is still
                 * traced above; only the first failure raises the dialog.
                 */
                private val failed = AtomicBoolean(false)

                private fun failCapture(reason: String, frameNumber: Long) {
                    if (!failed.compareAndSet(false, true)) return
                    val latencyMs = SystemClock.elapsedRealtime() - startTimeMs
                    val errorMsg = "Capture FAILED on camera $currentLogicalId with target $selectedTarget! Reason: $reason, FrameNumber=$frameNumber in ${latencyMs}ms"
                    log("FATAL: $errorMsg")
                    mainHandler.post {
                        pendingReport = null
                        showCaptureError(errorMsg)
                    }
                }
            }, handler)
            // Still requests target every configured ImageReader of this session (see the when() above)
            apiLog("CameraCaptureSession.capture(${describeRequest(request, activeImageReaders.keys)}) -> sequenceId=$sequenceId")
        } catch (e: Exception) {
            apiLog("CameraCaptureSession.capture() threw ${e.javaClass.simpleName}: ${e.message}")
            val errorMsg = "Exception issuing capture request on camera $currentLogicalId with target $selectedTarget: ${e.message}"
            log(errorMsg)
            showCaptureError(errorMsg)
        }
    }

    private fun showCaptureError(errorMsg: String) {
        btnTakePicture.isEnabled = hasEligibleMultiCamera
        txtCaptureSummary.text = errorMsg
        txtCaptureSummary.setTextColor(0xFFFF5252.toInt())
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Capture failed")
            .setMessage(errorMsg)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Which configured output a surface belongs to: "preview", "logical", or a physical camera ID. */
    private fun streamKeyOf(surface: Surface): String = when (surface) {
        previewSurface -> "preview"
        else -> activeImageReaders.entries.firstOrNull { it.value.surface == surface }?.key ?: "unknown"
    }

    @Suppress("DEPRECATION")
    private fun physicalCaptureResults(result: TotalCaptureResult): Map<String, CaptureResult> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) result.physicalCameraResults else emptyMap()

    private fun describeFailure(failure: CaptureFailure): String {
        val physicalId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) failure.physicalCameraId else null
        return "reason=${Camera2ApiNames.failureReason(failure.reason)}, frameNumber=${failure.frameNumber}, " +
            "sequenceId=${failure.sequenceId}, wasImageCaptured=${failure.wasImageCaptured()}, " +
            "physicalCameraId=${physicalId ?: "<none: whole request>"}"
    }

    /** [targets] are the stream keys the request was built with ("preview", "logical" or physical camera IDs). */
    private fun describeRequest(request: CaptureRequest, targets: Collection<String>): String {
        return "targets=$targets, captureIntent=${Camera2ApiNames.captureIntent(request.get(CaptureRequest.CONTROL_CAPTURE_INTENT))}, " +
            "noiseReductionMode=${request.get(CaptureRequest.NOISE_REDUCTION_MODE)}, zoom=${request.get(CaptureRequest.CONTROL_ZOOM_RATIO)}"
    }

    private fun calculateJpegOrientation(): Int {
        val chars = cameraManager.getCameraCharacteristics(currentLogicalId)
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        return JpegOrientation.fromDeviceOrientation(sensorOrientation, JpegOrientation.ORIENTATION_UNKNOWN, front)
    }

    private fun updateReportUI(report: PhysicalCaptureReport) {
        val targetDesc = when (val t = report.target) {
            is PhysicalCaptureTarget.Logical -> "Logical Stream (HAL Auto-Fusion)"
            is PhysicalCaptureTarget.SinglePhysical -> "Physical Stream #$${t.physicalCameraId}"
            is PhysicalCaptureTarget.ConcurrentAll -> "Concurrent All Physical Streams"
        }
        val previewActiveDesc = "Preview Logical Stream Active Sensor: ID ${report.activePhysicalId ?: "$currentLogicalId (Primary)"}"
        val physicalResultReceived = when (val t = report.target) {
            is PhysicalCaptureTarget.SinglePhysical -> {
                if (report.physicalMetadata.containsKey(t.physicalCameraId)) {
                    "�?HAL Returned Physical #${t.physicalCameraId} Result"
                } else {
                    "�?Physical #${t.physicalCameraId} Result Not Found"
                }
            }
            is PhysicalCaptureTarget.ConcurrentAll -> "�?Physical Results: ${report.physicalMetadata.keys.joinToString()}"
            else -> "Logical Metadata"
        }

        txtCaptureSummary.text = "�?Target Stream: $targetDesc\n" +
                "�?$previewActiveDesc\n" +
                "�?Result: $physicalResultReceived · Latency: ${report.latencyMs}ms"
        txtCaptureSummary.setTextColor(0xFF00E676.toInt())

        if (report.physicalMetadata.isNotEmpty()) {
            val details = StringBuilder("Physical Metadata Details:\n")
            report.physicalMetadata.values.forEach { meta ->
                details.append("�?").append(meta.formattedSummary).append("\n")
            }
            txtPhysicalMetadataDetails.text = details.toString().trimEnd()
        } else {
            txtPhysicalMetadataDetails.text = "Physical metadata: None returned in TotalCaptureResult (HAL did not populate physical results)."
        }
    }

    private fun displayCapturedImages(images: List<CapturedImageItem>) {
        containerThumbnails.removeAllViews()
        for (item in images) {
            val card = layoutInflater.inflate(R.layout.item_stream_row, containerThumbnails, false) // or construct view
            val view = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(8, 4, 8, 4)
            }

            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(220, 220)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF222222.toInt())
            }

            val tv = TextView(this).apply {
                text = "${item.cameraId}: ${item.width}x${item.height}"
                textSize = 10f
                setTextColor(0xFFFFFFFF.toInt())
            }

            // Decode thumbnail
            try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                val bmp = BitmapFactory.decodeByteArray(item.bytes, 0, item.bytes.size, opts)
                iv.setImageBitmap(bmp)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to decode thumbnail", e)
            }

            view.addView(iv)
            view.addView(tv)
            containerThumbnails.addView(view)
        }
    }

    /** Camera2 API trace: one line per call or callback, under [API_TAG], also mirrored to the on-screen console. */
    private fun apiLog(message: String) {
        Log.i(API_TAG, message)
        appendConsole("[API] $message")
    }

    private fun log(message: String) {
        Log.d(TAG, message)
        appendConsole(message)
    }

    private fun appendConsole(message: String) {
        mainHandler.post {
            val timestamp = timeFormat.format(Date())
            val currentText = txtLogConsole.text.toString()
            val newEntry = "[$timestamp] $message\n"
            val combined = if (currentText.length > 5000) currentText.takeLast(4000) + newEntry else currentText + newEntry
            txtLogConsole.text = combined
        }
    }

    private fun closeCamera() {
        captureSession?.let {
            apiLog("CameraCaptureSession.close()")
            it.close()
        }
        captureSession = null
        cameraDevice?.let {
            apiLog("CameraDevice.close(cameraId=${it.id})")
            it.close()
        }
        cameraDevice = null
        activeImageReaders.values.forEach { it.close() }
        activeImageReaders.clear()
        previewSurface?.release()
        previewSurface = null
    }
}
