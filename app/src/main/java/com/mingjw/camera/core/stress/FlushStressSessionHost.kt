package com.mingjw.camera.core.stress

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface

/**
 * Owns a short-lived offscreen CameraDevice + preview session so the embedded Flush stress card can
 * drive [FlushStressRunner] directly from StressLabActivity (without MainActivity's CameraEngine).
 * All Camera2 calls and the runner execute on one dedicated HandlerThread.
 */
class FlushStressSessionHost(
    private val cameraManager: CameraManager,
    private val cameraId: String,
    private val cmd: FlushStressCommand,
    private val listener: Listener
) {
    interface Listener {
        fun onStatus(message: String)
        fun onCycle(cycle: FlushStressCycleResult)
        fun onProgress(cycle: Int, total: Int, frames: Long, repeatLost: Long, abortElapsedMs: Long)
        fun onFinished(result: FlushStressResult?, error: String?)
    }

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewReader: ImageReader? = null
    private var stillReader: ImageReader? = null
    private var runner: FlushStressRunner? = null
    private var lastResult: FlushStressResult? = null
    private var started = false
    private var stopped = false
    private var finished = false
    private var stopReason: String? = null

    private val noopCallback = object : CameraCaptureSession.CaptureCallback() {}

    private val runnerListener = object : FlushStressListener {
        override fun onCycle(cycle: FlushStressCycleResult) {
            listener.onCycle(cycle)
        }

        override fun onProgress(cycle: Int, total: Int, frames: Long, repeatLost: Long, abortElapsedMs: Long) {
            listener.onProgress(cycle, total, frames, repeatLost, abortElapsedMs)
        }

        override fun onFinished(result: FlushStressResult) {
            lastResult = result
        }
    }

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        val worker = HandlerThread("FlushStressHost").apply { start() }
        val workerHandler = Handler(worker.looper)
        synchronized(lock) {
            thread = worker
            handler = workerHandler
        }
        listener.onStatus("Opening camera $cameraId for ${cmd.tag}...")
        workerHandler.post { openCamera() }
    }

    /** Requests an orderly stop; FlushStressRunner emits its ABORTED result and final cycle. */
    fun stop(reason: String) {
        val activeRunner: FlushStressRunner?
        val currentHandler: Handler?
        synchronized(lock) {
            if (finished) return
            stopped = true
            stopReason = reason
            activeRunner = runner
            currentHandler = handler
        }
        if (activeRunner != null) {
            activeRunner.stop(reason)
        } else {
            // If camera opening is already in flight, let onOpened close it cleanly; fall back after 3s.
            currentHandler?.postDelayed({
                if (runner == null && !finished) finish(null, stopReason ?: reason)
            }, 3000L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val currentHandler = synchronized(lock) { handler } ?: return
        if (isStoppedOrFinished()) {
            finish(null, stopReason ?: "Stopped before camera opened")
            return
        }
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(opened: CameraDevice) {
                    var rejected = false
                    synchronized(lock) {
                        if (stopped || finished) {
                            opened.close()
                            rejected = true
                        } else {
                            camera = opened
                        }
                    }
                    if (rejected) {
                        finish(null, stopReason ?: "Stopped before camera opened")
                        return
                    }
                    listener.onStatus("Camera $cameraId opened; preparing offscreen preview session...")
                    createSession(opened, currentHandler)
                }

                override fun onDisconnected(disconnected: CameraDevice) {
                    disconnected.close()
                    abortFromCamera("camera_disconnected")
                }

                override fun onError(errorCamera: CameraDevice, error: Int) {
                    errorCamera.close()
                    abortFromCamera("camera_error=$error")
                }
            }, currentHandler)
        } catch (t: Throwable) {
            finish(null, "Failed to open camera $cameraId: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun abortFromCamera(message: String) {
        val activeRunner = synchronized(lock) { runner }
        if (activeRunner != null) {
            activeRunner.stop(message)
        } else {
            finish(null, message)
        }
    }

    private fun createSession(device: CameraDevice, currentHandler: Handler) {
        val characteristics = try {
            cameraManager.getCameraCharacteristics(device.id)
        } catch (t: Throwable) {
            finish(null, "Failed to read characteristics: ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map == null) {
            finish(null, "Camera $cameraId has no StreamConfigurationMap")
            return
        }

        val previewSize = chooseSize(map.getOutputSizes(ImageFormat.YUV_420_888))
        if (previewSize == null) {
            finish(null, "Camera $cameraId does not advertise a YUV_420_888 preview size")
            return
        }

        val preview = try {
            ImageReader.newInstance(previewSize.width, previewSize.height, ImageFormat.YUV_420_888, 2).also {
                it.setOnImageAvailableListener(drainReader, currentHandler)
            }
        } catch (t: Throwable) {
            finish(null, "Failed to create preview reader: ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        val still: ImageReader? = if (cmd.captureEvery > 0) {
            val stillSize = chooseSize(map.getOutputSizes(ImageFormat.JPEG)) ?: previewSize
            try {
                ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 2).also {
                    it.setOnImageAvailableListener(drainReader, currentHandler)
                }
            } catch (t: Throwable) {
                preview.close()
                finish(null, "Failed to create still reader: ${t.javaClass.simpleName}: ${t.message}")
                return
            }
        } else {
            null
        }

        synchronized(lock) {
            previewReader = preview
            stillReader = still
        }

        val previewSurface = preview.surface
        val stillSurface = still?.surface
        val builder = try {
            device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).also {
                it.addTarget(previewSurface)
                it.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW)
            }
        } catch (t: Throwable) {
            finish(null, "Failed to build preview request: ${t.javaClass.simpleName}: ${t.message}")
            return
        }

        val surfaces = listOfNotNull(previewSurface, stillSurface)
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (isStoppedOrFinished()) {
                    runCatching { configured.close() }
                    finish(null, stopReason ?: "Stopped before session configured")
                    return
                }
                synchronized(lock) {
                    session = configured
                }
                val stressRunner = FlushStressRunner(
                    cmd = cmd,
                    handler = currentHandler,
                    camera = device,
                    session = configured,
                    characteristics = characteristics,
                    previewBuilder = builder,
                    repeatingTargets = listOf(previewSurface),
                    stillSurface = stillSurface,
                    repeatCallback = noopCallback,
                    onFinished = {
                        val result = lastResult
                        finish(result, if (result == null) "Flush stress ended without a result" else null)
                    },
                    listener = runnerListener
                )
                val shouldStop: Boolean
                synchronized(lock) {
                    if (finished) {
                        shouldStop = true
                    } else {
                        runner = stressRunner
                        shouldStop = stopped
                    }
                }
                if (shouldStop) {
                    stressRunner.stop(stopReason ?: "Stopped before start")
                } else {
                    listener.onStatus("${cmd.tag}: running ${cmd.cycles} cycles · ${cmd.describe()}")
                    stressRunner.start()
                }
            }

            override fun onConfigureFailed(failedSession: CameraCaptureSession) {
                runCatching { failedSession.close() }
                finish(null, "Offscreen preview session configuration failed")
            }
        }

        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, stateCallback, currentHandler)
        } catch (t: Throwable) {
            finish(null, "Failed to create capture session: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private val drainReader = ImageReader.OnImageAvailableListener { reader ->
        try {
            while (true) {
                val image = reader.acquireLatestImage() ?: break
                image.close()
            }
        } catch (t: Throwable) {
            Log.w(FlushStressCommand.LOG_TAG, "tag=${cmd.tag} image drain failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun chooseSize(sizes: Array<Size>?): Size? {
        if (sizes.isNullOrEmpty()) return null
        return sizes
            .filter { it.width <= 1920 && it.height <= 1080 && it.width > 0 && it.height > 0 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.filter { it.width > 0 && it.height > 0 }
                .minByOrNull { it.width.toLong() * it.height.toLong() }
    }

    private fun isStoppedOrFinished(): Boolean = synchronized(lock) { stopped || finished }

    private fun finish(result: FlushStressResult?, error: String?) {
        synchronized(lock) {
            if (finished) return
            finished = true
            stopped = true
        }
        cleanup()
        try {
            listener.onFinished(result, error)
        } catch (t: Throwable) {
            Log.w(FlushStressCommand.LOG_TAG, "tag=${cmd.tag} host finish listener failed: ${t.message}")
        }
    }

    private fun cleanup() {
        val activeSession: CameraCaptureSession?
        val activeCamera: CameraDevice?
        val preview: ImageReader?
        val still: ImageReader?
        val worker: HandlerThread?
        synchronized(lock) {
            activeSession = session
            activeCamera = camera
            preview = previewReader
            still = stillReader
            worker = thread
            session = null
            camera = null
            previewReader = null
            stillReader = null
            runner = null
            handler = null
            thread = null
        }
        runCatching { activeSession?.close() }
        runCatching { activeCamera?.close() }
        runCatching { preview?.close() }
        runCatching { still?.close() }
        worker?.quitSafely()
    }
}
