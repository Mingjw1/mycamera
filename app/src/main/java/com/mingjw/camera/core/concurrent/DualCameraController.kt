package com.mingjw.camera.core.concurrent

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import com.mingjw.camera.core.ImageUtils
import com.mingjw.camera.core.MediaRepository
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.combo.JpegOrientation
import com.mingjw.camera.core.combo.PreviewTransform
import com.mingjw.camera.core.combo.toDim
import com.mingjw.camera.core.combo.toSize
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

enum class DualCameraRole(val label: String) {
    PRIMARY("Primary"),
    SECONDARY("Secondary")
}

enum class DualCameraFailureKind {
    MAX_CAMERAS_IN_USE,
    CAMERA_IN_USE,
    CAMERA_DISABLED,
    CAMERA_DISCONNECTED,
    CAMERA_DEVICE,
    CAMERA_SERVICE,
    SECURITY,
    UNSUPPORTED,
    SESSION_CONFIGURE_FAILED,
    CAPTURE_FAILED,
    TIMEOUT,
    UNKNOWN
}

/**
 * Normalized concurrent-camera failure with a user-facing message. Device errors and
 * CameraAccessException reasons use separate mapping helpers because their numeric values overlap.
 */
data class DualCameraError(
    val role: DualCameraRole,
    val kind: DualCameraFailureKind,
    val detail: String = ""
) {
    val isConcurrencyLimit: Boolean
        get() = kind == DualCameraFailureKind.MAX_CAMERAS_IN_USE ||
            kind == DualCameraFailureKind.CAMERA_IN_USE

    fun friendlyMessage(): String = when (kind) {
        DualCameraFailureKind.MAX_CAMERAS_IN_USE ->
            "并发相机超限（ERROR_MAX_CAMERAS_IN_USE）：设备无法同时打开两颗摄像头，请关闭其它相机应用或改用系统官方并发组合后重试。"
        DualCameraFailureKind.CAMERA_IN_USE ->
            "摄像头正被占用（CAMERA_IN_USE）：请关闭其它正在使用相机的应用后重试。"
        DualCameraFailureKind.CAMERA_DISABLED ->
            "摄像头已被系统禁用（ERROR_CAMERA_DISABLED），请检查设备策略。"
        DualCameraFailureKind.CAMERA_DISCONNECTED ->
            "摄像头连接已断开（${role.label}），请重试。"
        DualCameraFailureKind.CAMERA_DEVICE ->
            "摄像头设备异常（ERROR_CAMERA_DEVICE），请重试或更换镜头组合。"
        DualCameraFailureKind.CAMERA_SERVICE ->
            "相机服务异常（ERROR_CAMERA_SERVICE），请稍后重试。"
        DualCameraFailureKind.SECURITY ->
            "缺少相机权限，请授予 CAMERA 权限后重试。"
        DualCameraFailureKind.UNSUPPORTED ->
            "当前设备不支持该并发镜头组合（${role.label}）：镜头 ID 无效或缺少预览/拍照输出能力。"
        DualCameraFailureKind.SESSION_CONFIGURE_FAILED ->
            "并发预览会话创建失败（${role.label}）：硬件可能不支持同时输出双路预览与拍照流。"
        DualCameraFailureKind.CAPTURE_FAILED ->
            "静态拍照请求失败（${role.label}）：${detail.ifBlank { "未提供原因" }}"
        DualCameraFailureKind.TIMEOUT ->
            "双摄抓拍超时（${role.label}），请重试。"
        DualCameraFailureKind.UNKNOWN ->
            "双摄启动失败（${role.label}）：${detail.ifBlank { "未知错误" }}"
    }

    companion object {
        fun fromStateError(role: DualCameraRole, code: Int, detail: String = ""): DualCameraError {
            val kind = when (code) {
                CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> DualCameraFailureKind.CAMERA_IN_USE
                CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> DualCameraFailureKind.MAX_CAMERAS_IN_USE
                CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> DualCameraFailureKind.CAMERA_DISABLED
                CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> DualCameraFailureKind.CAMERA_DEVICE
                CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> DualCameraFailureKind.CAMERA_SERVICE
                else -> DualCameraFailureKind.UNKNOWN
            }
            return DualCameraError(role, kind, detail.ifBlank { "state error $code" })
        }

        fun fromAccessReason(role: DualCameraRole, reason: Int, detail: String = ""): DualCameraError {
            val kind = when (reason) {
                CameraAccessException.CAMERA_DISABLED -> DualCameraFailureKind.CAMERA_DISABLED
                CameraAccessException.CAMERA_IN_USE -> DualCameraFailureKind.CAMERA_IN_USE
                CameraAccessException.MAX_CAMERAS_IN_USE -> DualCameraFailureKind.MAX_CAMERAS_IN_USE
                CameraAccessException.CAMERA_DISCONNECTED -> DualCameraFailureKind.CAMERA_DISCONNECTED
                CameraAccessException.CAMERA_ERROR -> DualCameraFailureKind.CAMERA_DEVICE
                else -> DualCameraFailureKind.UNKNOWN
            }
            return DualCameraError(role, kind, detail.ifBlank { "access reason $reason" })
        }

        fun fromAccessException(role: DualCameraRole, error: CameraAccessException): DualCameraError =
            fromAccessReason(role, error.reason, error.message.orEmpty())
    }
}

/**
 * Lifecycle of the strict two-phase Open-Open -> Config-Config concurrent pipeline.
 */
enum class ConcurrentState {
    IDLE,
    OPENING_BOTH,
    BOTH_DEVICES_OPENED,
    CONFIGURING_SESSIONS,
    PREVIEWING,
    CLOSED
}

/**
 * Pure two-phase concurrency gate. Sessions may only be dispatched once BOTH camera devices
 * reported onOpened AND BOTH preview surfaces are ready. Keeping this state machine free of
 * Android types makes the barrier directly unit-testable.
 */
internal class ConcurrentBarrier {
    private val openedRoles = mutableSetOf<DualCameraRole>()
    private val readySurfaces = mutableSetOf<DualCameraRole>()
    private var sessionsDispatched = false
    private var failed = false

    var state: ConcurrentState = ConcurrentState.IDLE
        private set

    val openedCount: Int
        get() = openedRoles.size
    val isFailed: Boolean
        get() = failed
    val isSessionsDispatched: Boolean
        get() = sessionsDispatched

    fun reset() {
        openedRoles.clear()
        readySurfaces.clear()
        sessionsDispatched = false
        failed = false
        state = ConcurrentState.IDLE
    }

    fun onOpenRequested() {
        if (state == ConcurrentState.IDLE) state = ConcurrentState.OPENING_BOTH
    }

    /** Records one onOpened callback and returns the total number of opened roles. */
    fun onDeviceOpened(role: DualCameraRole): Int {
        if (state == ConcurrentState.CLOSED || failed) return openedRoles.size
        openedRoles.add(role)
        if (state == ConcurrentState.OPENING_BOTH && openedRoles.size >= REQUIRED_ROLES.size) {
            state = ConcurrentState.BOTH_DEVICES_OPENED
        }
        return openedRoles.size
    }

    fun updateSurfaceReady(role: DualCameraRole, ready: Boolean) {
        if (state == ConcurrentState.CLOSED) return
        if (ready) readySurfaces.add(role) else readySurfaces.remove(role)
    }

    /**
     * Returns true exactly once, and only when both devices are open and both surfaces are ready.
     * Any single-side open or single-side surface readiness must keep returning false.
     */
    fun tryEnterConfigPhase(): Boolean {
        if (failed || sessionsDispatched || state == ConcurrentState.CLOSED) return false
        if (openedRoles.size < REQUIRED_ROLES.size) return false
        if (!readySurfaces.containsAll(REQUIRED_ROLES)) return false
        sessionsDispatched = true
        state = ConcurrentState.CONFIGURING_SESSIONS
        return true
    }

    fun onFailure(role: DualCameraRole) {
        if (state == ConcurrentState.CLOSED) return
        failed = true
        openedRoles.remove(role)
    }

    fun onPreviewStarted() {
        if (state == ConcurrentState.CONFIGURING_SESSIONS) {
            state = ConcurrentState.PREVIEWING
        }
    }

    fun markClosed() {
        state = ConcurrentState.CLOSED
        failed = true
        openedRoles.clear()
        readySurfaces.clear()
    }

    private companion object {
        val REQUIRED_ROLES = setOf(DualCameraRole.PRIMARY, DualCameraRole.SECONDARY)
    }
}

/**
 * Balanced preview/JPEG size policy for two simultaneous pipelines. Pure [Dim]-based helpers keep
 * decisions testable under local JVM unit tests where android.util.Size is stubbed.
 */
object PreviewSizePolicy {

    internal val DEFAULT_PREVIEW = Dim(1920, 1080)
    internal const val SEPARATE_STREAM_MAX_WIDTH = 4096
    internal const val CONCURRENT_STILL_MAX_WIDTH = 1920
    private const val PREFERRED_RATIO = 16.0 / 9.0
    private const val RATIO_TOLERANCE = 0.05

    fun choosePreviewSize(sizes: Array<Size>?): Size =
        choosePreviewDim(sizes?.map { it.toDim() }.orEmpty()).toSize()

    fun chooseStillSize(
        sizes: Array<Size>?,
        previewSize: Size,
        maxWidth: Int = CONCURRENT_STILL_MAX_WIDTH
    ): Size =
        chooseStillDim(sizes?.map { it.toDim() }.orEmpty(), previewSize.toDim(), maxWidth).toSize()

    /** Prefers 1920x1080, then 1280x720, then the largest 16:9 size up to 1080p. */
    internal fun choosePreviewDim(sizes: List<Dim>): Dim {
        val usable = sizes.map { normalize(it) }.filter { isValid(it) }.distinct()
        if (usable.isEmpty()) return DEFAULT_PREVIEW

        usable.firstOrNull { it.width == 1920 && it.height == 1080 }?.let { return it }
        usable.firstOrNull { it.width == 1280 && it.height == 720 }?.let { return it }

        val sixteenByNine = usable.filter { isRatioClose(it, PREFERRED_RATIO) }
        sixteenByNine.filter { it.width <= 1920 }.maxByOrNull { it.area }?.let { return it }
        if (sixteenByNine.isNotEmpty()) {
            return sixteenByNine.minByOrNull { abs(it.width - 1920) }!!
        }
        usable.filter { it.width <= 1920 }.maxByOrNull { it.area }?.let { return it }
        return usable.minByOrNull { it.area }!!
    }

    /**
     * Picks a high-quality JPEG size matching the preview aspect ratio when possible, capped at
     * [maxWidth] to keep two concurrent still buffers within memory and ISP budgets.
     */
    internal fun chooseStillDim(
        sizes: List<Dim>,
        preview: Dim,
        maxWidth: Int = SEPARATE_STREAM_MAX_WIDTH
    ): Dim {
        val normalPreview = normalize(preview).takeIf(::isValid) ?: DEFAULT_PREVIEW
        val usable = sizes.map { normalize(it) }.filter { isValid(it) }.distinct()
        if (usable.isEmpty()) return normalPreview

        val previewRatio = normalPreview.width.toDouble() / normalPreview.height.toDouble()
        val sameAspect = usable.filter { isRatioClose(it, previewRatio) }
        val pool = sameAspect.ifEmpty { usable }
        pool.filter { it.width <= maxWidth }.maxByOrNull { it.area }?.let { return it }
        return pool.minByOrNull { it.area }!!
    }

    private fun normalize(dim: Dim): Dim =
        if (dim.width >= dim.height) dim else Dim(dim.height, dim.width)

    private fun isValid(dim: Dim): Boolean = dim.width > 0 && dim.height > 0

    private fun isRatioClose(dim: Dim, targetRatio: Double): Boolean {
        val ratio = dim.width.toDouble() / dim.height.toDouble()
        return abs(ratio - targetRatio) <= RATIO_TOLERANCE
    }
}

/**
 * One independent Camera2 pipeline (device -> session -> preview surface + JPEG ImageReader).
 * Camera2 calls run on the pipeline's dedicated background [Handler]; preview transforms are
 * marshalled to the TextureView's UI thread.
 */
abstract class CameraStreamPipeline(
    val role: DualCameraRole,
    val cameraId: String,
    val textureView: TextureView,
    val surfaceTextureListener: TextureView.SurfaceTextureListener,
    protected val handler: Handler,
    private val cameraManager: CameraManager,
    private val callbacks: Callbacks,
    val requestedPreviewDim: Dim? = null,
    val requestedStabilizationMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
    val requestedDynamicRangeProfile: Long = 1L
) {
    interface Callbacks {
        fun onDeviceOpened(pipeline: CameraStreamPipeline)
        fun onSurfaceReady(pipeline: CameraStreamPipeline)
        fun onPreviewStarted(pipeline: CameraStreamPipeline)
        fun onPipelineError(pipeline: CameraStreamPipeline, error: DualCameraError)
        fun onStillBytesReady(pipeline: CameraStreamPipeline, snapshotId: Long, bytes: ByteArray)
        fun onSnapshotFailed(pipeline: CameraStreamPipeline, snapshotId: Long, message: String)
    }

    @Volatile
    var closed: Boolean = false
        private set

    @Volatile
    var previewing: Boolean = false
        private set

    /** True once bindSurface has created both previewSurface and stillReader for this pipeline. */
    @Volatile
    var isSurfaceReady: Boolean = false
        private set

    var cameraDevice: CameraDevice? = null
        private set
    var captureSession: CameraCaptureSession? = null
        private set
    var stillReader: ImageReader? = null
        private set
    var previewSurface: Surface? = null
        private set
    var previewSize: Size = Size(PreviewSizePolicy.DEFAULT_PREVIEW.width, PreviewSizePolicy.DEFAULT_PREVIEW.height)
        private set
    var stillSize: Size = previewSize
        private set
    var sensorOrientation: Int = 0
        private set
    var isFrontFacing: Boolean = false
        private set

    private var characteristics: CameraCharacteristics? = null
    private var opening = false
    private var sessionGeneration = 0

    @Volatile
    private var pendingSnapshotId: Long = 0L

    @Volatile
    private var shutdownCompletionCallback: (() -> Unit)? = null

    private fun notifyShutdownComplete() {
        val cb = shutdownCompletionCallback
        shutdownCompletionCallback = null
        cb?.invoke()
    }

    val saveTag: String
        get() = if (role == DualCameraRole.PRIMARY) "IMG_DUAL_PRIMARY" else "IMG_DUAL_SECONDARY"

    private val stateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            opening = false
            if (closed) {
                Log.i(TAG, "onOpened($role) received while closed -> closing camera $cameraId immediately")
                runCatching { camera.close() }
                handler.postDelayed({ notifyShutdownComplete() }, 100L)
                return
            }
            cameraDevice = camera
            Log.i(TAG, "onOpened($role) cameraId=$cameraId")
            callbacks.onDeviceOpened(this@CameraStreamPipeline)
        }

        override fun onDisconnected(camera: CameraDevice) {
            opening = false
            if (cameraDevice === camera) cameraDevice = null
            runCatching { camera.close() }
            if (closed) {
                notifyShutdownComplete()
                return
            }
            fail(DualCameraError(role, DualCameraFailureKind.CAMERA_DISCONNECTED, "camera $cameraId disconnected"))
        }

        override fun onError(camera: CameraDevice, error: Int) {
            opening = false
            if (cameraDevice === camera) cameraDevice = null
            runCatching { camera.close() }
            if (closed) {
                notifyShutdownComplete()
                return
            }
            fail(DualCameraError.fromStateError(role, error))
        }

        override fun onClosed(camera: CameraDevice) {
            if (cameraDevice === camera) cameraDevice = null
        }
    }

    /**
     * Phase B entry: opens this pipeline's camera device. Called concurrently for both pipelines
     * by [DualCameraController.start]; deliberately decoupled from TextureView surface binding.
     */
    fun openCamera() {
        if (closed) return
        val posted = handler.post { openCameraInternal() }
        if (!posted) {
            Log.w(TAG, "$role: handler unavailable while opening camera")
            fail(DualCameraError(role, DualCameraFailureKind.UNKNOWN, "background handler unavailable"))
        }
    }

    /**
     * Phase D entry: called by the controller only after the Open-Open barrier is satisfied
     * (both devices onOpened and both surfaces ready). Never invoked from a single pipeline.
     */
    fun configureSession() {
        val posted = handler.post {
            if (closed || !isSurfaceReady) return@post
            if (cameraDevice == null || previewSurface == null || stillReader == null) return@post
            if (captureSession != null) return@post
            Log.i(TAG, "createCaptureSession($role)")
            createCaptureSessionInternal()
        }
        if (!posted) {
            Log.w(TAG, "$role: handler unavailable while configuring session")
        }
    }

    /** Non-blocking safe teardown used to close the peer pipeline when one side fails. */
    fun abortOnFailure() {
        val posted = handler.post {
            teardownPipeline()
        }
        if (!posted) {
            Log.w(TAG, "$role: handler unavailable while aborting pipeline")
        }
    }

    private val layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (r - l != or - ol || b - t != ob - ot) {
            applyPreviewTransform()
        }
    }

    /** Attaches this pipeline's listener and binds an already available surface, if any. */
    fun attach() {
        if (closed) return
        textureView.addOnLayoutChangeListener(layoutListener)
        textureView.surfaceTextureListener = surfaceTextureListener
        if (textureView.isAvailable) {
            val surfaceTexture = textureView.surfaceTexture
            if (surfaceTexture != null) {
                surfaceTextureListener.onSurfaceTextureAvailable(
                    surfaceTexture,
                    textureView.width,
                    textureView.height
                )
            }
        }
    }

    /** Called from the TextureView listener on the main thread. */
    fun onSurfaceAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (closed) return
        if (!handler.post { bindSurface(surfaceTexture, width, height) }) {
            Log.w(TAG, "$role: handler unavailable while binding surface")
        }
    }

    /** Called from the TextureView listener on the main thread. */
    fun onSurfaceSizeChanged(width: Int, height: Int) {
        if (closed) return
        applyPreviewTransform()
    }

    /** Called from the TextureView listener; returning true lets TextureView release the texture. */
    fun onSurfaceDestroyed() {
        if (closed) return
        handler.post { if (!closed) teardownPipeline() }
    }

    private fun bindSurface(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (closed) return
        if (previewSurface != null) {
            if (!isSurfaceReady) {
                isSurfaceReady = true
                callbacks.onSurfaceReady(this)
            }
            return
        }

        val chars = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (t: Throwable) {
            fail(DualCameraError(role, DualCameraFailureKind.UNSUPPORTED, "invalid camera id $cameraId: ${t.message}"))
            return
        }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) {
            fail(DualCameraError(role, DualCameraFailureKind.UNSUPPORTED, "missing stream configuration map"))
            return
        }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)
        if (previewSizes.isNullOrEmpty() || jpegSizes.isNullOrEmpty()) {
            fail(DualCameraError(role, DualCameraFailureKind.UNSUPPORTED, "missing preview or JPEG output sizes"))
            return
        }

        characteristics = chars
        isFrontFacing = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        previewSize = if (requestedPreviewDim != null && previewSizes.any { it.width == requestedPreviewDim.width && it.height == requestedPreviewDim.height }) {
            requestedPreviewDim.toSize()
        } else {
            PreviewSizePolicy.choosePreviewSize(previewSizes)
        }
        stillSize = PreviewSizePolicy.chooseStillSize(
            jpegSizes,
            previewSize,
            PreviewSizePolicy.CONCURRENT_STILL_MAX_WIDTH
        )

        val reader = try {
            ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 2)
        } catch (t: Throwable) {
            fail(DualCameraError(role, DualCameraFailureKind.UNSUPPORTED, "cannot allocate JPEG ImageReader: ${t.message}"))
            return
        }
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        stillReader = reader

        try {
            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface = Surface(surfaceTexture)
        } catch (t: Throwable) {
            fail(DualCameraError(role, DualCameraFailureKind.UNKNOWN, "cannot create preview surface: ${t.message}"))
            return
        }

        applyPreviewTransform()
        isSurfaceReady = true
        Log.i(
            TAG,
            "bindSurface($role) preview=${previewSize.width}x${previewSize.height} " +
                "still=${stillSize.width}x${stillSize.height}"
        )
        callbacks.onSurfaceReady(this)
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal() {
        if (closed || opening || cameraDevice != null) return
        opening = true
        Log.i(TAG, "openCamera($role) cameraId=$cameraId")
        try {
            cameraManager.openCamera(cameraId, stateCallback, handler)
        } catch (e: SecurityException) {
            opening = false
            fail(DualCameraError(role, DualCameraFailureKind.SECURITY, e.message.orEmpty()))
        } catch (e: CameraAccessException) {
            opening = false
            fail(DualCameraError.fromAccessException(role, e))
        } catch (e: IllegalArgumentException) {
            opening = false
            fail(DualCameraError(role, DualCameraFailureKind.UNSUPPORTED, e.message.orEmpty()))
        } catch (t: Throwable) {
            opening = false
            fail(DualCameraError(role, DualCameraFailureKind.UNKNOWN, t.message ?: t.javaClass.simpleName))
        }
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSessionInternal() {
        val device = cameraDevice ?: return
        val preview = previewSurface ?: return
        val reader = stillReader ?: return
        val generation = ++sessionGeneration

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && requestedDynamicRangeProfile != 1L) {
            val supportedProfiles = characteristics?.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles.orEmpty()
            if (supportedProfiles.contains(requestedDynamicRangeProfile)) {
                val previewConfig = OutputConfiguration(preview).apply {
                    setDynamicRangeProfile(requestedDynamicRangeProfile)
                }
                val stillConfig = OutputConfiguration(reader.surface)
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(previewConfig, stillConfig),
                    { r -> handler.post(r) },
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (closed || generation != sessionGeneration) {
                                runCatching { session.close() }
                                return
                            }
                            captureSession = session
                            Log.i(TAG, "onConfigured($role)")
                            startPreviewInternal(session)
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            runCatching { session.close() }
                            if (closed || generation != sessionGeneration) return
                            Log.w(TAG, "onConfigureFailed($role)")
                            fail(
                                DualCameraError(
                                    role,
                                    DualCameraFailureKind.SESSION_CONFIGURE_FAILED,
                                    "SessionConfiguration onConfigureFailed"
                                )
                            )
                        }
                    }
                )
                try {
                    device.createCaptureSession(sessionConfig)
                    return
                } catch (t: Throwable) {
                    Log.w(TAG, "$role: SessionConfiguration with HDR profile failed, fallback to createCaptureSession", t)
                }
            }
        }

        try {
            device.createCaptureSession(
                listOf(preview, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (closed || generation != sessionGeneration) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        Log.i(TAG, "onConfigured($role)")
                        startPreviewInternal(session)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        runCatching { session.close() }
                        if (closed || generation != sessionGeneration) return
                        Log.w(TAG, "onConfigureFailed($role)")
                        fail(
                            DualCameraError(
                                role,
                                DualCameraFailureKind.SESSION_CONFIGURE_FAILED,
                                "CameraCaptureSession onConfigureFailed"
                            )
                        )
                    }
                },
                handler
            )
        } catch (e: CameraAccessException) {
            fail(DualCameraError.fromAccessException(role, e))
        } catch (e: IllegalStateException) {
            fail(DualCameraError(role, DualCameraFailureKind.SESSION_CONFIGURE_FAILED, e.message.orEmpty()))
        } catch (e: IllegalArgumentException) {
            fail(DualCameraError(role, DualCameraFailureKind.UNSUPPORTED, e.message.orEmpty()))
        }
    }

    private fun startPreviewInternal(session: CameraCaptureSession) {
        val device = cameraDevice ?: return
        val surface = previewSurface ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(surface)
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            applyContinuousAf(builder)
            applyStabilization(builder)
            session.setRepeatingRequest(builder.build(), null, handler)
            previewing = true
            Log.i(TAG, "setRepeatingRequest($role)")
            callbacks.onPreviewStarted(this)
        } catch (e: CameraAccessException) {
            fail(DualCameraError.fromAccessException(role, e))
        } catch (e: IllegalStateException) {
            fail(DualCameraError(role, DualCameraFailureKind.SESSION_CONFIGURE_FAILED, e.message.orEmpty()))
        } catch (e: IllegalArgumentException) {
            fail(DualCameraError(role, DualCameraFailureKind.UNSUPPORTED, e.message.orEmpty()))
        }
    }

    private fun applyStabilization(builder: CaptureRequest.Builder) {
        if (requestedStabilizationMode == CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF) return
        val available = characteristics?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList().orEmpty()
        if (available.contains(requestedStabilizationMode)) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, requestedStabilizationMode)
        }
    }

    private fun applyContinuousAf(builder: CaptureRequest.Builder) {
        val afModes = characteristics?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (afModes != null && afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
    }

    fun applyPreviewTransform() {
        val size = previewSize
        val view = textureView
        view.post {
            if (closed) return@post
            val vw = view.width
            val vh = view.height
            if (vw <= 0 || vh <= 0) return@post
            val rotation = when (view.display?.rotation ?: Surface.ROTATION_0) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val transform = PreviewTransform.centerCrop(vw, vh, size.width, size.height, rotation)
            val matrix = Matrix().apply {
                setScale(transform.scaleX, transform.scaleY, vw / 2f, vh / 2f)
                postRotate(transform.rotation, vw / 2f, vh / 2f)
            }
            view.setTransform(matrix)
        }
    }

    /** Triggers one JPEG still capture on this pipeline's handler. */
    fun captureStill(snapshotId: Long, displayRotationDegrees: Int) {
        if (closed) {
            callbacks.onSnapshotFailed(this, snapshotId, "pipeline closed")
            return
        }
        val posted = handler.post { captureStillInternal(snapshotId, displayRotationDegrees) }
        if (!posted) {
            callbacks.onSnapshotFailed(this, snapshotId, "background handler unavailable")
        }
    }

    private fun captureStillInternal(snapshotId: Long, displayRotationDegrees: Int) {
        if (closed) {
            callbacks.onSnapshotFailed(this, snapshotId, "pipeline closed")
            return
        }
        if (pendingSnapshotId != 0L) {
            callbacks.onSnapshotFailed(this, snapshotId, "previous capture still in flight")
            return
        }
        val session = captureSession
        val reader = stillReader
        val device = cameraDevice
        if (session == null || reader == null || device == null) {
            callbacks.onSnapshotFailed(this, snapshotId, "camera/session not ready")
            return
        }
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(reader.surface)
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            applyContinuousAf(builder)
            builder.set(
                CaptureRequest.JPEG_ORIENTATION,
                JpegOrientation.compute(sensorOrientation, displayRotationDegrees, isFrontFacing)
            )
            builder.set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY.toByte())
            pendingSnapshotId = snapshotId
            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        if (pendingSnapshotId == snapshotId) {
                            pendingSnapshotId = 0L
                            callbacks.onSnapshotFailed(
                                this@CameraStreamPipeline,
                                snapshotId,
                                "capture failed: ${failure.reason}"
                            )
                        }
                    }
                },
                handler
            )
        } catch (e: CameraAccessException) {
            pendingSnapshotId = 0L
            callbacks.onSnapshotFailed(this, snapshotId, e.message ?: "CameraAccessException")
        } catch (e: IllegalStateException) {
            pendingSnapshotId = 0L
            callbacks.onSnapshotFailed(this, snapshotId, e.message ?: "session closed")
        } catch (e: IllegalArgumentException) {
            pendingSnapshotId = 0L
            callbacks.onSnapshotFailed(this, snapshotId, e.message ?: "invalid capture request")
        }
    }

    fun cancelPendingSnapshot(snapshotId: Long) {
        handler.post {
            if (pendingSnapshotId == snapshotId) pendingSnapshotId = 0L
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            null
        }
        if (image == null) {
            val pendingId = pendingSnapshotId
            if (pendingId != 0L) {
                pendingSnapshotId = 0L
                callbacks.onSnapshotFailed(this, pendingId, "ImageReader returned no image")
            }
            return
        }
        val snapshotId = pendingSnapshotId
        if (snapshotId == 0L) {
            runCatching { image.close() }
            return
        }
        pendingSnapshotId = 0L
        val bytes = try {
            ImageUtils.imageToByteArray(image)
        } catch (t: Throwable) {
            callbacks.onSnapshotFailed(this, snapshotId, t.message ?: "failed to read JPEG buffer")
            return
        } finally {
            runCatching { image.close() }
        }
        callbacks.onStillBytesReady(this, snapshotId, bytes)
    }

    private fun fail(error: DualCameraError) {
        if (closed) return
        teardownPipeline()
        callbacks.onPipelineError(this, error)
    }

    /** Closes Session -> Device -> ImageReader -> Surface in that order. Runs on handler thread. */
    private fun teardownPipeline() {
        sessionGeneration++
        previewing = false
        opening = false
        isSurfaceReady = false
        pendingSnapshotId = 0L

        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { stillReader?.setOnImageAvailableListener(null, null) }
        runCatching { stillReader?.close() }
        stillReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        runCatching { textureView.removeOnLayoutChangeListener(layoutListener) }
    }

    fun markClosed() {
        closed = true
    }

    /** Final shutdown; runs on the handler thread queued just before quitting it. */
    fun shutdown(onComplete: () -> Unit = {}) {
        closed = true
        teardownPipeline()
        if (opening) {
            Log.i(TAG, "$role: camera is in-flight opening during shutdown, awaiting terminal callback...")
            shutdownCompletionCallback = onComplete
            handler.postDelayed({
                if (shutdownCompletionCallback != null) {
                    Log.w(TAG, "$role: openCamera timeout during shutdown, proceeding")
                    notifyShutdownComplete()
                }
            }, 2500L)
        } else {
            handler.postDelayed({
                onComplete()
            }, 100L)
        }
    }

    private companion object {
        const val TAG = "DualCameraController"
        const val JPEG_QUALITY = 95
    }
}

class PrimaryPipeline(
    cameraId: String,
    textureView: TextureView,
    surfaceTextureListener: TextureView.SurfaceTextureListener,
    handler: Handler,
    cameraManager: CameraManager,
    callbacks: Callbacks,
    requestedPreviewDim: Dim? = null,
    requestedStabilizationMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
    requestedDynamicRangeProfile: Long = 1L
) : CameraStreamPipeline(
    DualCameraRole.PRIMARY,
    cameraId,
    textureView,
    surfaceTextureListener,
    handler,
    cameraManager,
    callbacks,
    requestedPreviewDim,
    requestedStabilizationMode,
    requestedDynamicRangeProfile
)

class SecondaryPipeline(
    cameraId: String,
    textureView: TextureView,
    surfaceTextureListener: TextureView.SurfaceTextureListener,
    handler: Handler,
    cameraManager: CameraManager,
    callbacks: Callbacks,
    requestedPreviewDim: Dim? = null,
    requestedStabilizationMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
    requestedDynamicRangeProfile: Long = 1L
) : CameraStreamPipeline(
    DualCameraRole.SECONDARY,
    cameraId,
    textureView,
    surfaceTextureListener,
    handler,
    cameraManager,
    callbacks,
    requestedPreviewDim,
    requestedStabilizationMode,
    requestedDynamicRangeProfile
)

/**
 * Coordinates two independent Camera2 pipelines for simultaneous preview and still capture.
 * Each pipeline owns its HandlerThread, camera device, capture session, preview surface and JPEG
 * ImageReader; the controller synchronizes only the dual snapshot lifecycle and release order.
 */
class DualCameraController(
    private val cameraManager: CameraManager,
    private val mediaRepository: MediaRepository,
    primaryTextureView: TextureView,
    secondaryTextureView: TextureView,
    private val listener: Listener,
    val primaryId: String,
    val secondaryId: String,
    val requestedPreviewDim: Dim? = null,
    val requestedStabilizationMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
    val requestedDynamicRangeProfile: Long = 1L
) : CameraStreamPipeline.Callbacks {

    interface Listener {
        /** Listener callbacks are always delivered on the main thread. */
        fun onPreviewStarted(role: DualCameraRole)
        fun onPipelineError(error: DualCameraError)
        fun onSnapshotSaved(role: DualCameraRole, snapshotId: Long, bitmap: Bitmap?, fileNameTag: String)
        fun onSnapshotFailed(role: DualCameraRole, snapshotId: Long, message: String)
    }

    private val released = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val capturing = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val snapshotLock = Any()
    private var activeSnapshotId = 0L
    private val pendingSnapshotRoles = mutableSetOf<DualCameraRole>()
    private val barrier = ConcurrentBarrier()

    /** Current strict Open-Open -> Config-Config lifecycle state. */
    val state: ConcurrentState
        get() = synchronized(this) { barrier.state }

    private val primaryThread = HandlerThread("DualCam-Primary").apply { start() }
    private val secondaryThread = HandlerThread("DualCam-Secondary").apply { start() }
    private val primaryHandler = Handler(primaryThread.looper)
    private val secondaryHandler = Handler(secondaryThread.looper)

    private val primaryListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            primaryPipeline.onSurfaceAvailable(surface, width, height)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            primaryPipeline.onSurfaceSizeChanged(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            primaryPipeline.onSurfaceDestroyed()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private val secondaryListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            secondaryPipeline.onSurfaceAvailable(surface, width, height)
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            secondaryPipeline.onSurfaceSizeChanged(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            secondaryPipeline.onSurfaceDestroyed()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    val primaryPipeline: PrimaryPipeline = PrimaryPipeline(
        cameraId = primaryId,
        textureView = primaryTextureView,
        surfaceTextureListener = primaryListener,
        handler = primaryHandler,
        cameraManager = cameraManager,
        callbacks = this,
        requestedPreviewDim = requestedPreviewDim,
        requestedStabilizationMode = requestedStabilizationMode,
        requestedDynamicRangeProfile = requestedDynamicRangeProfile
    )

    val secondaryPipeline: SecondaryPipeline = SecondaryPipeline(
        cameraId = secondaryId,
        textureView = secondaryTextureView,
        surfaceTextureListener = secondaryListener,
        handler = secondaryHandler,
        cameraManager = cameraManager,
        callbacks = this,
        requestedPreviewDim = requestedPreviewDim,
        requestedStabilizationMode = requestedStabilizationMode,
        requestedDynamicRangeProfile = requestedDynamicRangeProfile
    )

    private val snapshotTimeoutRunnable = Runnable { onSnapshotTimeout() }

    /** Re-computes and applies non-stretching centerCrop transforms on both TextureViews. */
    fun applyPreviewTransform() {
        primaryPipeline.applyPreviewTransform()
        secondaryPipeline.applyPreviewTransform()
    }

    /**
     * Starts both pipelines. Must be called on the main thread.
     *
     * Phase A/B: attaches the TextureView listeners (surface binding runs independently on each
     * pipeline handler) and immediately dispatches openCamera(Primary) & openCamera(Secondary)
     * concurrently on the two dedicated handler threads.
     */
    fun start() {
        if (released.get() || !started.compareAndSet(false, true)) return
        synchronized(this) {
            barrier.reset()
            barrier.onOpenRequested()
        }
        primaryPipeline.attach()
        secondaryPipeline.attach()
        Log.i(TAG, "openCamera(Primary) & openCamera(Secondary) ids=$primaryId/$secondaryId")
        primaryPipeline.openCamera()
        secondaryPipeline.openCamera()
    }

    /**
     * Fires one JPEG capture on both pipelines. Returns the shared snapshot id, or 0 when either
     * preview is not ready or another dual snapshot is already in flight.
     */
    fun takeDualSnapshot(): Long {
        if (released.get()) return 0L
        if (!primaryPipeline.previewing || !secondaryPipeline.previewing) return 0L
        if (!capturing.compareAndSet(false, true)) return 0L

        val snapshotId = System.currentTimeMillis()
        synchronized(snapshotLock) {
            activeSnapshotId = snapshotId
            pendingSnapshotRoles.clear()
            pendingSnapshotRoles.add(DualCameraRole.PRIMARY)
            pendingSnapshotRoles.add(DualCameraRole.SECONDARY)
        }
        val rotationDegrees = displayRotationDegrees()
        mainHandler.postDelayed(snapshotTimeoutRunnable, SNAPSHOT_TIMEOUT_MS)
        primaryPipeline.captureStill(snapshotId, rotationDegrees)
        secondaryPipeline.captureStill(snapshotId, rotationDegrees)
        return snapshotId
    }

    private fun displayRotationDegrees(): Int =
        when (primaryPipeline.textureView.display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    private fun onSnapshotTimeout() {
        if (released.get()) return
        val timedOutRoles: List<DualCameraRole>
        val snapshotId: Long
        synchronized(snapshotLock) {
            snapshotId = activeSnapshotId
            if (snapshotId == 0L) return
            timedOutRoles = pendingSnapshotRoles.toList()
            pendingSnapshotRoles.clear()
            activeSnapshotId = 0L
        }
        capturing.set(false)
        primaryPipeline.cancelPendingSnapshot(snapshotId)
        secondaryPipeline.cancelPendingSnapshot(snapshotId)
        for (role in timedOutRoles) {
            mainHandler.post {
                if (released.get()) return@post
                listener.onSnapshotFailed(role, snapshotId, "双摄抓拍超时")
            }
        }
    }

    private fun handleSnapshotResult(
        role: DualCameraRole,
        snapshotId: Long,
        bitmap: Bitmap?,
        success: Boolean,
        message: String?
    ) {
        var shouldNotify = false
        var batchDone = false
        synchronized(snapshotLock) {
            if (released.get() || snapshotId != activeSnapshotId) return
            if (!pendingSnapshotRoles.remove(role)) return
            shouldNotify = true
            if (pendingSnapshotRoles.isEmpty()) {
                activeSnapshotId = 0L
                batchDone = true
            }
        }
        if (batchDone) {
            capturing.set(false)
            mainHandler.removeCallbacks(snapshotTimeoutRunnable)
        }
        if (!shouldNotify) return
        val tag = if (role == DualCameraRole.PRIMARY) PRIMARY_TAG else SECONDARY_TAG
        mainHandler.post {
            if (released.get()) return@post
            if (success) {
                listener.onSnapshotSaved(role, snapshotId, bitmap, tag)
            } else {
                listener.onSnapshotFailed(role, snapshotId, message ?: "抓拍失败")
            }
        }
    }

    override fun onDeviceOpened(pipeline: CameraStreamPipeline) {
        var shouldAbort = false
        var openedCount = 0
        synchronized(this) {
            if (released.get() || barrier.isFailed) {
                shouldAbort = true
            } else {
                openedCount = barrier.onDeviceOpened(pipeline.role)
                Log.i(TAG, "onDeviceOpened(${pipeline.role.label}) ($openedCount/2)")
            }
        }
        if (shouldAbort) {
            pipeline.abortOnFailure()
            return
        }
        checkAndTriggerSessions()
    }

    override fun onSurfaceReady(pipeline: CameraStreamPipeline) {
        Log.i(TAG, "onSurfaceReady(${pipeline.role.label})")
        checkAndTriggerSessions()
    }

    /**
     * Strict Open-Open barrier: both callbacks must have reported onOpened (openedRoles.size >= 2)
     * AND both pipeline surfaces must be ready before dispatching createCaptureSession to either
     * pipeline. Config is dispatched simultaneously to both handlers and at most once.
     */
    private fun checkAndTriggerSessions() {
        var dispatch = false
        synchronized(this) {
            if (released.get()) return
            barrier.updateSurfaceReady(DualCameraRole.PRIMARY, primaryPipeline.isSurfaceReady)
            barrier.updateSurfaceReady(DualCameraRole.SECONDARY, secondaryPipeline.isSurfaceReady)
            dispatch = barrier.tryEnterConfigPhase()
        }
        if (!dispatch) return
        Log.i(TAG, "Barrier passed: Both cameras are OPEN. Entering Config-Config phase.")
        Log.i(TAG, "createCaptureSession(Primary) & createCaptureSession(Secondary)")
        primaryPipeline.configureSession()
        secondaryPipeline.configureSession()
    }

    override fun onPreviewStarted(pipeline: CameraStreamPipeline) {
        val role = pipeline.role
        synchronized(this) {
            if (released.get()) return
            barrier.onPreviewStarted()
        }
        Log.i(TAG, "onPreviewStarted(${role.label})")
        mainHandler.post {
            if (released.get()) return@post
            listener.onPreviewStarted(role)
        }
    }

    override fun onPipelineError(pipeline: CameraStreamPipeline, error: DualCameraError) {
        var otherToAbort: CameraStreamPipeline? = null
        var report = false
        synchronized(this) {
            if (released.get()) return
            val alreadyFailed = barrier.isFailed
            barrier.onFailure(pipeline.role)
            if (!alreadyFailed) {
                report = true
                otherToAbort =
                    if (pipeline.role == DualCameraRole.PRIMARY) secondaryPipeline else primaryPipeline
            }
        }
        if (!report) return
        Log.w(
            TAG,
            "Pipeline error (${pipeline.role.label}:${error.kind}): ${error.detail}; " +
                "aborting peer pipeline to avoid orphan handles"
        )
        otherToAbort?.abortOnFailure()
        mainHandler.post {
            if (!released.get()) listener.onPipelineError(error)
        }
    }

    override fun onStillBytesReady(pipeline: CameraStreamPipeline, snapshotId: Long, bytes: ByteArray) {
        if (released.get()) return
        mediaRepository.saveImage(bytes, pipeline.saveTag) { bitmap ->
            handleSnapshotResult(
                role = pipeline.role,
                snapshotId = snapshotId,
                bitmap = bitmap,
                success = true,
                message = null
            )
        }
    }

    override fun onSnapshotFailed(pipeline: CameraStreamPipeline, snapshotId: Long, message: String) {
        handleSnapshotResult(
            role = pipeline.role,
            snapshotId = snapshotId,
            bitmap = null,
            success = false,
            message = message
        )
    }

    /**
     * Releases both pipelines in order: close capture sessions, close camera devices, close
     * ImageReaders, release preview surfaces, then stop and join both handler threads.
     * Invokes [onClosed] on [mainHandler] when all pipelines have fully settled and devices are closed.
     */
    fun release(onClosed: (() -> Unit)? = null) {
        if (!released.compareAndSet(false, true)) {
            mainHandler.post { onClosed?.invoke() }
            return
        }
        mainHandler.removeCallbacks(snapshotTimeoutRunnable)
        synchronized(snapshotLock) {
            activeSnapshotId = 0L
            pendingSnapshotRoles.clear()
        }
        synchronized(this) {
            barrier.markClosed()
        }
        capturing.set(false)

        primaryPipeline.markClosed()
        secondaryPipeline.markClosed()
        detachListener(primaryPipeline.textureView, primaryListener)
        detachListener(secondaryPipeline.textureView, secondaryListener)

        val latch = AtomicInteger(2)
        fun checkAllClosed() {
            if (latch.decrementAndGet() == 0) {
                mainHandler.post {
                    Log.i(TAG, "All pipelines shutdown completed and cameras closed.")
                    onClosed?.invoke()
                }
            }
        }

        val postedPrimary = primaryHandler.post {
            primaryPipeline.shutdown {
                primaryThread.quitSafely()
                checkAllClosed()
            }
        }
        if (!postedPrimary) {
            primaryThread.quitSafely()
            checkAllClosed()
        }

        val postedSecondary = secondaryHandler.post {
            secondaryPipeline.shutdown {
                secondaryThread.quitSafely()
                checkAllClosed()
            }
        }
        if (!postedSecondary) {
            secondaryThread.quitSafely()
            checkAllClosed()
        }
    }

    private fun detachListener(view: TextureView, listener: TextureView.SurfaceTextureListener) {
        val detach = Runnable {
            if (view.surfaceTextureListener === listener) {
                view.surfaceTextureListener = null
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detach.run()
        } else {
            view.post(detach)
        }
    }

    private companion object {
        const val TAG = "DualCameraController"
        const val SNAPSHOT_TIMEOUT_MS = 7000L
        const val PRIMARY_TAG = "IMG_DUAL_PRIMARY"
        const val SECONDARY_TAG = "IMG_DUAL_SECONDARY"
    }
}


