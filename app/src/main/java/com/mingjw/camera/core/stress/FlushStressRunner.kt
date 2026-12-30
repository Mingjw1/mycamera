package com.mingjw.camera.core.stress

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlin.random.Random

/** One finalized flush stress cycle, reported as soon as its abort/restart result is known. */
data class FlushStressCycleResult(
    val cycle: Int,
    val elapsedMs: Long,
    val abortElapsedMs: Long,
    val success: Boolean,
    val errorMsg: String? = null
)

/** Final outcome of a [FlushStressRunner] run. */
data class FlushStressResult(
    val outcome: String,
    val aborted: Boolean,
    val cycles: List<FlushStressCycleResult>,
    val abortAvgMs: Long,
    val abortMaxMs: Long,
    val frames: Long,
    val repeatLost: Long,
    val evCycles: Int,
    val evNoSkipCycles: Int,
    val stillSent: Int,
    val stillCompleted: Int,
    val stillFailed: Int,
    val failedFlushed: Long,
    val failedError: Long,
    val stallCycles: Int,
    val cameraError: String
)

interface FlushStressListener {
    fun onCycle(cycle: FlushStressCycleResult) {}
    fun onProgress(cycle: Int, total: Int, frames: Long, repeatLost: Long, abortElapsedMs: Long) {}
    fun onFinished(result: FlushStressResult) {}
}

/**
 * Runs a [FlushStressCommand] on the open session, on the camera thread ([handler]): every cycle ends with
 * abortCaptures() (the HAL flush) and the repeating request sent again right away, so requests and results
 * keep flowing through the HAL while it flushes.
 *
 * The repeating request is [previewBuilder] with CONTROL_CAPTURE_INTENT PREVIEW (the HAL applies the EV
 * sequence on preview-intent requests only); the intent is restored when the run ends. Results of the
 * repeating request are still passed to [repeatCallback] (FPS, 3A UI).
 *
 * Every cycle waits for the repeating request to deliver a result after the previous abort (see
 * [awaitingRestart]), so each abortCaptures() reaches the HAL as a flush.
 *
 * "FlushStress" log lines: start, every EV cycle, every 100th cycle, stalls, and one summary
 * ("done" or "ABORTED") that flush_stress_test.sh waits for.
 */
class FlushStressRunner(
    private val cmd: FlushStressCommand,
    private val handler: Handler,
    private val camera: CameraDevice,
    private val session: CameraCaptureSession,
    private val characteristics: CameraCharacteristics,
    private val previewBuilder: CaptureRequest.Builder,
    private val repeatingTargets: List<Surface>,
    private val stillSurface: Surface?,
    private val repeatCallback: CameraCaptureSession.CaptureCallback,
    private val onFinished: () -> Unit,
    private val listener: FlushStressListener? = null
) {
    private companion object {
        val EV_FRAME_NUMBER: String = String(java.util.Base64.getDecoder().decode("Y29tLmxlbm92by5tb3RvLnBvc3Rwcm9jLmV2X2ZyYW1lX251bWJlcg=="))
        val EV_INFO_LIST: String = String(java.util.Base64.getDecoder().decode("Y29tLmxlbm92by5tb3RvLnBvc3Rwcm9jLmV2X2luZm9fbGlzdA=="))
        /** No repeating result for this long after an abort: the preview stalled. */
        const val STALL_MS = 2000L
        /** Results of the last cycle (stills, flushed requests) still arriving after the last abort. */
        const val SUMMARY_DELAY_MS = 1000L
        const val PROGRESS_EVERY = 100
    }

    private val tag = FlushStressCommand.LOG_TAG
    private val random = Random(SystemClock.uptimeMillis())
    private val evFrameNumberKey = CaptureRequest.Key(EV_FRAME_NUMBER, Byte::class.javaPrimitiveType!!)
    private val evInfoListKey = CaptureRequest.Key(EV_INFO_LIST, IntArray::class.java)
    private val originalIntent = previewBuilder.get(CaptureRequest.CONTROL_CAPTURE_INTENT)

    @Volatile private var stopped = false
    @Volatile private var finished = false
    /**
     * abortCaptures() is asynchronous: an abort issued while the previous one is still running is dropped
     * ("Session is already aborting"). After an abort the next cycle waits for the first result of the
     * repeating request sent again, which comes only once the abort is over.
     */
    private var awaitingRestart = false
    /** Tag of the repeating request sent after the latest abort; results of older requests do not count. */
    private var restartToken = 0

    // Counters, touched on the camera thread only.
    private var cycle = 0
    private var frames = 0L
    private var repeatLost = 0L
    private var lostAtCycleStart = 0L
    private var failedFlushed = 0L
    private var failedError = 0L
    private var abortCount = 0
    private var abortTotalMs = 0L
    private var abortMaxMs = 0L
    private var evCycles = 0
    private var evNoSkipCycles = 0
    private var stallCycles = 0
    private var stillSent = 0
    private var stillCompleted = 0
    private var stillFailed = 0
    private val cycleResults = mutableListOf<FlushStressCycleResult>()
    private var cycleStartedAt = 0L
    private var currentAbortElapsedMs = 0L
    private var currentCycleFinalized = true

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            frames++
            repeatCallback.onCaptureCompleted(session, request, result)
            if (awaitingRestart && request.tag == restartToken) {
                awaitingRestart = false
                finalizeCurrentCycle(success = true, error = null)
                nextCycle()
            }
        }
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (failure.reason == CaptureFailure.REASON_FLUSHED) failedFlushed++ else failedError++
        }
        override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            if (target in repeatingTargets) {
                repeatLost++
            }
        }
    }

    private val stillCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            stillCompleted++
        }
        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            stillFailed++
        }
    }

    fun start() {
        handler.post {
            if (stopped) return@post
            Log.i(tag, "tag=${cmd.tag} start camera=${camera.id} ${cmd.describe()} " +
                "expected_skips_per_ev=${cmd.expectedSkipsPerSequence()} still=${stillSurface != null}")
            if (cmd.evList.isNotEmpty()) {
                val keys = characteristics.availableCaptureRequestKeys.map { it.name }
                if (EV_FRAME_NUMBER !in keys || EV_INFO_LIST !in keys) {
                    Log.w(tag, "tag=${cmd.tag} EV vendor keys not listed by the camera, set anyway")
                }
            }
            if (cmd.captureEvery > 0 && stillSurface == null) {
                Log.w(tag, "tag=${cmd.tag} capture_every set but no still stream: no stills")
            }
            previewBuilder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW)
            if (setRepeating()) {
                runCycle()
            }
        }
    }

    /** Ends the run (camera error, camera closed, stop broadcast); safe from any thread. */
    fun stop(reason: String) {
        if (finished) return
        stopped = true
        handler.post { finish("ABORTED $reason") }
    }

    private fun runCycle() {
        if (stopped) {
            return
        }
        cycle++
        cycleStartedAt = SystemClock.uptimeMillis()
        currentAbortElapsedMs = 0L
        currentCycleFinalized = false
        lostAtCycleStart = repeatLost
        try {
            if (cmd.capturesStill(cycle) && stillSurface != null) {
                submitStill(stillSurface)
            }
            if (cmd.injectsEv(cycle)) {
                submitEvSequence()
            }
        } catch (e: Exception) {
            finish("ABORTED ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        handler.postDelayed({ abortAndRestart() }, cmd.nextDelayMs(random))
    }

    private fun abortAndRestart() {
        if (stopped) {
            return
        }
        val lost = repeatLost - lostAtCycleStart
        if (cmd.injectsEv(cycle)) {
            evCycles++
            if (lost == 0L) {
                evNoSkipCycles++
            }
            Log.i(tag, "tag=${cmd.tag} cycle=$cycle ev skipped=$lost expected=${cmd.expectedSkipsPerSequence()}")
        }
        try {
            val start = SystemClock.uptimeMillis()
            session.abortCaptures()
            val elapsed = SystemClock.uptimeMillis() - start
            currentAbortElapsedMs = elapsed
            abortCount++
            abortTotalMs += elapsed
            abortMaxMs = maxOf(abortMaxMs, elapsed)
            restartToken++
            if (!setRepeating()) {
                return
            }
        } catch (e: Exception) {
            finish("ABORTED ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        if (cycle % PROGRESS_EVERY == 0) {
            Log.i(tag, "tag=${cmd.tag} progress cycle=$cycle/${cmd.cycles} frames=$frames repeat_lost=$repeatLost")
        }
        try {
            listener?.onProgress(cycle, cmd.cycles, frames, repeatLost, currentAbortElapsedMs)
        } catch (t: Throwable) {
            Log.w(tag, "tag=${cmd.tag} progress listener failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        if (cycle >= cmd.cycles) {
            finalizeCurrentCycle(success = true, error = null)
            stopped = true
            handler.postDelayed({ finish("done") }, SUMMARY_DELAY_MS)
            return
        }
        awaitingRestart = true
        val token = restartToken
        handler.postDelayed({
            if (awaitingRestart && token == restartToken) {
                awaitingRestart = false
                stallCycles++
                Log.w(tag, "tag=${cmd.tag} cycle=$cycle stall: no repeating result ${STALL_MS}ms after the abort")
                finalizeCurrentCycle(success = false, error = "No repeating result ${STALL_MS}ms after abort")
                nextCycle()
            }
        }, STALL_MS)
    }

    private fun nextCycle() {
        handler.post { runCycle() }
    }

    private fun setRepeating(): Boolean = try {
        previewBuilder.setTag(restartToken)
        session.setRepeatingRequest(previewBuilder.build(), callback, handler)
        true
    } catch (e: Exception) {
        finish("ABORTED setRepeatingRequest ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    /**
     * One preview-intent request carrying the EV list on the repeating targets: the HAL takes the first
     * non-zero EV for this request and the next ones for the following repeating requests.
     */
    private fun submitEvSequence() {
        previewBuilder.set(evFrameNumberKey, cmd.evList.size.toByte())
        previewBuilder.set(evInfoListKey, cmd.evInfoList())
        try {
            session.capture(previewBuilder.build(), callback, handler)
        } finally {
            previewBuilder.set(evFrameNumberKey, null)
            previewBuilder.set(evInfoListKey, null)
        }
    }

    /** A still on [surface], with the session keys of the preview (no reconfiguration). */
    private fun submitStill(surface: Surface) {
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        builder.addTarget(surface)
        characteristics.availableSessionKeys?.forEach { key -> copyKey(previewBuilder, builder, key) }
        session.capture(builder.build(), stillCallback, handler)
        stillSent++
    }

    private fun <T> copyKey(from: CaptureRequest.Builder, to: CaptureRequest.Builder, key: CaptureRequest.Key<T>) {
        to.set(key, from.get(key))
    }

    private fun finalizeCurrentCycle(success: Boolean, error: String?) {
        if (currentCycleFinalized || cycle <= 0) return
        currentCycleFinalized = true
        val record = FlushStressCycleResult(
            cycle = cycle,
            elapsedMs = (SystemClock.uptimeMillis() - cycleStartedAt).coerceAtLeast(0L),
            abortElapsedMs = currentAbortElapsedMs,
            success = success,
            errorMsg = error
        )
        cycleResults.add(record)
        try {
            listener?.onCycle(record)
        } catch (t: Throwable) {
            Log.w(tag, "tag=${cmd.tag} cycle listener failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun finish(outcome: String) {
        if (finished) {
            return
        }
        finished = true
        stopped = true
        if (!currentCycleFinalized) {
            finalizeCurrentCycle(success = false, error = outcome)
        }
        previewBuilder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, originalIntent)
        previewBuilder.setTag(null)
        try {
            session.setRepeatingRequest(previewBuilder.build(), repeatCallback, handler)
        } catch (e: Exception) {
            Log.w(tag, "tag=${cmd.tag} failed to restore repeating request: ${e.javaClass.simpleName}: ${e.message}")
        }
        val abortAvg = if (abortCount > 0) abortTotalMs / abortCount else 0
        val cameraError = outcome.substringAfter("camera_error=", "0").substringBefore(' ')
        Log.i(tag, "tag=${cmd.tag} $outcome cycles=$cycle/${cmd.cycles} abort_ms=$abortAvg/$abortMaxMs " +
            "frames=$frames repeat_lost=$repeatLost ev_cycles=$evCycles ev_no_skip_cycles=$evNoSkipCycles " +
            "still=$stillSent/$stillCompleted/$stillFailed failed_flushed=$failedFlushed failed_error=$failedError " +
            "stall_cycles=$stallCycles camera_error=$cameraError")
        val result = FlushStressResult(
            outcome = outcome,
            aborted = outcome != "done",
            cycles = cycleResults.toList(),
            abortAvgMs = abortAvg,
            abortMaxMs = abortMaxMs,
            frames = frames,
            repeatLost = repeatLost,
            evCycles = evCycles,
            evNoSkipCycles = evNoSkipCycles,
            stillSent = stillSent,
            stillCompleted = stillCompleted,
            stillFailed = stillFailed,
            failedFlushed = failedFlushed,
            failedError = failedError,
            stallCycles = stallCycles,
            cameraError = cameraError
        )
        try {
            listener?.onFinished(result)
        } catch (t: Throwable) {
            Log.w(tag, "tag=${cmd.tag} finish listener failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        onFinished()
    }
}
