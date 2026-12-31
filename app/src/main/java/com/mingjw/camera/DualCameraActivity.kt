package com.mingjw.camera

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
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
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.concurrent.DualCameraController
import com.mingjw.camera.core.concurrent.DualCameraDiscovery
import com.mingjw.camera.core.concurrent.DualCameraError
import com.mingjw.camera.core.concurrent.DualCameraFailureKind
import com.mingjw.camera.core.concurrent.DualCameraRole
import com.mingjw.camera.core.concurrent.DualImageStitcher
import java.util.concurrent.Executors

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
    private lateinit var cardPrimary: CardView
    private lateinit var cardSecondary: CardView
    private lateinit var splitDivider: View
    private lateinit var txtPipHintPrimary: TextView
    private lateinit var txtPipHintSecondary: TextView
    private lateinit var spinnerPrimary: Spinner
    private lateinit var spinnerSecondary: Spinner
    private lateinit var spinnerResolution: Spinner
    private lateinit var spinnerEis: Spinner
    private lateinit var spinnerHdr: Spinner
    private lateinit var spinnerSaveMode: Spinner
    private lateinit var btnModeSplit: Button
    private lateinit var btnModePip: Button
    private lateinit var btnSwap: Button
    private lateinit var btnShutter: ImageButton
    private lateinit var imgThumbPrimary: ImageView
    private lateinit var imgThumbSecondary: ImageView
    private lateinit var txtStatus: TextView

    enum class DualSaveMode(val label: String) {
        COMPOSITE_ONLY("单图合成 (WhatsApp/IG)"),
        COMPOSITE_AND_ORIGINALS("合成单图 + 原始两张"),
        ORIGINALS_ONLY("仅保存原始两张")
    }

    private var selectedResolutionDim: Dim = Dim(1280, 720)
    private var selectedEisMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
    private var selectedHdrProfile: Long = 1L
    private var selectedSaveMode: DualSaveMode = DualSaveMode.COMPOSITE_ONLY
    private val capturedBitmaps = LinkedHashMap<DualCameraRole, Bitmap>()
    private val backgroundIo = Executors.newSingleThreadExecutor()

    private val uiHandler = Handler(Looper.getMainLooper())
    private var controller: DualCameraController? = null
    private var restartRunnable: Runnable? = null
    private var isReleasing = false
    private var pendingSwitchPair: Pair<String, String>? = null

    private var cameraIds: List<String> = emptyList()
    private var currentSecondaryIds: List<String> = emptyList()
    private var facingById: Map<String, Int> = emptyMap()
    private var recommendedPairs: List<DualCameraDiscovery.DualCameraPair> = emptyList()
    private var selectedPrimaryId: String = "0"
    private var selectedSecondaryId: String = "1"
    private var cameraSourceReady = false
    private var activityResumed = false
    private var suppressSpinnerCallbacks = false

    private var layoutMode = LayoutMode.SPLIT
    private var isSwapped = false
    private lateinit var splitNormalConstraints: ConstraintSet
    private lateinit var splitSwappedConstraints: ConstraintSet
    private lateinit var pipNormalConstraints: ConstraintSet
    private lateinit var pipSwappedConstraints: ConstraintSet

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
        applyLayoutModeAndSwap(LayoutMode.SPLIT, false)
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
        activityResumed = false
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
        cardPrimary = findViewById(R.id.card_primary)
        cardSecondary = findViewById(R.id.card_secondary)
        splitDivider = findViewById(R.id.split_divider)
        txtPipHintPrimary = findViewById(R.id.txt_pip_hint_primary)
        txtPipHintSecondary = findViewById(R.id.txt_pip_hint)
        spinnerPrimary = findViewById(R.id.spinner_primary)
        spinnerSecondary = findViewById(R.id.spinner_secondary)
        btnModeSplit = findViewById(R.id.btn_mode_split)
        btnModePip = findViewById(R.id.btn_mode_pip)
        btnSwap = findViewById(R.id.btn_swap)
        btnShutter = findViewById(R.id.btn_shutter)
        imgThumbPrimary = findViewById(R.id.img_thumb_primary)
        imgThumbSecondary = findViewById(R.id.img_thumb_secondary)
        txtStatus = findViewById(R.id.txt_dual_status)
        spinnerResolution = findViewById(R.id.spinner_resolution)
        spinnerEis = findViewById(R.id.spinner_eis)
        spinnerHdr = findViewById(R.id.spinner_hdr)
        spinnerSaveMode = findViewById(R.id.spinner_save_mode)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildModeConstraints() {
        splitNormalConstraints = ConstraintSet().apply {
            clone(previewContainer)
            setVisibility(R.id.split_divider, View.VISIBLE)

            clear(R.id.card_primary)
            connect(R.id.card_primary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.card_primary, ConstraintSet.BOTTOM, R.id.split_divider, ConstraintSet.TOP)
            connect(R.id.card_primary, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.card_primary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.card_primary, 0)
            constrainHeight(R.id.card_primary, 0)
            setVerticalWeight(R.id.card_primary, 1f)

            clear(R.id.split_divider)
            connect(R.id.split_divider, ConstraintSet.TOP, R.id.card_primary, ConstraintSet.BOTTOM)
            connect(R.id.split_divider, ConstraintSet.BOTTOM, R.id.card_secondary, ConstraintSet.TOP)
            connect(R.id.split_divider, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.split_divider, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.split_divider, 0)
            constrainHeight(R.id.split_divider, dp(1))

            clear(R.id.card_secondary)
            connect(R.id.card_secondary, ConstraintSet.TOP, R.id.split_divider, ConstraintSet.BOTTOM)
            connect(R.id.card_secondary, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            connect(R.id.card_secondary, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.card_secondary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.card_secondary, 0)
            constrainHeight(R.id.card_secondary, 0)
            setVerticalWeight(R.id.card_secondary, 1f)
        }

        splitSwappedConstraints = ConstraintSet().apply {
            clone(previewContainer)
            setVisibility(R.id.split_divider, View.VISIBLE)

            clear(R.id.card_secondary)
            connect(R.id.card_secondary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.card_secondary, ConstraintSet.BOTTOM, R.id.split_divider, ConstraintSet.TOP)
            connect(R.id.card_secondary, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.card_secondary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.card_secondary, 0)
            constrainHeight(R.id.card_secondary, 0)
            setVerticalWeight(R.id.card_secondary, 1f)

            clear(R.id.split_divider)
            connect(R.id.split_divider, ConstraintSet.TOP, R.id.card_secondary, ConstraintSet.BOTTOM)
            connect(R.id.split_divider, ConstraintSet.BOTTOM, R.id.card_primary, ConstraintSet.TOP)
            connect(R.id.split_divider, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.split_divider, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.split_divider, 0)
            constrainHeight(R.id.split_divider, dp(1))

            clear(R.id.card_primary)
            connect(R.id.card_primary, ConstraintSet.TOP, R.id.split_divider, ConstraintSet.BOTTOM)
            connect(R.id.card_primary, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            connect(R.id.card_primary, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.card_primary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.card_primary, 0)
            constrainHeight(R.id.card_primary, 0)
            setVerticalWeight(R.id.card_primary, 1f)
        }

        pipNormalConstraints = ConstraintSet().apply {
            clone(previewContainer)
            setVisibility(R.id.split_divider, View.GONE)

            clear(R.id.card_primary)
            connect(R.id.card_primary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.card_primary, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            connect(R.id.card_primary, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.card_primary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.card_primary, 0)
            constrainHeight(R.id.card_primary, 0)
            setVerticalWeight(R.id.card_primary, 0f)

            clear(R.id.card_secondary)
            connect(R.id.card_secondary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.card_secondary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            setMargin(R.id.card_secondary, ConstraintSet.TOP, dp(12))
            setMargin(R.id.card_secondary, ConstraintSet.END, dp(12))
            constrainWidth(R.id.card_secondary, dp(140))
            constrainHeight(R.id.card_secondary, dp(200))
            setVerticalWeight(R.id.card_secondary, 0f)
        }

        pipSwappedConstraints = ConstraintSet().apply {
            clone(previewContainer)
            setVisibility(R.id.split_divider, View.GONE)

            clear(R.id.card_secondary)
            connect(R.id.card_secondary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.card_secondary, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            connect(R.id.card_secondary, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(R.id.card_secondary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            constrainWidth(R.id.card_secondary, 0)
            constrainHeight(R.id.card_secondary, 0)
            setVerticalWeight(R.id.card_secondary, 0f)

            clear(R.id.card_primary)
            connect(R.id.card_primary, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(R.id.card_primary, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            setMargin(R.id.card_primary, ConstraintSet.TOP, dp(12))
            setMargin(R.id.card_primary, ConstraintSet.END, dp(12))
            constrainWidth(R.id.card_primary, dp(140))
            constrainHeight(R.id.card_primary, dp(200))
            setVerticalWeight(R.id.card_primary, 0f)
        }
    }

    private fun applyLayoutModeAndSwap(mode: LayoutMode, swapped: Boolean) {
        layoutMode = mode
        isSwapped = swapped
        when (mode) {
            LayoutMode.SPLIT -> {
                if (!swapped) {
                    splitNormalConstraints.applyTo(previewContainer)
                } else {
                    splitSwappedConstraints.applyTo(previewContainer)
                }
                splitDivider.visibility = View.VISIBLE

                cardPrimary.radius = 0f
                cardPrimary.cardElevation = 0f
                cardPrimary.foreground = null
                cardPrimary.clipToOutline = false
                cardPrimary.setOnClickListener(null)
                cardPrimary.isClickable = false
                cardPrimary.isFocusable = false
                txtPipHintPrimary.visibility = View.GONE

                cardSecondary.radius = 0f
                cardSecondary.cardElevation = 0f
                cardSecondary.foreground = null
                cardSecondary.clipToOutline = false
                cardSecondary.setOnClickListener(null)
                cardSecondary.isClickable = false
                cardSecondary.isFocusable = false
                txtPipHintSecondary.visibility = View.GONE

                btnModeSplit.backgroundTintList = ColorStateList.valueOf(COLOR_ACTIVE_MODE)
                btnModePip.backgroundTintList = ColorStateList.valueOf(COLOR_INACTIVE_MODE)
            }
            LayoutMode.PIP -> {
                splitDivider.visibility = View.GONE
                if (!swapped) {
                    pipNormalConstraints.applyTo(previewContainer)

                    cardPrimary.radius = 0f
                    cardPrimary.cardElevation = 0f
                    cardPrimary.foreground = null
                    cardPrimary.clipToOutline = false
                    cardPrimary.setOnClickListener(null)
                    cardPrimary.isClickable = false
                    txtPipHintPrimary.visibility = View.GONE

                    cardSecondary.radius = dp(16).toFloat()
                    cardSecondary.cardElevation = dp(12).toFloat()
                    cardSecondary.foreground = ContextCompat.getDrawable(this, R.drawable.bg_pip_stroke)
                    cardSecondary.clipToOutline = true
                    cardSecondary.setOnClickListener { swapCameras() }
                    cardSecondary.isClickable = true
                    cardSecondary.isFocusable = true
                    txtPipHintSecondary.visibility = View.VISIBLE
                    cardSecondary.bringToFront()
                } else {
                    pipSwappedConstraints.applyTo(previewContainer)

                    cardSecondary.radius = 0f
                    cardSecondary.cardElevation = 0f
                    cardSecondary.foreground = null
                    cardSecondary.clipToOutline = false
                    cardSecondary.setOnClickListener(null)
                    cardSecondary.isClickable = false
                    txtPipHintSecondary.visibility = View.GONE

                    cardPrimary.radius = dp(16).toFloat()
                    cardPrimary.cardElevation = dp(12).toFloat()
                    cardPrimary.foreground = ContextCompat.getDrawable(this, R.drawable.bg_pip_stroke)
                    cardPrimary.clipToOutline = true
                    cardPrimary.setOnClickListener { swapCameras() }
                    cardPrimary.isClickable = true
                    cardPrimary.isFocusable = true
                    txtPipHintPrimary.visibility = View.VISIBLE
                    cardPrimary.bringToFront()
                }
                btnModeSplit.backgroundTintList = ColorStateList.valueOf(COLOR_INACTIVE_MODE)
                btnModePip.backgroundTintList = ColorStateList.valueOf(COLOR_ACTIVE_MODE)
            }
        }
        previewContainer.requestLayout()
        previewContainer.post {
            controller?.applyPreviewTransform()
        }
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        btnModeSplit.setOnClickListener { applyLayoutModeAndSwap(LayoutMode.SPLIT, isSwapped) }
        btnModePip.setOnClickListener { applyLayoutModeAndSwap(LayoutMode.PIP, isSwapped) }
        btnSwap.setOnClickListener { swapCameras() }
        btnShutter.setOnClickListener { onShutterClick() }

        spinnerPrimary.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallbacks) return
                val newId = cameraIds.getOrNull(position) ?: return
                if (newId == selectedPrimaryId) return
                selectedPrimaryId = newId
                suppressSpinnerCallbacks = true
                updateSecondarySpinner(newId)
                suppressSpinnerCallbacks = false
                onManualPairChanged()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerSecondary.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallbacks) return
                val newId = currentSecondaryIds.getOrNull(position) ?: return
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

        setupAdvancedSpinners()
    }

    private fun setupAdvancedSpinners() {
        val resolutionOptions = listOf(
            Dim(1280, 720) to "720P (推荐·稳定)",
            Dim(1920, 1080) to "1080P (全高清)",
            Dim(640, 480) to "480P (低负载)"
        )
        spinnerResolution.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            resolutionOptions.map { it.second }
        )
        spinnerResolution.setSelection(0)
        spinnerResolution.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallbacks) return
                val chosen = resolutionOptions[position].first
                if (chosen != selectedResolutionDim) {
                    selectedResolutionDim = chosen
                    updateStatus("📐 切换分辨率: ${chosen.width}x${chosen.height}，正在重开双摄…")
                    restartController()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val eisOptions = listOf(
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF to "关 (OFF)",
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON to "标准 (ON)",
            2 to "预览防抖 (Preview)"
        )
        spinnerEis.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            eisOptions.map { it.second }
        )
        spinnerEis.setSelection(0)
        spinnerEis.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallbacks) return
                val chosen = eisOptions[position].first
                if (chosen != selectedEisMode) {
                    selectedEisMode = chosen
                    updateStatus("🛡️ 切换防抖模式: ${eisOptions[position].second}，正在重开双摄…")
                    restartController()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val hdrOptions = listOf(
            1L to "SDR (8-bit)",
            2L to "HLG10 (10-bit)"
        )
        spinnerHdr.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            hdrOptions.map { it.second }
        )
        spinnerHdr.setSelection(0)
        spinnerHdr.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerCallbacks) return
                val chosen = hdrOptions[position].first
                if (chosen != selectedHdrProfile) {
                    selectedHdrProfile = chosen
                    updateStatus("🌈 切换 HDR: ${hdrOptions[position].second}，正在重开双摄…")
                    restartController()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val saveModes = DualSaveMode.values()
        spinnerSaveMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            saveModes.map { it.label }
        )
        spinnerSaveMode.setSelection(0)
        spinnerSaveMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedSaveMode = saveModes[position]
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
        spinnerPrimary.setSelection(cameraIds.indexOf(selectedPrimaryId).coerceAtLeast(0), false)
        updateSecondarySpinner(selectedPrimaryId)
        suppressSpinnerCallbacks = false
    }

    private fun updateSecondarySpinner(primaryId: String) {
        val compatible = DualCameraDiscovery.filterCompatibleSecondaryIds(
            selectedPrimaryId = primaryId,
            allCameraIds = cameraIds,
            facingById = facingById,
            recommendedPairs = recommendedPairs
        )
        currentSecondaryIds = compatible
        val labels = compatible.map { cameraLabel(it) }
        spinnerSecondary.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            labels
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        if (selectedSecondaryId !in compatible) {
            selectedSecondaryId = compatible.firstOrNull() ?: selectedSecondaryId
        }
        val selIndex = compatible.indexOf(selectedSecondaryId).coerceAtLeast(0)
        spinnerSecondary.setSelection(selIndex, false)
    }

    private fun revertSpinnerSelection() {
        suppressSpinnerCallbacks = true
        spinnerPrimary.setSelection(cameraIds.indexOf(selectedPrimaryId).coerceAtLeast(0), false)
        val secIndex = currentSecondaryIds.indexOf(selectedSecondaryId).coerceAtLeast(0)
        spinnerSecondary.setSelection(secIndex, false)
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
        isSwapped = !isSwapped
        applyLayoutModeAndSwap(layoutMode, isSwapped)
        swapThumbnails()
        val desc = if (!isSwapped) "后摄为主画面" else "前摄为主画面"
        updateStatus("🔄 视角已瞬间对调 ($desc · 零重连不断流)")
    }

    private fun restartController() {
        cancelPendingRestart()
        if (!activityResumed || isFinishing || isDestroyed) return
        val targetPrimary = selectedPrimaryId
        val targetSecondary = selectedSecondaryId
        if (targetPrimary == targetSecondary) return

        pendingSwitchPair = targetPrimary to targetSecondary

        if (controller == null) {
            if (!isReleasing) {
                openController()
            }
            return
        }

        if (isReleasing) {
            // Already releasing previous session; pendingSwitchPair will be opened when release finishes
            return
        }

        isReleasing = true
        val official = isOfficialPair(targetPrimary, targetSecondary)
        val source = if (official) "官方并发组合" else "兼容回退配对"
        updateStatus("⏳ 正在安全释放上一路相机通道，准备切换至 · $source…")

        val current = controller
        controller = null
        clearThumbnails()
        previewingRoles.clear()
        captureBusy = false
        if (::btnShutter.isInitialized) updateShutterEnabled()

        current?.release {
            runOnUiThread {
                isReleasing = false
                if (!activityResumed || isFinishing || isDestroyed) {
                    pendingSwitchPair = null
                    return@runOnUiThread
                }
                val pending = pendingSwitchPair
                pendingSwitchPair = null
                if (pending != null && hasCameraPermission() && cameraIds.size >= 2 && pending.first != pending.second) {
                    selectedPrimaryId = pending.first
                    selectedSecondaryId = pending.second
                    openController()
                }
            }
        }
    }

    private fun cancelPendingRestart() {
        restartRunnable?.let { uiHandler.removeCallbacks(it) }
        restartRunnable = null
        pendingSwitchPair = null
    }

    private fun openController() {
        if (controller != null || !hasCameraPermission() || isFinishing || isDestroyed) return
        previewingRoles.clear()
        captureBusy = false
        activeSnapshotId = 0L
        snapshotResults.clear()
        snapshotMessages.clear()
        capturedBitmaps.clear()
        val official = isOfficialPair(selectedPrimaryId, selectedSecondaryId)
        val source = if (official) "官方并发组合" else "兼容回退配对"
        updateStatus("⏳ 正在并发打开双摄 · $source · Primary ID $selectedPrimaryId / Secondary ID $selectedSecondaryId…")
        val newController = DualCameraController(
            cameraManager = cameraManager,
            mediaRepository = mediaRepo,
            primaryTextureView = texturePrimary,
            secondaryTextureView = textureSecondary,
            listener = this,
            primaryId = selectedPrimaryId,
            secondaryId = selectedSecondaryId,
            requestedPreviewDim = selectedResolutionDim,
            requestedStabilizationMode = selectedEisMode,
            requestedDynamicRangeProfile = selectedHdrProfile
        )
        controller = newController
        updateShutterEnabled()
        newController.start()
    }

    private fun releaseController() {
        cancelPendingRestart()
        val current = controller
        controller = null
        isReleasing = true
        current?.release {
            runOnUiThread {
                isReleasing = false
            }
        }
        previewingRoles.clear()
        captureBusy = false
        activeSnapshotId = 0L
        snapshotResults.clear()
        snapshotMessages.clear()
        capturedBitmaps.clear()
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
            val eisLabel = when (selectedEisMode) {
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> " · EIS标准"
                2 -> " · EIS预览"
                else -> ""
            }
            val hdrLabel = if (selectedHdrProfile == 2L) " · HLG10" else ""
            updateStatus("✅ 双摄预览中 · $source$sizes$eisLabel$hdrLabel")
        } else {
            updateStatus("⏳ 双摄启动中 (${previewingRoles.size}/2)…")
        }
        updateShutterEnabled()
    }

    override fun onPipelineError(error: DualCameraError) {
        Log.e(TAG, "Pipeline error: role=${error.role} kind=${error.kind} detail=${error.detail}")
        if (error.kind == DualCameraFailureKind.MAX_CAMERAS_IN_USE && maxCameraRetryCount < 1) {
            maxCameraRetryCount++
            updateStatus("⏳ 并发通道繁忙，等待彻底释放后重试 (${maxCameraRetryCount}/1)…")
            restartController()
            return
        }
        maxCameraRetryCount = 0
        val message = error.friendlyMessage()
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
        capturedBitmaps.clear()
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
        if (saved && bitmap != null) {
            capturedBitmaps[role] = bitmap
        }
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
                if (selectedSaveMode != DualSaveMode.ORIGINALS_ONLY) {
                    val pBmp = capturedBitmaps[DualCameraRole.PRIMARY]
                    val sBmp = capturedBitmaps[DualCameraRole.SECONDARY]
                    if (pBmp != null && sBmp != null) {
                        val baseBmp = if (!isSwapped) pBmp else sBmp
                        val insetBmp = if (!isSwapped) sBmp else pBmp
                        val mode = layoutMode
                        val modeText = if (mode == LayoutMode.PIP) "画中画" else "上下分屏"
                        updateStatus("🎨 正在生成单张合成图 ($modeText 风格)…")
                        backgroundIo.execute {
                            val stitched = if (mode == LayoutMode.PIP) {
                                DualImageStitcher.stitchPip(baseBmp, insetBmp)
                            } else {
                                DualImageStitcher.stitchSplit(baseBmp, insetBmp)
                            }
                            val jpegBytes = DualImageStitcher.bitmapToJpeg(stitched, quality = 95)
                            val tag = if (mode == LayoutMode.PIP) "IMG_DUAL_PIP" else "IMG_DUAL_SPLIT"
                            mediaRepo.saveImage(jpegBytes, tag) { compositeBmp ->
                                uiHandler.post {
                                    if (isFinishing || isDestroyed) return@post
                                    renderThumbnail(imgThumbPrimary, compositeBmp)
                                    updateStatus("✅ 双摄拍照完成 · 已合成为单张 ($modeText 风格) 并存入相册")
                                    Toast.makeText(this@DualCameraActivity, "✅ 已生成 WhatsApp/IG 风格单张合成图！", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        return
                    }
                }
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
        if (::spinnerResolution.isInitialized) spinnerResolution.isEnabled = canEdit
        if (::spinnerEis.isInitialized) spinnerEis.isEnabled = canEdit
        if (::spinnerHdr.isInitialized) spinnerHdr.isEnabled = canEdit
        if (::spinnerSaveMode.isInitialized) spinnerSaveMode.isEnabled = !captureBusy
        btnSwap.isEnabled = canEdit && cameraIds.size >= 2 && selectedPrimaryId != selectedSecondaryId
        btnSwap.alpha = if (btnSwap.isEnabled) 1f else 0.45f
        btnModeSplit.isEnabled = !captureBusy
        btnModePip.isEnabled = !captureBusy
    }

    private companion object {
        const val TAG = "DualCameraActivity"
        const val PERMISSIONS_REQUEST_CODE = 2201
        val COLOR_ACTIVE_MODE = 0xFF00897B.toInt()
        val COLOR_INACTIVE_MODE = 0xFF37474F.toInt()
        val COLOR_STATUS_OK = 0xFF00E676.toInt()
        val COLOR_ERROR = 0xFFFF8A80.toInt()
    }
}
