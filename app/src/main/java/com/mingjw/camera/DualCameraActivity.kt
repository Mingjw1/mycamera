package com.mingjw.camera

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.TextureView
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mingjw.camera.core.MediaRepository
import com.mingjw.camera.core.concurrent.DualCameraController
import com.mingjw.camera.core.concurrent.DualCameraDiscovery
import com.mingjw.camera.core.concurrent.DualCameraError
import com.mingjw.camera.core.concurrent.DualCameraFailureKind
import com.mingjw.camera.core.concurrent.DualCameraRole

/**
 * Concurrent front + back camera screen. Two independent Camera2 pipelines render side by side
 * (split mode) or as a full-screen primary with a rounded floating PiP card. The shutter fires one
 * JPEG capture on both pipelines at the same time and saves both through MediaRepository.
 */
class DualCameraActivity : AppCompatActivity(), DualCameraController.Listener {

    private enum class LayoutMode { SPLIT, PIP }

    private lateinit var cameraManager: CameraManager
    private lateinit var mediaRepo: MediaRepository

    private lateinit var previewContainer: ConstraintLayout
    private lateinit var texturePrimary: TextureView
    private lateinit var textureSecondary: TextureView
    private lateinit var cardSecondary: CardView
    private lateinit var splitDivider: View
    private lateinit var pipHint: TextView
    private lateinit var spinnerPrimary: Spinner
    private lateinit var spinnerSecondary: Spinner
    private lateinit var btnModeSplit: Button
    private lateinit var btnModePip: Button
    private lateinit var btnSwap: Button
    private lateinit var btnShutter: ImageButton
    private lateinit var imgThumbPrimary: ImageView
    private lateinit var imgThumbSecondary: ImageView
    private lateinit var txtStatus: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var controller: DualCameraController? = null
    private var restartRunnable: Runnable? = null

    private var cameraIds: List<String> = emptyList()
    private var facingById: Map<String, Int> = emptyMap()
    private var recommendedPairs: List<DualCameraDiscovery.DualCameraPair> = emptyList()
    private var selectedPrimaryId: String = "0"
    private var selectedSecondaryId: String = "1"
    private var cameraSourceReady = false
    private var activityResumed = false
    private var suppressSpinnerCallbacks = false

    private var layoutMode = LayoutMode.SPLIT
    private lateinit var splitConstraints: ConstraintSet
    private lateinit var pipConstraints: ConstraintSet

    private val previewingRoles = mutableSetOf<DualCameraRole>()
    private var captureBusy = false
    private var activeSnapshotId = 0L
    private val snapshotResults = mutableMapOf<DualCameraRole, Boolean>()
    private val snapshotMessages = mutableMapOf<DualCameraRole, String>()
    private var maxCameraRetryCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dual_camera)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        mediaRepo = MediaRepository(this)
        bindViews()
        buildModeConstraints()
        setupListeners()
        applyLayoutMode(LayoutMode.SPLIT)
        updateShutterEnabled()

        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                PERMISSIONS_REQUEST_CODE
            )
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (hasCameraPermission()) ensureCameraSessionReady()
    }

    override fun onPause() {
        activityResumed = false
        cancelPendingRestart()
        releaseController()
        super.onPause()
    }

    override fun onDestroy() {
        cancelPendingRestart()
        releaseController()
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSIONS_REQUEST_CODE) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            ensureCameraSessionReady()
        } else {
            updateStatus("❌ 未授予相机权限，无法开启前后双摄", error = true)
            Toast.makeText(this, "需要相机权限才能开启双摄", Toast.LENGTH_LONG).show()
            updateShutterEnabled()
        }
    }

    private fun bindViews() {
        previewContainer = findViewById(R.id.preview_container)
        texturePrimary = findViewById(R.id.texture_primary)
        textureSecondary = findViewById(R.id.texture_secondary)
        cardSecondary = findViewById(R.id.card_secondary)
        splitDivider = findViewById(R.id.split_divider)
        pipHint = findViewById(R.id.txt_pip_hint)
        spinnerPrimary = findViewById(R.id.spinner_primary)
        spinnerSecondary = findViewById(R.id.spinner_secondary)
        btnModeSplit = findViewById(R.id.btn_mode_split)
        btnModePip = findViewById(R.id.btn_mode_pip)
        btnSwap = findViewById(R.id.btn_swap)
        btnShutter = findViewById(R.id.btn_shutter)
        imgThumbPrimary = findViewById(R.id.img_thumb_primary)
        imgThumbSecondary = findViewById(R.id.img_thumb_secondary)
        txtStatus = findViewById(R.id.txt_dual_status)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildModeConstraints() {
        splitConstraints = ConstraintSet().apply { clone(previewContainer) }

        pipConstraints = ConstraintSet().apply {
            clone(previewContainer)
            setVisibility(R.id.split_divider, View.GONE)

            // Primary fills the whole preview area.
            connect(R.id.texture_primary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.texture_primary, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            connect(R.id.texture_primary, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.texture_primary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            setVerticalWeight(R.id.texture_primary, 0f)

            // Secondary floats in the top-right corner at 140dp x 200dp.
            clear(R.id.card_secondary, ConstraintSet.START)
            clear(R.id.card_secondary, ConstraintSet.BOTTOM)
            connect(R.id.card_secondary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.card_secondary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            setVerticalWeight(R.id.card_secondary, 0f)
            setMargin(R.id.card_secondary, ConstraintSet.TOP, dp(12))
            setMargin(R.id.card_secondary, ConstraintSet.END, dp(12))
            constrainWidth(R.id.card_secondary, dp(140))
            constrainHeight(R.id.card_secondary, dp(200))
        }
    }

    private fun applyLayoutMode(mode: LayoutMode) {
        layoutMode = mode
        when (mode) {
            LayoutMode.SPLIT -> {
                splitConstraints.applyTo(previewContainer)
                splitDivider.visibility = View.VISIBLE
                cardSecondary.radius = 0f
                cardSecondary.cardElevation = 0f
                cardSecondary.foreground = null
                cardSecondary.clipToOutline = false
                pipHint.visibility = View.GONE
                cardSecondary.setOnClickListener(null)
                cardSecondary.isClickable = false
                cardSecondary.isFocusable = false
                btnModeSplit.backgroundTintList = ColorStateList.valueOf(COLOR_ACTIVE_MODE)
                btnModePip.backgroundTintList = ColorStateList.valueOf(COLOR_INACTIVE_MODE)
            }
            LayoutMode.PIP -> {
                pipConstraints.applyTo(previewContainer)
                splitDivider.visibility = View.GONE
                cardSecondary.radius = dp(16).toFloat()
                cardSecondary.cardElevation = dp(12).toFloat()
                cardSecondary.foreground = ContextCompat.getDrawable(this, R.drawable.bg_pip_stroke)
                cardSecondary.clipToOutline = true
                pipHint.visibility = View.VISIBLE
                cardSecondary.setOnClickListener { swapCameras() }
                cardSecondary.isClickable = true
                cardSecondary.isFocusable = true
                btnModeSplit.backgroundTintList = ColorStateList.valueOf(COLOR_INACTIVE_MODE)
                btnModePip.backgroundTintList = ColorStateList.valueOf(COLOR_ACTIVE_MODE)
            }
        }
        previewContainer.requestLayout()
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        btnModeSplit.setOnClickListener { applyLayoutMode(LayoutMode.SPLIT) }
        btnModePip.setOnClickListener { applyLayoutMode(LayoutMode.PIP) }
        btnSwap.setOnClickListener { swapCameras() }
        btnShutter.setOnClickListener { onShutterClick() }

        spinnerPrimary.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallbacks) return
                val newId = cameraIds.getOrNull(position) ?: return
                if (newId == selectedPrimaryId) return
                if (newId == selectedSecondaryId) {
                    revertSpinnerSelection()
                    Toast.makeText(this@DualCameraActivity, "Primary 与 Secondary 不能选择同一颗相机", Toast.LENGTH_SHORT).show()
                    return
                }
                selectedPrimaryId = newId
                onManualPairChanged()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerSecondary.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallbacks) return
                val newId = cameraIds.getOrNull(position) ?: return
                if (newId == selectedSecondaryId) return
                if (newId == selectedPrimaryId) {
                    revertSpinnerSelection()
                    Toast.makeText(this@DualCameraActivity, "Primary 与 Secondary 不能选择同一颗相机", Toast.LENGTH_SHORT).show()
                    return
                }
                selectedSecondaryId = newId
                onManualPairChanged()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun ensureCameraSessionReady() {
        if (!activityResumed || !hasCameraPermission() || isFinishing || isDestroyed) return
        if (!cameraSourceReady) loadCameras()
        if (!cameraSourceReady) return
        if (controller != null || restartRunnable != null) return
        if (cameraIds.size < 2 || selectedPrimaryId == selectedSecondaryId) {
            updateStatus("⚠️ 需要两颗不同的相机才能开启双摄", error = true)
            updateShutterEnabled()
            return
        }
        openController()
    }

    private fun loadCameras() {
        val ids = try {
            cameraManager.cameraIdList?.toList().orEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read cameraIdList", t)
            emptyList()
        }
        if (ids.isEmpty()) {
            cameraSourceReady = true
            updateStatus("❌ 未检测到可用相机", error = true)
            return
        }
        val facings = LinkedHashMap<String, Int>(ids.size)
        for (id in ids) {
            try {
                val facing = cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                if (facing != null) facings[id] = facing
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to read characteristics for camera $id", t)
            }
        }
        cameraIds = ids
        facingById = facings
        recommendedPairs = DualCameraDiscovery.getRecommendedPairs(cameraManager)

        val defaultPair = recommendedPairs.firstOrNull()
        if (defaultPair != null) {
            selectedPrimaryId = defaultPair.primaryId
            selectedSecondaryId = defaultPair.secondaryId
        } else {
            selectedPrimaryId = ids.firstOrNull { facings[it] == CameraCharacteristics.LENS_FACING_BACK }
                ?: ids.first()
            selectedSecondaryId = ids.firstOrNull {
                facings[it] == CameraCharacteristics.LENS_FACING_FRONT && it != selectedPrimaryId
            } ?: ids.firstOrNull { it != selectedPrimaryId }
                ?: selectedPrimaryId
        }
        populateSpinners()
        cameraSourceReady = true
        if (cameraIds.size < 2 || selectedPrimaryId == selectedSecondaryId) {
            updateStatus("⚠️ 仅检测到一颗可用相机，无法同时开启前后双摄", error = true)
        } else {
            val source = if (isOfficialPair(selectedPrimaryId, selectedSecondaryId)) "官方并发组合" else "兼容回退配对"
            updateStatus("⏳ 准备开启双摄 · $source · Primary ID $selectedPrimaryId / Secondary ID $selectedSecondaryId")
        }
        updateShutterEnabled()
    }

    private fun cameraLabel(id: String): String {
        val facing = when (facingById[id]) {
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }
        val official = if (recommendedPairs.any {
                it.isOfficialConcurrent && (it.primaryId == id || it.secondaryId == id)
            }) " ★" else ""
        return "ID $id · $facing$official"
    }

    private fun populateSpinners() {
        suppressSpinnerCallbacks = true
        val labels = cameraIds.map { cameraLabel(it) }
        spinnerPrimary.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            labels
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinnerSecondary.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            labels
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinnerPrimary.setSelection(cameraIds.indexOf(selectedPrimaryId).coerceAtLeast(0), false)
        spinnerSecondary.setSelection(cameraIds.indexOf(selectedSecondaryId).coerceAtLeast(0), false)
        suppressSpinnerCallbacks = false
    }

    private fun revertSpinnerSelection() {
        suppressSpinnerCallbacks = true
        spinnerPrimary.setSelection(cameraIds.indexOf(selectedPrimaryId).coerceAtLeast(0), false)
        spinnerSecondary.setSelection(cameraIds.indexOf(selectedSecondaryId).coerceAtLeast(0), false)
        suppressSpinnerCallbacks = false
    }

    private fun isOfficialPair(firstId: String, secondId: String): Boolean =
        recommendedPairs.any { pair ->
            pair.isOfficialConcurrent &&
                ((pair.primaryId == firstId && pair.secondaryId == secondId) ||
                    (pair.primaryId == secondId && pair.secondaryId == firstId))
        }

    private fun onManualPairChanged() {
        if (captureBusy) return
        clearThumbnails()
        val official = isOfficialPair(selectedPrimaryId, selectedSecondaryId)
        val source = if (official) "官方并发组合" else "兼容回退配对"
        updateStatus("⏳ 正在切换镜头组合 · $source · Primary ID $selectedPrimaryId / Secondary ID $selectedSecondaryId…")
        restartController()
    }

    private fun swapCameras() {
        if (captureBusy) {
            Toast.makeText(this, "正在拍照，请稍候再互换视角", Toast.LENGTH_SHORT).show()
            return
        }
        if (cameraIds.size < 2 || selectedPrimaryId == selectedSecondaryId) return
        val previousPrimary = selectedPrimaryId
        selectedPrimaryId = selectedSecondaryId
        selectedSecondaryId = previousPrimary
        suppressSpinnerCallbacks = true
        spinnerPrimary.setSelection(cameraIds.indexOf(selectedPrimaryId).coerceAtLeast(0), false)
        spinnerSecondary.setSelection(cameraIds.indexOf(selectedSecondaryId).coerceAtLeast(0), false)
        suppressSpinnerCallbacks = false
        swapThumbnails()
        updateStatus("🔄 已互换前后视角 · 正在重新打开双摄…")
        restartController()
    }

    private fun restartController(delayMs: Long = SWITCH_RESTART_DELAY_MS) {
        cancelPendingRestart()
        releaseController()
        if (!activityResumed || isFinishing || isDestroyed) return
        val runnable = Runnable {
            restartRunnable = null
            if (!activityResumed || isFinishing || isDestroyed) return@Runnable
            if (hasCameraPermission() && cameraIds.size >= 2 && selectedPrimaryId != selectedSecondaryId) {
                openController()
            }
        }
        restartRunnable = runnable
        uiHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingRestart() {
        restartRunnable?.let { uiHandler.removeCallbacks(it) }
        restartRunnable = null
    }

    private fun openController() {
        if (controller != null || !hasCameraPermission() || isFinishing || isDestroyed) return
        previewingRoles.clear()
        captureBusy = false
        activeSnapshotId = 0L
        snapshotResults.clear()
        snapshotMessages.clear()
        updateStatus("⏳ 正在并发打开双摄 · Primary ID $selectedPrimaryId / Secondary ID $selectedSecondaryId…")
        val newController = DualCameraController(
            cameraManager = cameraManager,
            mediaRepository = mediaRepo,
            primaryTextureView = texturePrimary,
            secondaryTextureView = textureSecondary,
            listener = this,
            primaryId = selectedPrimaryId,
            secondaryId = selectedSecondaryId
        )
        controller = newController
        updateShutterEnabled()
        newController.start()
    }

    private fun releaseController() {
        val current = controller
        controller = null
        current?.release()
        previewingRoles.clear()
        captureBusy = false
        activeSnapshotId = 0L
        snapshotResults.clear()
        snapshotMessages.clear()
        if (::btnShutter.isInitialized) updateShutterEnabled()
    }

    override fun onPreviewStarted(role: DualCameraRole) {
        maxCameraRetryCount = 0
        if (controller == null) return
        previewingRoles.add(role)
        if (previewingRoles.size >= 2) {
            val source = if (isOfficialPair(selectedPrimaryId, selectedSecondaryId)) "官方并发组合" else "兼容回退配对"
            val current = controller
            val sizes = if (current != null) {
                val primary = current.primaryPipeline.previewSize
                val secondary = current.secondaryPipeline.previewSize
                " · 预览 ${primary.width}x${primary.height} / ${secondary.width}x${secondary.height}"
            } else ""
            updateStatus("✅ 双摄预览中 · $source$sizes")
        } else {
            updateStatus("⏳ 双摄启动中 (${previewingRoles.size}/2)…")
        }
        updateShutterEnabled()
    }

    override fun onPipelineError(error: DualCameraError) {
        Log.e(TAG, "Pipeline error: role=${error.role} kind=${error.kind} detail=${error.detail}")
        if (error.kind == DualCameraFailureKind.MAX_CAMERAS_IN_USE && maxCameraRetryCount < 1) {
            maxCameraRetryCount++
            updateStatus("⏳ 底层硬件正在释放上一路相机通道，等待重试 (${maxCameraRetryCount}/1)…")
            restartController(delayMs = 600L)
            return
        }
        maxCameraRetryCount = 0
        val message = error.friendlyMessage()
        cancelPendingRestart()
        releaseController()
        updateStatus("❌ $message", error = true)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun onShutterClick() {
        if (captureBusy) return
        val current = controller
        if (current == null || previewingRoles.size < 2) {
            Toast.makeText(this, "双摄尚未就绪，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        captureBusy = true
        snapshotResults.clear()
        snapshotMessages.clear()
        activeSnapshotId = 0L
        updateShutterEnabled()
        val snapshotId = current.takeDualSnapshot()
        if (snapshotId == 0L) {
            captureBusy = false
            updateShutterEnabled()
            Toast.makeText(this, "双摄尚未就绪，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        activeSnapshotId = snapshotId
        updateStatus("📸 正在同步抓拍前后双摄…")
    }

    override fun onSnapshotSaved(
        role: DualCameraRole,
        snapshotId: Long,
        bitmap: Bitmap?,
        fileNameTag: String
    ) {
        completeSnapshotRole(role, snapshotId, saved = true, bitmap = bitmap, failureMessage = null)
    }

    override fun onSnapshotFailed(role: DualCameraRole, snapshotId: Long, message: String) {
        completeSnapshotRole(role, snapshotId, saved = false, bitmap = null, failureMessage = message)
    }

    private fun completeSnapshotRole(
        role: DualCameraRole,
        snapshotId: Long,
        saved: Boolean,
        bitmap: Bitmap?,
        failureMessage: String?
    ) {
        if (snapshotId != activeSnapshotId) return
        if (snapshotResults.containsKey(role)) return
        snapshotResults[role] = saved
        if (!saved) {
            snapshotMessages[role] = failureMessage ?: "抓拍失败"
        } else if (role == DualCameraRole.PRIMARY) {
            renderThumbnail(imgThumbPrimary, bitmap)
        } else {
            renderThumbnail(imgThumbSecondary, bitmap)
        }

        if (snapshotResults.size < 2) {
            updateStatus(
                if (saved) "📸 已保存 ${role.label}，等待另一路…" else "⚠️ ${role.label} 抓拍失败，等待另一路…",
                error = !saved
            )
            return
        }

        val savedCount = snapshotResults.values.count { it }
        captureBusy = false
        updateShutterEnabled()
        when (savedCount) {
            2 -> {
                updateStatus("✅ 双摄同步拍照成功 · IMG_DUAL_PRIMARY / IMG_DUAL_SECONDARY")
                Toast.makeText(this, "✅ 双摄同步拍照成功：已保存 Primary 与 Secondary 两张照片", Toast.LENGTH_LONG).show()
            }
            1 -> {
                updateStatus("⚠️ 仅保存 1/2 张照片，另一路抓拍失败", error = true)
                Toast.makeText(this, "⚠️ 仅保存 1/2 张照片，请查看状态信息", Toast.LENGTH_LONG).show()
            }
            else -> {
                val detail = snapshotMessages.values.firstOrNull() ?: "请重试"
                updateStatus("❌ 双摄拍照失败：$detail", error = true)
                Toast.makeText(this, "❌ 双摄拍照失败：$detail", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun renderThumbnail(view: ImageView, bitmap: Bitmap?) {
        view.setImageBitmap(bitmap)
        view.setBackgroundColor(if (bitmap != null) 0xFF000000.toInt() else 0xFF2A2A2A.toInt())
    }

    private fun clearThumbnails() {
        renderThumbnail(imgThumbPrimary, null)
        renderThumbnail(imgThumbSecondary, null)
    }

    private fun swapThumbnails() {
        val primary = imgThumbPrimary.drawable
        val secondary = imgThumbSecondary.drawable
        imgThumbPrimary.setImageDrawable(secondary)
        imgThumbSecondary.setImageDrawable(primary)
    }

    private fun updateStatus(text: String, error: Boolean = false) {
        if (!::txtStatus.isInitialized) return
        txtStatus.text = text
        txtStatus.setTextColor(if (error) COLOR_ERROR else COLOR_STATUS_OK)
    }

    private fun updateShutterEnabled() {
        if (!::btnShutter.isInitialized) return
        val ready = controller != null && previewingRoles.size >= 2
        btnShutter.isEnabled = ready && !captureBusy
        btnShutter.alpha = if (ready && !captureBusy) 1f else 0.45f
        val canEdit = cameraSourceReady && !captureBusy
        spinnerPrimary.isEnabled = canEdit
        spinnerSecondary.isEnabled = canEdit
        btnSwap.isEnabled = canEdit && cameraIds.size >= 2 && selectedPrimaryId != selectedSecondaryId
        btnSwap.alpha = if (btnSwap.isEnabled) 1f else 0.45f
        btnModeSplit.isEnabled = !captureBusy
        btnModePip.isEnabled = !captureBusy
    }

    private companion object {
        const val TAG = "DualCameraActivity"
        const val PERMISSIONS_REQUEST_CODE = 2201
        const val SWITCH_RESTART_DELAY_MS = 500L
        val COLOR_ACTIVE_MODE = 0xFF00897B.toInt()
        val COLOR_INACTIVE_MODE = 0xFF37474F.toInt()
        val COLOR_STATUS_OK = 0xFF00E676.toInt()
        val COLOR_ERROR = 0xFFFF8A80.toInt()
    }
}
