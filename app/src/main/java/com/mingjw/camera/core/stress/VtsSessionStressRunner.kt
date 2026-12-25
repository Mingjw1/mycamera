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
import android.os.SystemClock
import android.util.Log
import android.util.Size
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Standalone VTS-style rapid session stress runner used by StressLabActivity.
 * Opens one CameraDevice and repeatedly creates a single-stream preview session, sends a repeating
 * request, measures onConfigured, closes the session and measures onClosed.
 */
class VtsSessionStressRunner(
    private val cameraManager: CameraManager,
    private val cameraId: String,
    private val callback: Callback
) {
    data class Config(
        val totalCycles: Int = 20,
        val formatOverride: Int? = null,
        val delayBetweenCyclesMs: Long = 60L,
        val timeoutMs: Long = 2500L
    )

    data class CycleResult(
        val cycle: Int,
        val format: Int,
        val formatName: String,
        val width: Int,
        val height: Int,
        val createElapsedMs: Long,
        val destroyElapsedMs: Long,
        val success: Boolean,
        val errorMsg: String? = null
    ) {
        val totalElapsedMs: Long get() = createElapsedMs + destroyElapsedMs
    }

    data class Result(
        val cameraId: String,
        val config: Config,
        val cycles: List<CycleResult>,
        val aborted: Boolean,
        val abortReason: String?,
        val setupError: String?
    )

    interface Callback {
        fun onStatus(message: String)
        fun onCycle(cycle: CycleResult)
        fun onFinished(result: Result)
    }

    private data class Target(val format: Int, val size: Size)

    private class SessionSlot {
        val configuredLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        @Volatile var session: CameraCaptureSession? = null
        @Volatile var configured = false
        @Volatile var failed = false
        @Volatile var cancelled = false
    }

    private val running = AtomicBoolean(false)
    private val abortReason = AtomicReference<String?>(null)
    private var workerThread: HandlerThread? = null
    private var controlThread: Thread? = null

    private val drainReader = ImageReader.OnImageAvailableListener { reader ->
        try {
            while (true) {
                val image = reader.acquireLatestImage() ?: break
                image.close()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "drainReader failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private val noopCaptureCallback = object : CameraCaptureSession.CaptureCallback() {}

    val isRunning: Boolean get() = running.get()

    fun start(config: Config) {
        if (!running.compareAndSet(false, true)) return
        abortReason.set(null)
        val worker = HandlerThread("VtsStressWorker").apply { start() }
        val handler = Handler(worker.looper)
        workerThread = worker
        val control = Thread({ run(config, handler) }, "VtsStressControl").apply { isDaemon = true }
        controlThread = control
        control.start()
    }

    fun stop(reason: String = "Manually stopped") {
        abortReason.compareAndSet(null, reason)
        running.set(false)
        controlThread?.interrupt()
    }

    @SuppressLint("MissingPermission")
    private fun run(config: Config, handler: Handler) {
        val cycleResults = mutableListOf<CycleResult>()
        var setupError: String? = null
        var aborted = false
        var camera: CameraDevice? = null

        try {
            notifyStatus("Opening camera $cameraId for VTS session stress...")
            camera = openCamera(handler, config.timeoutMs)
            if (camera == null) {
                setupError = "Timed out or failed opening camera $cameraId"
                return
            }

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                setupError = "No StreamConfigurationMap for camera $cameraId"
                return
            }
            val targets = buildTargets(config, map)
            if (targets.isEmpty()) {
                setupError = "No supported output sizes for requested VTS format(s) on camera $cameraId"
                return
            }
            val total = config.totalCycles.coerceAtLeast(1)
            notifyStatus("Running $total session create/destroy cycles on camera $cameraId...")

            for (i in 1..total) {
                if (!running.get() || Thread.currentThread().isInterrupted) {
                    aborted = true
                    break
                }
                val target = targets[(i - 1) % targets.size]
                val cycle = runCycle(i, camera, target, config, handler)
                cycleResults.add(cycle)
                notifyCycle(cycle)
                notifyStatus(
                    "Cycle $i/$total · ${cycle.formatName} ${cycle.width}x${cycle.height} · " +
                        "create ${cycle.createElapsedMs}ms · destroy ${cycle.destroyElapsedMs}ms · " +
                        if (cycle.success) "PASS" else "FAIL"
                )
                if (!running.get() || Thread.currentThread().isInterrupted) {
                    aborted = true
                    break
                }
                if (config.delayBetweenCyclesMs > 0 && i < total) {
                    try {
                        Thread.sleep(config.delayBetweenCyclesMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        aborted = true
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            aborted = true
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            setupError = "${t.javaClass.simpleName}: ${t.message ?: "VTS session stress failed"}"
            Log.e(TAG, "VTS session stress failed", t)
        } finally {
            runCatching { camera?.close() }
            running.set(false)
            val reason = abortReason.get()
            aborted = aborted || reason != null
            workerThread?.quitSafely()
            workerThread = null
            controlThread = null
            val result = Result(
                cameraId = cameraId,
                config = config,
                cycles = cycleResults.toList(),
                aborted = aborted,
                abortReason = reason,
                setupError = setupError
            )
            try {
                callback.onFinished(result)
            } catch (t: Throwable) {
                Log.w(TAG, "callback.onFinished failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(handler: Handler, timeoutMs: Long): CameraDevice? {
        val latch = CountDownLatch(1)
        val opened = AtomicReference<CameraDevice?>(null)
        val timedOut = AtomicBoolean(false)
        val stateCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (timedOut.get()) {
                    runCatching { camera.close() }
                } else {
                    opened.set(camera)
                }
                latch.countDown()
            }

            override fun onDisconnected(camera: CameraDevice) {
                runCatching { camera.close() }
                latch.countDown()
            }

            override fun onError(camera: CameraDevice, error: Int) {
                runCatching { camera.close() }
                latch.countDown()
            }
        }
        cameraManager.openCamera(cameraId, stateCallback, handler)
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                timedOut.set(true)
                runCatching { opened.get()?.close() }
                return null
            }
        } catch (e: InterruptedException) {
            timedOut.set(true)
            runCatching { opened.get()?.close() }
            throw e
        }
        return opened.get()
    }

    private fun runCycle(
        cycle: Int,
        camera: CameraDevice,
        target: Target,
        config: Config,
        handler: Handler
    ): CycleResult {
        val formatName = formatName(target.format)
        var reader: ImageReader? = null
        var createMs = 0L
        var destroyMs = 0L
        val slot = SessionSlot()

        try {
            reader = ImageReader.newInstance(target.size.width, target.size.height, target.format, 2).also {
                it.setOnImageAvailableListener(drainReader, handler)
            }
            val surface = reader.surface
            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    slot.session = session
                    if (slot.cancelled) {
                        runCatching { session.close() }
                        slot.closedLatch.countDown()
                    } else {
                        slot.configured = true
                    }
                    slot.configuredLatch.countDown()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    slot.failed = true
                    slot.configuredLatch.countDown()
                    slot.closedLatch.countDown()
                }

                override fun onClosed(session: CameraCaptureSession) {
                    slot.closedLatch.countDown()
                }
            }

            val createStart = SystemClock.uptimeMillis()
            @Suppress("DEPRECATION")
            camera.createCaptureSession(listOf(surface), stateCallback, handler)
            val configured = slot.configuredLatch.await(config.timeoutMs, TimeUnit.MILLISECONDS)
            createMs = (SystemClock.uptimeMillis() - createStart).coerceAtLeast(0L)

            if (!configured || !slot.configured || slot.session == null) {
                slot.cancelled = true
                val error = when {
                    slot.failed -> "onConfigureFailed"
                    !configured -> "Timeout waiting ${config.timeoutMs}ms for onConfigured"
                    else -> "Session was not configured"
                }
                slot.session?.let {
                    runCatching { it.close() }
                    runCatching { slot.closedLatch.await(500, TimeUnit.MILLISECONDS) }
                }
                return CycleResult(
                    cycle, target.format, formatName, target.size.width, target.size.height,
                    createMs, 0L, false, error
                )
            }

            val session = slot.session!!
            try {
                val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                builder.addTarget(surface)
                builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW)
                session.setRepeatingRequest(builder.build(), noopCaptureCallback, handler)
            } catch (t: Throwable) {
                val error = "setRepeatingRequest ${t.javaClass.simpleName}: ${t.message}"
                val closeStart = SystemClock.uptimeMillis()
                runCatching { session.close() }
                runCatching { slot.closedLatch.await(500, TimeUnit.MILLISECONDS) }
                destroyMs = (SystemClock.uptimeMillis() - closeStart).coerceAtLeast(0L)
                return CycleResult(
                    cycle, target.format, formatName, target.size.width, target.size.height,
                    createMs, destroyMs, false, error
                )
            }

            val destroyStart = SystemClock.uptimeMillis()
            session.close()
            val closed = slot.closedLatch.await(config.timeoutMs, TimeUnit.MILLISECONDS)
            destroyMs = (SystemClock.uptimeMillis() - destroyStart).coerceAtLeast(0L)
            return CycleResult(
                cycle = cycle,
                format = target.format,
                formatName = formatName,
                width = target.size.width,
                height = target.size.height,
                createElapsedMs = createMs,
                destroyElapsedMs = destroyMs,
                success = closed,
                errorMsg = if (closed) null else "onClosed timeout after ${config.timeoutMs}ms"
            )
        } catch (_: InterruptedException) {
            slot.cancelled = true
            val reason = abortReason.get() ?: "Interrupted"
            slot.session?.let { active ->
                val closeStart = SystemClock.uptimeMillis()
                runCatching { active.close() }
                runCatching { slot.closedLatch.await(300, TimeUnit.MILLISECONDS) }
                destroyMs = (SystemClock.uptimeMillis() - closeStart).coerceAtLeast(0L)
            }
            Thread.currentThread().interrupt()
            return CycleResult(
                cycle, target.format, formatName, target.size.width, target.size.height,
                createMs, destroyMs, false, "ABORTED: $reason"
            )
        } catch (t: Throwable) {
            slot.cancelled = true
            val error = "${t.javaClass.simpleName}: ${t.message ?: "session cycle failed"}"
            slot.session?.let { active ->
                val closeStart = SystemClock.uptimeMillis()
                runCatching { active.close() }
                runCatching { slot.closedLatch.await(300, TimeUnit.MILLISECONDS) }
                destroyMs = (SystemClock.uptimeMillis() - closeStart).coerceAtLeast(0L)
            }
            return CycleResult(
                cycle, target.format, formatName, target.size.width, target.size.height,
                createMs, destroyMs, false, error
            )
        } finally {
            runCatching { reader?.close() }
        }
    }

    private fun buildTargets(config: Config, map: android.hardware.camera2.params.StreamConfigurationMap): List<Target> {
        val formats = if (config.formatOverride != null) {
            listOf(config.formatOverride)
        } else if (cameraId == "5") {
            listOf(ImageFormat.YUV_420_888, 0x36)
        } else {
            listOf(ImageFormat.RAW_SENSOR, ImageFormat.YUV_420_888)
        }
        val targets = mutableListOf<Target>()
        for (format in formats) {
            val sizes = try {
                map.getOutputSizes(format)?.filter { it.width > 0 && it.height > 0 }
                    ?.sortedByDescending { it.width.toLong() * it.height.toLong() }
                    .orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            if (sizes.isEmpty()) {
                Log.w(TAG, "No output sizes for format ${formatName(format)} on camera $cameraId")
                continue
            }
            val picked = if (sizes.size > 3) {
                listOf(sizes.first(), sizes[sizes.size / 2], sizes.last())
            } else {
                sizes
            }
            picked.forEach { targets.add(Target(format, it)) }
        }
        return targets
    }

    private fun formatName(format: Int): String = when (format) {
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        0x36 -> "YCBCR_P010"
        ImageFormat.JPEG_R -> "JPEG_R"
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.PRIVATE -> "PRIVATE"
        else -> "FORMAT_0x${Integer.toHexString(format)}"
    }

    private fun notifyStatus(message: String) {
        try {
            callback.onStatus(message)
        } catch (t: Throwable) {
            Log.w(TAG, "callback.onStatus failed: ${t.message}")
        }
    }

    private fun notifyCycle(cycle: CycleResult) {
        try {
            callback.onCycle(cycle)
        } catch (t: Throwable) {
            Log.w(TAG, "callback.onCycle failed: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "VtsSessionStressRunner"
    }
}
