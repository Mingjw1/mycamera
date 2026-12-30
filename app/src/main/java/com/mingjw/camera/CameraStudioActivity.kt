package com.mingjw.camera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.util.Range
import android.util.Size
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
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
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.combo.EncoderSupport
import com.mingjw.camera.core.combo.VendorFps
import com.mingjw.camera.core.combo.toDim
import kotlin.math.abs

/**
 * Camera Studio: independent Photo and Video configuration panels. Photo carries still-only
 * parameters (preview aspect, still format/output size, flash); Video carries encoder-checked
 * resolution, FPS, stabilization and HDR. Each launch button passes `target_mode` so MainActivity
 * opens directly in the requested runtime mode.
 */
class CameraStudioActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TARGET_MODE = "target_mode"
        const val TARGET_MODE_PHOTO = "PHOTO"
        const val TARGET_MODE_VIDEO = "VIDEO"
        private const val REQ_CAMERA = 300
        private const val REQ_AUDIO = 301
    }

    private enum class PhotoFormat(val label: String, val intentValue: String) {
        JPEG("JPEG", "jpeg"),
        RAW_SENSOR("RAW_SENSOR", "raw"),
        ULTRA_HDR("Ultra HDR (JPEG_R)", "jpeg_r");

        fun imageFormat(): Int = when (this) {
            JPEG -> ImageFormat.JPEG
            RAW_SENSOR -> ImageFormat.RAW_SENSOR
            ULTRA_HDR -> 0x1005 // ImageFormat.JPEG_R (API 34); guarded at runtime
        }
    }

    private lateinit var cameraManager: CameraManager
    private var cameraIds: List<String> = emptyList()

    // Tabs / panels
    private lateinit var tabPhoto: TextView
    private lateinit var tabVideo: TextView
    private lateinit var panelPhoto: LinearLayout
    private lateinit var panelVideo: LinearLayout

    // Photo panel
    private lateinit var spinnerPhotoCamera: Spinner
    private lateinit var spinnerPreviewSize: Spinner
    private lateinit var spinnerPhotoFormat: Spinner
    private lateinit var spinnerPhotoSize: Spinner
    private lateinit var switchFlash: Switch
    private lateinit var btnLaunchPhoto: Button
    private lateinit var txtPhotoInfo: TextView

    // Video panel
    private lateinit var spinnerVideoCamera: Spinner
    private lateinit var spinnerVideoSize: Spinner
    private lateinit var spinnerVideoFps: Spinner
    private lateinit var spinnerVideoStab: Spinner
    private lateinit var spinnerVideoHdr: Spinner
    private lateinit var btnLaunchVideo: Button
    private lateinit var txtVideoInfo: TextView

    // Current selections backing the spinners
    private var photoCameraId: String = "0"
    private var videoCameraId: String = "0"
    private var photoPreviewSizes: List<Size> = emptyList()
    private var photoCaptureSizes: List<Size> = emptyList()
    private var videoSizes: List<Dim> = emptyList()
    private var videoFpsOptions: List<Int> = emptyList()
    private var videoStabModes: List<Int> = emptyList()
    private var videoHdrProfiles: List<Long> = emptyList()
    private var pendingVideoLaunch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera_studio)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager

        bindViews()
        setupFormatSpinner()
        setupListeners()
        showTab(video = false)

        if (hasCameraPermission()) loadCameras() else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
    }

    private fun bindViews() {
        tabPhoto = findViewById(R.id.tab_photo)
        tabVideo = findViewById(R.id.tab_video)
        panelPhoto = findViewById(R.id.panel_photo)
        panelVideo = findViewById(R.id.panel_video)

        spinnerPhotoCamera = findViewById(R.id.spinner_studio_photo_camera)
        spinnerPreviewSize = findViewById(R.id.spinner_studio_preview_size)
        spinnerPhotoFormat = findViewById(R.id.spinner_studio_photo_format)
        spinnerPhotoSize = findViewById(R.id.spinner_studio_photo_size)
        switchFlash = findViewById(R.id.switch_studio_flash)
        btnLaunchPhoto = findViewById(R.id.btn_launch_photo)
        txtPhotoInfo = findViewById(R.id.txt_studio_photo_info)

        spinnerVideoCamera = findViewById(R.id.spinner_studio_video_camera)
        spinnerVideoSize = findViewById(R.id.spinner_studio_video_size)
        spinnerVideoFps = findViewById(R.id.spinner_studio_video_fps)
        spinnerVideoStab = findViewById(R.id.spinner_studio_video_stab)
        spinnerVideoHdr = findViewById(R.id.spinner_studio_video_hdr)
        btnLaunchVideo = findViewById(R.id.btn_launch_video)
        txtVideoInfo = findViewById(R.id.txt_studio_video_info)
    }

    private fun setupFormatSpinner() {
        spinnerPhotoFormat.adapter = adapterOf(PhotoFormat.values().map { it.label })
        spinnerPhotoFormat.setSelection(0)
    }

    private fun setupListeners() {
        tabPhoto.setOnClickListener { showTab(video = false) }
        tabVideo.setOnClickListener { showTab(video = true) }

        spinnerPhotoCamera.onItemSelectedListener = onSelected { pos ->
            val id = cameraIds.getOrNull(pos) ?: return@onSelected
            if (id != photoCameraId) {
                photoCameraId = id
                refreshPhotoOptions()
            }
        }
        spinnerVideoCamera.onItemSelectedListener = onSelected { pos ->
            val id = cameraIds.getOrNull(pos) ?: return@onSelected
            if (id != videoCameraId) {
                videoCameraId = id
                refreshVideoOptions()
            }
        }
        spinnerPhotoFormat.onItemSelectedListener = onSelected {
            if (photoCameraId.isNotEmpty()) refreshPhotoSizes()
        }
        spinnerPreviewSize.onItemSelectedListener = onSelected {
            updatePhotoInfo()
        }
        spinnerPhotoSize.onItemSelectedListener = onSelected {
            updatePhotoInfo()
        }
        switchFlash.setOnCheckedChangeListener { _, _ -> updatePhotoInfo() }
        spinnerVideoSize.onItemSelectedListener = onSelected { updateVideoInfo() }
        spinnerVideoFps.onItemSelectedListener = onSelected { updateVideoInfo() }
        spinnerVideoStab.onItemSelectedListener = onSelected { updateVideoInfo() }
        spinnerVideoHdr.onItemSelectedListener = onSelected { updateVideoInfo() }
        btnLaunchPhoto.setOnClickListener { launchPhoto() }
        btnLaunchVideo.setOnClickListener { launchVideo() }
    }

    private fun showTab(video: Boolean) {
        panelPhoto.visibility = if (video) View.GONE else View.VISIBLE
        panelVideo.visibility = if (video) View.VISIBLE else View.GONE
        styleTab(tabPhoto, selected = !video, yellow = 0xFFFFCC00.toInt(), dim = 0xFFAAAAAA.toInt())
        styleTab(tabVideo, selected = video, yellow = 0xFFFFCC00.toInt(), dim = 0xFFAAAAAA.toInt())
    }

    private fun styleTab(tab: TextView, selected: Boolean, yellow: Int, dim: Int) {
        tab.setTextColor(if (selected) yellow else dim)
        tab.setBackgroundColor(if (selected) 0xFF2E2E2E.toInt() else 0xFF1A1A1A.toInt())
        tab.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    // ---------- Camera list ----------

    private fun loadCameras() {
        cameraIds = try {
            cameraManager.cameraIdList.toList()
        } catch (e: Exception) {
            Toast.makeText(this, "Unable to enumerate cameras: ${e.message}", Toast.LENGTH_LONG).show()
            emptyList()
        }
        if (cameraIds.isEmpty()) {
            txtPhotoInfo.text = "No cameras available"
            txtVideoInfo.text = "No cameras available"
            btnLaunchPhoto.isEnabled = false
            btnLaunchVideo.isEnabled = false
            return
        }
        val labels = cameraIds.map { describeCamera(it) }
        val preferred = SelectionPrefs(this).lastCameraId?.let { cameraIds.indexOf(it) }?.takeIf { it >= 0 } ?: 0

        spinnerPhotoCamera.adapter = adapterOf(labels)
        spinnerVideoCamera.adapter = adapterOf(labels)
        photoCameraId = cameraIds[preferred]
        videoCameraId = cameraIds[preferred]
        spinnerPhotoCamera.setSelection(preferred)
        spinnerVideoCamera.setSelection(preferred)
        refreshPhotoOptions()
        refreshVideoOptions()
    }

    private fun describeCamera(id: String): String {
        return try {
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
        } catch (e: Exception) {
            "ID: $id"
        }
    }

    private fun characteristicsOrNull(cameraId: String): CameraCharacteristics? = try {
        cameraManager.getCameraCharacteristics(cameraId)
    } catch (e: Exception) {
        null
    }

    // ---------- Photo panel ----------

    private fun refreshPhotoOptions() {
        val chars = characteristicsOrNull(photoCameraId)
        if (chars == null) {
            txtPhotoInfo.text = "Camera $photoCameraId characteristics unavailable"
            return
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        val allPreview = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
        val ratioPreview = allPreview
            .filter { it.width in 640..1920 && ratioLabel(it) != null }
            .distinctBy { it.width to it.height }
            .sortedWith(compareByDescending<Size> { it.width.toLong() * it.height })
        val previewChoices = ratioPreview
            .ifEmpty { allPreview.filter { ratioLabel(it) != null }.distinctBy { it.width to it.height } }
            .ifEmpty { allPreview.distinctBy { it.width to it.height } }
        photoPreviewSizes = previewChoices
        spinnerPreviewSize.adapter = adapterOf(previewChoices.map { "${it.width}x${it.height}${ratioSuffix(it)}" })
        val defaultPreview = previewChoices.firstOrNull { ratioLabel(it) == "4:3" && it.width <= 1920 }
            ?: previewChoices.firstOrNull()
        spinnerPreviewSize.setSelection(previewChoices.indexOf(defaultPreview).coerceAtLeast(0))

        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        switchFlash.isEnabled = hasFlash
        if (!hasFlash) switchFlash.isChecked = false
        switchFlash.text = if (hasFlash) "⚡ Enable Flash (开启闪光灯)" else "⚡ Flash unavailable on Camera $photoCameraId"

        refreshPhotoSizes()
    }

    private fun refreshPhotoSizes() {
        val chars = characteristicsOrNull(photoCameraId) ?: return
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val format = PhotoFormat.values()[spinnerPhotoFormat.selectedItemPosition.coerceIn(0, PhotoFormat.values().lastIndex)]

        val supportedAtRuntime = format != PhotoFormat.ULTRA_HDR || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val sizes = if (!supportedAtRuntime) emptyList() else {
            map?.getOutputSizes(format.imageFormat())?.toList().orEmpty()
                .distinctBy { it.width to it.height }
                .sortedByDescending { it.width.toLong() * it.height }
        }
        photoCaptureSizes = sizes
        if (sizes.isEmpty()) {
            spinnerPhotoSize.adapter = adapterOf(listOf("Unsupported on this camera"))
            spinnerPhotoSize.isEnabled = false
            btnLaunchPhoto.isEnabled = false
            updatePhotoInfo()
            return
        }
        spinnerPhotoSize.isEnabled = true
        btnLaunchPhoto.isEnabled = true
        spinnerPhotoSize.adapter = adapterOf(sizes.map { "${it.width}x${it.height}${ratioSuffix(it)}" })
        val preview = photoPreviewSizes.getOrNull(spinnerPreviewSize.selectedItemPosition ?: 0)
        val previewRatio = preview?.let { ratioLabel(it) }
        val default = sizes.firstOrNull { previewRatio != null && ratioLabel(it) == previewRatio && it.width <= 4032 }
            ?: sizes.firstOrNull { ratioLabel(it) == "4:3" && it.width <= 4032 }
            ?: sizes.first()
        spinnerPhotoSize.setSelection(sizes.indexOf(default).coerceAtLeast(0))
        updatePhotoInfo()
    }

    private fun updatePhotoInfo() {
        val format = PhotoFormat.values()[spinnerPhotoFormat.selectedItemPosition.coerceIn(0, PhotoFormat.values().lastIndex)]
        val preview = photoPreviewSizes.getOrNull(spinnerPreviewSize.selectedItemPosition)
        val capture = photoCaptureSizes.getOrNull(spinnerPhotoSize.selectedItemPosition)
        txtPhotoInfo.text = if (preview != null && capture != null) {
            "Launch: target_mode=PHOTO · Cam $photoCameraId · preview ${preview.width}x${preview.height} · " +
                "${format.label} ${capture.width}x${capture.height} · flash=${switchFlash.isChecked && switchFlash.isEnabled}"
        } else {
            "${format.label} is not reported by Camera $photoCameraId — pick another format or camera."
        }
    }

    private fun launchPhoto() {
        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        val preview = photoPreviewSizes.getOrNull(spinnerPreviewSize.selectedItemPosition)
        val capture = photoCaptureSizes.getOrNull(spinnerPhotoSize.selectedItemPosition)
        if (preview == null || capture == null) {
            Toast.makeText(this, "Select a supported preview and photo size first.", Toast.LENGTH_SHORT).show()
            return
        }
        val format = PhotoFormat.values()[spinnerPhotoFormat.selectedItemPosition.coerceIn(0, PhotoFormat.values().lastIndex)]
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", photoCameraId)
            putExtra(EXTRA_TARGET_MODE, TARGET_MODE_PHOTO)
            putExtra("preview_width", preview.width)
            putExtra("preview_height", preview.height)
            putExtra("capture_width", capture.width)
            putExtra("capture_height", capture.height)
            putExtra("capture_format", format.intentValue)
            putExtra("flash", switchFlash.isChecked && switchFlash.isEnabled)
        })
    }

    // ---------- Video panel ----------

    private fun refreshVideoOptions() {
        val chars = characteristicsOrNull(videoCameraId)
        if (chars == null) {
            txtVideoInfo.text = "Camera $videoCameraId characteristics unavailable"
            btnLaunchVideo.isEnabled = false
            return
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        // Recording sizes: HAL MediaRecorder outputs filtered by the device's H.264 encoder.
        val cameraSizes = (map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
            .ifEmpty { map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty() })
            .map { it.toDim() }
            .distinctBy { it.width to it.height }
        val encodable = cameraSizes
            .filter { EncoderSupport.isAvcSizeSupported(it) }
            .sortedByDescending { it.area }
        val common = encodable.filter { it.width >= 640 && it.height >= 360 }.ifEmpty { encodable }
        videoSizes = common
        if (common.isEmpty()) {
            spinnerVideoSize.adapter = adapterOf(listOf("No encoder-supported size"))
            btnLaunchVideo.isEnabled = false
        } else {
            btnLaunchVideo.isEnabled = true
            spinnerVideoSize.adapter = adapterOf(common.map { videoSizeLabel(it) })
            val default = common.firstOrNull { it.width == 1920 && it.height == 1080 }
                ?: common.filter { it.width <= 1920 && it.height <= 1080 }.maxByOrNull { it.area }
                ?: common.first()
            spinnerVideoSize.setSelection(common.indexOf(default).coerceAtLeast(0))
        }

        // FPS: offer 30/60 when advertised by standard AE target ranges or custom vendor tags (e.g. [60, 60]).
        val standardRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val vendorRanges = VendorFps.vendorRanges(chars).map { Range(it.lower, it.upper) }
        val allRanges = standardRanges + vendorRanges
        val fpsOptions = listOf(30, 60)
            .filter { fps -> allRanges.isEmpty() || allRanges.any { it.lower <= fps && it.upper >= fps } }
            .ifEmpty { listOf(30) }
        videoFpsOptions = fpsOptions
        spinnerVideoFps.adapter = adapterOf(fpsOptions.map { fps ->
            val fromVendorOnly = vendorRanges.any { it.upper >= fps } && standardRanges.none { it.upper >= fps }
            if (fromVendorOnly) "$fps fps (Vendor)" else "$fps fps"
        })
        spinnerVideoFps.setSelection(fpsOptions.indexOf(30).coerceAtLeast(0))

        // Stabilization: OFF plus the modes the HAL advertises.
        val advertisedStab = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList().orEmpty()
        val stabOptions = buildList {
            add(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            if (advertisedStab.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)) {
                add(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            }
            if (advertisedStab.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)) {
                add(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)
            }
        }
        videoStabModes = stabOptions
        spinnerVideoStab.adapter = adapterOf(stabOptions.map { stabLabel(it) })
        spinnerVideoStab.setSelection(0)

        // Dynamic range: SDR plus HLG10 when the HAL advertises it.
        val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles?.toList().orEmpty()
        val hdrOptions = buildList {
            add(DynamicRangeProfiles.STANDARD)
            if (profiles.contains(DynamicRangeProfiles.HLG10)) add(DynamicRangeProfiles.HLG10)
        }
        videoHdrProfiles = hdrOptions
        spinnerVideoHdr.adapter = adapterOf(hdrOptions.map { hdrLabel(it) })
        spinnerVideoHdr.setSelection(0)

        updateVideoInfo()
    }

    private fun updateVideoInfo() {
        val size = videoSizes.getOrNull(spinnerVideoSize.selectedItemPosition)
        val fps = videoFpsOptions.getOrNull(spinnerVideoFps.selectedItemPosition) ?: 30
        val stab = videoStabModes.getOrNull(spinnerVideoStab.selectedItemPosition)
            ?: CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        val hdr = videoHdrProfiles.getOrNull(spinnerVideoHdr.selectedItemPosition) ?: DynamicRangeProfiles.STANDARD
        txtVideoInfo.text = if (size != null) {
            "Launch: target_mode=VIDEO · Cam $videoCameraId · ${size.width}x${size.height}@${fps}fps · " +
                "${stabLabel(stab)} · ${hdrLabel(hdr)}"
        } else {
            "No encoder-supported recording size for Camera $videoCameraId."
        }
    }

    private fun launchVideo() {
        if (!hasCameraPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        if (!hasAudioPermission()) {
            pendingVideoLaunch = true
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            return
        }
        doLaunchVideo()
    }

    private fun doLaunchVideo() {
        val size = videoSizes.getOrNull(spinnerVideoSize.selectedItemPosition)
        if (size == null) {
            Toast.makeText(this, "Select an encoder-supported video size first.", Toast.LENGTH_SHORT).show()
            return
        }
        val fps = videoFpsOptions.getOrNull(spinnerVideoFps.selectedItemPosition) ?: 30
        val stab = videoStabModes.getOrNull(spinnerVideoStab.selectedItemPosition)
            ?: CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        val hdr = videoHdrProfiles.getOrNull(spinnerVideoHdr.selectedItemPosition) ?: DynamicRangeProfiles.STANDARD
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", videoCameraId)
            putExtra(EXTRA_TARGET_MODE, TARGET_MODE_VIDEO)
            putExtra("video_width", size.width)
            putExtra("video_height", size.height)
            putExtra("video_fps", fps)
            putExtra("fps_min", fps)
            putExtra("fps_max", fps)
            putExtra("eis_mode", stab)
            putExtra("hdr_profile", hdr)
        })
    }

    // ---------- Formatting / permissions ----------

    private fun ratioLabel(size: Size): String? {
        val r = size.width.toDouble() / size.height.toDouble()
        return when {
            abs(r - 4.0 / 3.0) < 0.05 -> "4:3"
            abs(r - 16.0 / 9.0) < 0.05 -> "16:9"
            abs(r - 3.0 / 2.0) < 0.05 -> "3:2"
            abs(r - 1.0) < 0.05 -> "1:1"
            else -> null
        }
    }

    private fun ratioSuffix(size: Size): String = ratioLabel(size)?.let { " ($it)" } ?: ""

    private fun videoSizeLabel(size: Dim): String = when {
        size.width == 3840 && size.height == 2160 -> "4K UHD (3840x2160)"
        size.width == 4096 && size.height == 2160 -> "4K DCI (4096x2160)"
        size.width == 1920 && size.height == 1080 -> "1080P FHD (1920x1080)"
        size.width == 1280 && size.height == 720 -> "720P HD (1280x720)"
        size.width == 640 && size.height == 480 -> "480P (640x480)"
        else -> "${size.width}x${size.height}"
    }

    private fun stabLabel(mode: Int): String = when (mode) {
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> "EIS (ON)"
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> "预览防抖 (PREVIEW_STABILIZATION)"
        else -> "关闭 (OFF)"
    }

    private fun hdrLabel(profile: Long): String = when (profile) {
        DynamicRangeProfiles.HLG10 -> "HLG10"
        DynamicRangeProfiles.STANDARD -> "SDR"
        else -> "profile $profile"
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_CAMERA -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) loadCameras()
                else Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
            }
            REQ_AUDIO -> {
                if (pendingVideoLaunch) {
                    pendingVideoLaunch = false
                    // MainActivity re-checks RECORD_AUDIO itself; launch either way so preview still opens.
                    if (hasCameraPermission()) doLaunchVideo()
                }
            }
        }
    }

    private fun adapterOf(items: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun onSelected(block: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = block(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }
}
