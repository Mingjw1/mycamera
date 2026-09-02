package com.mingjw.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.mingjw.camera.core.*
import com.mingjw.camera.algo.AlgorithmAdapter
import java.io.File

enum class CameraMode { PHOTO, VIDEO }

class MainActivity : AppCompatActivity(), CameraEngine.EngineListener {

    // UI Components
    private lateinit var textureView: AutoFitTextureView
    private lateinit var btnShutter: ImageButton
    private lateinit var imgThumbnail: ImageView
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var zoomSeekBar: SeekBar
    private lateinit var txtZoomValue: TextView
    private lateinit var txtResInfo: TextView
    private lateinit var txtHalMetadata: TextView

    // Logic Managers
    private lateinit var cameraEngine: CameraEngine
    private lateinit var mediaRepo: MediaRepository
    private val zoomController = ZoomController()
    private val algoAdapter = AlgorithmAdapter()
    
    // State
    private var currentCameraId = "0"
    private var currentMode = CameraMode.PHOTO
    private var isRecording = false
    private var mediaRecorder: MediaRecorder? = null
    private var videoFile: File? = null
    
    private var overridePreviewSize: Size? = null
    private var overrideCaptureSize: Size? = null
    private var overrideEisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
    private var overrideHdrProfile = 1L // DynamicRangeProfiles.STANDARD
    private var overrideStreamCombo = 0
    private var overrideSyncSwitch = false
    private var pendingCameraId: String? = null
    
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        readIntentParams()

        mediaRepo = MediaRepository(this)
        initViews()
        initEngine()
        setupListeners()
        algoAdapter.init()

        if (!allPermissionsGranted()) {
            ActivityCompat.requestPermissions(this, arrayOf(
                Manifest.permission.CAMERA, 
                Manifest.permission.RECORD_AUDIO, 
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ), 101)
        }
    }

    private fun readIntentParams() {
        val intentCameraId = intent.getStringExtra("camera_id")
        Log.d("MainActivity", "readIntentParams: intentCameraId = $intentCameraId")
        if (intentCameraId != null) {
            currentCameraId = intentCameraId
            val pWidth = intent.getIntExtra("preview_width", -1)
            val pHeight = intent.getIntExtra("preview_height", -1)
            val cWidth = intent.getIntExtra("capture_width", -1)
            val cHeight = intent.getIntExtra("capture_height", -1)
            
            overrideEisMode = intent.getIntExtra("eis_mode", CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            overrideHdrProfile = intent.getLongExtra("hdr_profile", 1L)
            overrideStreamCombo = intent.getIntExtra("stream_combo", 0)
            overrideSyncSwitch = intent.getBooleanExtra("sync_switch", false)

            Log.d("MainActivity", "readIntentParams: parsed pSize=${pWidth}x${pHeight}, cSize=${cWidth}x${cHeight}, eis=$overrideEisMode, hdr=$overrideHdrProfile, combo=$overrideStreamCombo, sync=$overrideSyncSwitch")

            if (pWidth > 0 && pHeight > 0) {
                overridePreviewSize = Size(pWidth, pHeight)
            }
            if (cWidth > 0 && cHeight > 0) {
                overrideCaptureSize = Size(cWidth, cHeight)
            }
        }
    }

    private fun initViews() {
        textureView = findViewById(R.id.texture)
        btnShutter = findViewById(R.id.btn_shutter)
        imgThumbnail = findViewById(R.id.img_thumbnail)
        modePhoto = findViewById(R.id.mode_photo)
        modeVideo = findViewById(R.id.mode_video)
        zoomSeekBar = findViewById(R.id.zoom_seekbar)
        txtZoomValue = findViewById(R.id.txt_zoom_value)
        txtResInfo = findViewById(R.id.txt_resolution_info)
        txtHalMetadata = findViewById(R.id.txt_hal_metadata)
    }

    private fun initEngine() {
        startBackgroundThread()
        cameraEngine = CameraEngine(this, backgroundHandler!!)
        cameraEngine.setListener(this)
        
        cameraEngine.metadataProcessor.setListener(object : MetadataProcessor.MetadataListener {
            override fun onMetadataAvailable(result: TotalCaptureResult) {
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val activeId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "-"
                runOnUiThread {
                    txtHalMetadata.text = "ISO $iso, Shutter ${shutter?.div(1000000)}ms, ID: $activeId"
                }
            }
        })
    }

    private fun setupListeners() {
        findViewById<ImageButton>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<ImageButton>(R.id.btn_switch).setOnClickListener {
            currentCameraId = try {
                val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val chars = cameraManager.getCameraCharacteristics(currentCameraId)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    "0" // Switch to Primary Rear
                } else {
                    "1" // Switch to Primary Front
                }
            } catch (e: Exception) {
                // Fallback to basic toggle if characteristics query fails
                if (currentCameraId == "0") "1" else "0"
            }
            // Clear custom overrides when switching front/back to prevent resolution mismatches
            overridePreviewSize = null
            overrideCaptureSize = null
            overrideEisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            overrideHdrProfile = 1L // STANDARD
            closeAndReopen()
        }

        findViewById<ImageButton>(R.id.btn_switch).setOnLongClickListener {
            currentCameraId = "4"
            // Clear overrides on long press switcher
            overridePreviewSize = null
            overrideCaptureSize = null
            overrideEisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            overrideHdrProfile = 1L // STANDARD
            closeAndReopen()
            true
        }

        modePhoto.setOnClickListener { switchMode(CameraMode.PHOTO) }
        modeVideo.setOnClickListener { switchMode(CameraMode.VIDEO) }

        btnShutter.setOnClickListener {
            if (currentMode == CameraMode.PHOTO) takePicture() else toggleRecording()
        }

        imgThumbnail.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW).apply { 
                type = "image/*"
                flags = Intent.FLAG_ACTIVITY_NEW_TASK 
            }
            try { startActivity(intent) } catch (e: Exception) {}
        }

        setupZoomControls()
    }

    private fun updateShutterButton(recording: Boolean) {
        val drawables = btnShutter.background as? android.graphics.drawable.LayerDrawable ?: return
        val innerCircle = drawables.getDrawable(1)
        if (currentMode == CameraMode.VIDEO) {
            if (recording) {
                // Recording state: Tint inner circle to darker red
                innerCircle?.setTint(0xFFFF3300.toInt())
            } else {
                // Video Mode Ready state: Tint inner circle to bright recording red
                innerCircle?.setTint(0xFFFF0000.toInt())
            }
        } else {
            // Photo Mode: Clear any tint and restore to clean white
            innerCircle?.setTintList(null)
        }
    }

    private fun switchMode(mode: CameraMode) {
        if (currentMode == mode) return
        currentMode = mode
        modePhoto.setTextColor(if (mode == CameraMode.PHOTO) 0xFFFFCC00.toInt() else 0xFFFFFFFF.toInt())
        modeVideo.setTextColor(if (mode == CameraMode.VIDEO) 0xFFFFCC00.toInt() else 0xFFFFFFFF.toInt())
        updateShutterButton(recording = false)
        if (mode == CameraMode.VIDEO) prepareMediaRecorder()
        closeAndReopen()
    }

    private fun takePicture() {
        val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!) { reader ->
            val image = reader.acquireLatestImage() ?: return@setupImageReader
            val bytes = ImageUtils.imageToByteArray(image)
            image.close()
            
            mediaRepo.saveImage(bytes) { bitmap ->
                runOnUiThread { imgThumbnail.setImageBitmap(bitmap) }
            }
        }
        cameraEngine.takePicture(captureSurface)
    }

    private fun toggleRecording() {
        if (isRecording) stopRecording() else startRecording()
    }

    private fun prepareMediaRecorder() {
        val hasAudioPermission = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPermission) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
            Toast.makeText(this, "RECORD_AUDIO permission is required for video recording.", Toast.LENGTH_LONG).show()
            // Reset UI back to photo mode to prevent mismatched state
            currentMode = CameraMode.PHOTO
            modePhoto.setTextColor(0xFFFFCC00.toInt())
            modeVideo.setTextColor(0xFFFFFFFF.toInt())
            updateShutterButton(recording = false)
            return
        }

        val videoSize = cameraEngine.streamManager.getVideoSize() ?: return
        videoFile = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "VID_${System.currentTimeMillis()}.mp4")
        mediaRecorder?.release()
        mediaRecorder = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(videoFile!!.absolutePath)
            setVideoEncodingBitRate(10000000)
            setVideoFrameRate(30)
            setVideoSize(videoSize.width, videoSize.height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            prepare()
        }
    }

    private fun startRecording() {
        try {
            mediaRecorder?.start()
            isRecording = true
            updateShutterButton(recording = true)
        } catch (e: Exception) { Log.e("MainActivity", "Record start failed", e) }
    }

    private fun stopRecording() {
        isRecording = false
        updateShutterButton(recording = false)
        try {
            mediaRecorder?.stop()
            mediaRecorder?.reset()
            videoFile?.let { file ->
                mediaRepo.saveVideo(file) { bitmap ->
                    runOnUiThread { bitmap?.let { imgThumbnail.setImageBitmap(it) } }
                }
            }
            prepareMediaRecorder()
        } catch (e: Exception) { Log.e("MainActivity", "Record stop failed", e) }
    }

    private fun setupZoomControls() {
        zoomSeekBar.max = 1000
        zoomSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(p0: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) setZoom(ZoomController.MIN_ZOOM + (progress / 1000.0f) * (ZoomController.MAX_ZOOM - ZoomController.MIN_ZOOM))
            }
            override fun onStartTrackingTouch(p0: SeekBar?) {}
            override fun onStopTrackingTouch(p0: SeekBar?) {}
        })
        textureView.setOnTouchListener { _, event -> scaleGestureDetector.onTouchEvent(event); true }
    }

    private val scaleGestureDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                setZoom(zoomController.getGlobalZoom() * d.scaleFactor)
                updateZoomSeekBar()
                return true
            }
        })
    }

    private fun setZoom(zoom: Float) {
        cameraEngine.setZoom(zoom, currentCameraId)
        txtZoomValue.text = String.format("%.1fx", zoom)
    }

    private fun updateZoomSeekBar() {
        zoomSeekBar.progress = (((zoomController.getGlobalZoom() - ZoomController.MIN_ZOOM) / (ZoomController.MAX_ZOOM - ZoomController.MIN_ZOOM)) * 1000).toInt()
    }

    private fun closeAndReopen() {
        if (overrideSyncSwitch) {
            // Synchronous switch: Wait for old camera to completely close (onClosed) before opening next
            pendingCameraId = currentCameraId
            cameraEngine.closeCamera()
        } else {
            // Asynchronous race: Close current camera and open the next one immediately
            cameraEngine.closeCamera()
            if (textureView.isAvailable) {
                cameraEngine.openCamera(currentCameraId, overridePreviewSize, overrideCaptureSize, overrideEisMode, overrideHdrProfile)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Log.d("MainActivity", "onNewIntent: Received new intent with action = ${intent.action}")
        setIntent(intent)
        readIntentParams()
        closeAndReopen()
    }

    override fun onResume() {
        super.onResume()
        if (textureView.isAvailable) cameraEngine.openCamera(currentCameraId, overridePreviewSize, overrideCaptureSize, overrideEisMode, overrideHdrProfile)
        else textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { cameraEngine.openCamera(currentCameraId, overridePreviewSize, overrideCaptureSize, overrideEisMode, overrideHdrProfile) }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    override fun onPause() {
        if (isRecording) stopRecording()
        cameraEngine.closeCamera()
        super.onPause()
    }

    override fun onCameraOpened(characteristics: CameraCharacteristics) {
        zoomController.updateCamera(characteristics)
        val previewSize = cameraEngine.streamManager.getPreviewSize() ?: return
        val captureSize = cameraEngine.streamManager.getCaptureSize()
        
        runOnUiThread { 
            // Display exact preview and capture overrides in top control bar
            txtResInfo.text = "Pre: ${previewSize.width}x${previewSize.height} | Cap: ${captureSize?.width}x${captureSize?.height}"
            
            // Adapt to orientation to avoid stretching on Foldables & Normal Rotation
            val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            if (isLandscape) {
                textureView.setAspectRatio(previewSize.width, previewSize.height)
            } else {
                textureView.setAspectRatio(previewSize.height, previewSize.width)
            }
        }
        
        val texture = textureView.surfaceTexture ?: return
        // CRITICAL FIX: Set the default buffer size to match the camera preview stream size
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        
        val surface = Surface(texture)
        
        // ----------------------------------------------------------------------------------
        // Dynamic Stream Combinations Selector for Advanced HAL timing & throughput testing
        // ----------------------------------------------------------------------------------
        when (overrideStreamCombo) {
            1 -> {
                // Combo A: Preview Only (SurfaceTexture)
                Log.d("MainActivity", "Configuring Combo 1: Preview Only stream")
                cameraEngine.startPreview(surface, emptyList(), isVideo = false)
            }
            2 -> {
                // Combo B: Preview + Photo (SurfaceTexture + ImageReader JPEG)
                Log.d("MainActivity", "Configuring Combo 2: Preview + JPEG streams")
                val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!) { }
                cameraEngine.startPreview(surface, listOf(captureSurface), isVideo = false)
            }
            3 -> {
                // Combo C: Preview + Video (SurfaceTexture + MediaRecorder Surface)
                Log.d("MainActivity", "Configuring Combo 3: Preview + Video Recording streams")
                if (mediaRecorder == null) prepareMediaRecorder()
                val recordingSurface = mediaRecorder?.surface
                if (recordingSurface != null) {
                    cameraEngine.startPreview(surface, listOf(recordingSurface), isVideo = true)
                } else {
                    cameraEngine.startPreview(surface, emptyList(), isVideo = false)
                }
            }
            4 -> {
                // Combo D: Preview + JPEG Photo + Video Surface (All three output streams)
                Log.d("MainActivity", "Configuring Combo 4: Preview + JPEG + Video recording full stream combination")
                val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!) { }
                if (mediaRecorder == null) prepareMediaRecorder()
                val recordingSurface = mediaRecorder?.surface
                val outputSurfaces = mutableListOf<Surface>()
                outputSurfaces.add(captureSurface)
                if (recordingSurface != null) {
                    outputSurfaces.add(recordingSurface)
                }
                cameraEngine.startPreview(surface, outputSurfaces, isVideo = true)
            }
            else -> {
                // Fallback standard behavior based on current active UI tab
                if (currentMode == CameraMode.PHOTO) {
                    val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!) { } 
                    cameraEngine.startPreview(surface, listOf(captureSurface), isVideo = false)
                } else {
                    if (mediaRecorder == null) prepareMediaRecorder()
                    mediaRecorder?.surface?.let { cameraEngine.startPreview(surface, listOf(it), isVideo = true) }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val previewSize = cameraEngine.streamManager.getPreviewSize()
        if (previewSize != null) {
            val isLandscape = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            runOnUiThread {
                if (isLandscape) {
                    textureView.setAspectRatio(previewSize.width, previewSize.height)
                } else {
                    textureView.setAspectRatio(previewSize.height, previewSize.width)
                }
            }
        }
    }

    override fun onCameraClosed() {
        runOnUiThread {
            Log.d("MainActivity", "onCameraClosed: HAL has completed device flush and close!")
            val pendingId = pendingCameraId
            if (overrideSyncSwitch && pendingId != null) {
                pendingCameraId = null
                Log.d("MainActivity", "onCameraClosed: Triggering delayed open for pending camera: $pendingId")
                if (textureView.isAvailable) {
                    cameraEngine.openCamera(pendingId, overridePreviewSize, overrideCaptureSize, overrideEisMode, overrideHdrProfile)
                }
            }
        }
    }
    override fun onError(error: Int) {
        val errorMsg = when (error) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE (1)"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE (2)"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED (3)"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE (4)"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE (5)"
            else -> "UNKNOWN_ERROR ($error)"
        }
        runOnUiThread {
            Toast.makeText(this@MainActivity, "Camera Open Failed: $errorMsg", Toast.LENGTH_LONG).show()
        }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null
    }

    private fun allPermissionsGranted(): Boolean {
        val cameraGranted = ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val audioGranted = ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return cameraGranted && audioGranted
    }
}
