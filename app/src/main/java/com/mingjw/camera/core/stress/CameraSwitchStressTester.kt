package com.mingjw.camera.core.stress

import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Controller for automated open/close and cross-camera switching stress tests.
 * Runs on a dedicated background thread, safely handling device callbacks, timeouts,
 * and cycle counting.
 */
class CameraSwitchStressTester(
    private val cameraManager: CameraManager,
    private val listener: Listener
) {
    companion object {
        const val TAG = "CameraSwitchStress"
        const val OPEN_TIMEOUT_MS = 2500L
        const val STREAM_HOLD_MS = 300L
    }

    enum class Mode {
        SINGLE_CYCLE, // Repeatedly open and close camera A
        DUAL_SWITCH   // Alternately switch between camera A and camera B
    }

    data class Config(
        val mode: Mode = Mode.SINGLE_CYCLE,
        val cameraA: String = "0",
        val cameraB: String = "1",
        val delayMs: Long = 500L,
        val totalCycles: Int = 50, // 0 = continuous
        val syncSwitch: Boolean = true
    )

    interface Listener {
        fun onCycleStart(cycle: Int, total: Int, targetCameraId: String)
        fun onCycleSuccess(cycle: Int, total: Int, targetCameraId: String, openElapsedMs: Long)
        fun onCycleFailed(cycle: Int, total: Int, targetCameraId: String, errorMsg: String)
        fun onCycleFailed(cycle: Int, total: Int, targetCameraId: String, errorMsg: String, openElapsedMs: Long) {
            onCycleFailed(cycle, total, targetCameraId, errorMsg)
        }
        fun onComplete(totalCycles: Int, passed: Int, failed: Int)
    }

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val running = AtomicBoolean(false)

    val isRunning: Boolean get() = running.get()

    fun start(config: Config) {
        if (!running.compareAndSet(false, true)) return

        val thread = HandlerThread("SwitchStressWorker").apply { start() }
        workerThread = thread
        val handler = Handler(thread.looper)
        workerHandler = handler

        handler.post { runStressLoop(config) }
    }

    fun stop() {
        if (running.compareAndSet(true, false)) {
            workerHandler?.removeCallbacksAndMessages(null)
            workerThread?.quitSafely()
            workerThread = null
            workerHandler = null
        }
    }

    private fun runStressLoop(config: Config) {
        var cycle = 0
        var completedCycles = 0
        var passed = 0
        var failed = 0
        var activeCameraDevice: CameraDevice? = null

        try {
            while (running.get()) {
                cycle++
                if (config.totalCycles > 0 && cycle > config.totalCycles) break

                val targetCameraId = if (config.mode == Mode.DUAL_SWITCH) {
                    if (cycle % 2 == 1) config.cameraA else config.cameraB
                } else {
                    config.cameraA
                }

                listener.onCycleStart(cycle, config.totalCycles, targetCameraId)
                Log.i(TAG, "Cycle $cycle/${if (config.totalCycles > 0) config.totalCycles else "∞"}: Opening Camera $targetCameraId")

                val startTime = SystemClock.uptimeMillis()
                var openSuccess = false
                var openFailed = false
                var failureReason = ""
                var currentOpenedDevice: CameraDevice? = null
                val openLock = Object()

                val stateCallback = object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(openLock) {
                            openSuccess = true
                            currentOpenedDevice = camera
                            openLock.notifyAll()
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        synchronized(openLock) {
                            openFailed = true
                            failureReason = "Camera disconnected"
                            camera.close()
                            openLock.notifyAll()
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        synchronized(openLock) {
                            openFailed = true
                            failureReason = "Camera error code: $error"
                            camera.close()
                            openLock.notifyAll()
                        }
                    }
                }

                try {
                    // Close previous camera before or concurrently based on syncSwitch
                    if (config.syncSwitch && activeCameraDevice != null) {
                        activeCameraDevice?.close()
                        activeCameraDevice = null
                    }

                    cameraManager.openCamera(targetCameraId, stateCallback, workerHandler)

                    synchronized(openLock) {
                        val waitStart = SystemClock.uptimeMillis()
                        while (!openSuccess && !openFailed && running.get()) {
                            val elapsed = SystemClock.uptimeMillis() - waitStart
                            val remaining = OPEN_TIMEOUT_MS - elapsed
                            if (remaining <= 0) break
                            openLock.wait(remaining)
                        }
                    }
                } catch (e: SecurityException) {
                    openFailed = true
                    failureReason = "SecurityException: ${e.message}"
                } catch (e: Exception) {
                    openFailed = true
                    failureReason = "Exception: ${e.message}"
                }

                val elapsedMs = SystemClock.uptimeMillis() - startTime

                if (openSuccess && currentOpenedDevice != null) {
                    completedCycles++
                    passed++
                    activeCameraDevice = currentOpenedDevice
                    listener.onCycleSuccess(cycle, config.totalCycles, targetCameraId, elapsedMs)
                    Log.i(TAG, "Cycle $cycle: Camera $targetCameraId open SUCCESS in ${elapsedMs}ms")

                    // Hold open briefly to let HAL pipelines initialize
                    SystemClock.sleep(STREAM_HOLD_MS)

                    // Close if single cycle or sync mode
                    if (config.mode == Mode.SINGLE_CYCLE || config.syncSwitch) {
                        activeCameraDevice?.close()
                        activeCameraDevice = null
                    }
                } else {
                    completedCycles++
                    failed++
                    val reason = if (failureReason.isNotEmpty()) failureReason else "Timeout after ${OPEN_TIMEOUT_MS}ms"
                    listener.onCycleFailed(cycle, config.totalCycles, targetCameraId, reason, elapsedMs)
                    Log.e(TAG, "Cycle $cycle: Camera $targetCameraId open FAILED: $reason")
                    activeCameraDevice?.close()
                    activeCameraDevice = null
                }

                if (running.get() && config.delayMs > 0) {
                    SystemClock.sleep(config.delayMs)
                }
            }
        } finally {
            activeCameraDevice?.close()
            running.set(false)
            listener.onComplete(completedCycles, passed, failed)
            workerThread?.quitSafely()
            workerThread = null
            workerHandler = null
        }
    }
}
