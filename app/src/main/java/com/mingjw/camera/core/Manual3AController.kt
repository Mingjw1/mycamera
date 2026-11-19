package com.mingjw.camera.core

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Rational

/**
 * Touch AF/AE, exposure compensation and AE/AWB/AF lock on the repeating request of [CameraEngine].
 * Every new session [attach]es its builder and starts from the template's own 3A (no regions,
 * EV 0, unlocked); [onChanged] fires then and on every change (any thread).
 */
class Manual3AController(
    /** Re-sends the repeating request. */
    private val repeat: () -> Unit,
    /** One request on the session (AF trigger), results go through the preview callback. */
    private val captureOnce: (CaptureRequest) -> Unit
) {
    private companion object {
        const val TAG = "Manual3A"
        const val PENDING_LOCK_TIMEOUT_MS = 2000L
    }

    private var builder: CaptureRequest.Builder? = null
    private var defaultAfMode = CaptureRequest.CONTROL_AF_MODE_OFF
    private var defaultAfRegions: Array<MeteringRectangle>? = null
    private var defaultAeRegions: Array<MeteringRectangle>? = null
    private var afModes = IntArray(0)
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var aeLockAvailable = false
    private var awbLockAvailable = false

    var evRange: Range<Int> = Range(0, 0)
        private set
    var evStep: Rational = Rational(1, 1)
        private set
    var evIndex = 0
        private set
    var locked = false
        private set
    /** Touch metering box, null = template (whole-frame) metering. */
    var touchRegion: MeteringRectangle? = null
        private set

    /** Long-press: lock once the touch AF/AE settles (or after a timeout). */
    @Volatile private var pendingLockSince = 0L
    /** The result of this touch's AF trigger (or AE region) was seen: earlier results are stale. */
    @Volatile private var pendingLockArmed = false

    var onChanged: (() -> Unit)? = null

    val evValue: Float get() = evIndex * evStep.toFloat()
    private val canTouchAf get() = maxAfRegions > 0 && afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)
    private val hasAf get() = defaultAfMode != CaptureRequest.CONTROL_AF_MODE_OFF

    fun attach(builder: CaptureRequest.Builder, characteristics: CameraCharacteristics) {
        this.builder = builder
        defaultAfMode = builder.get(CaptureRequest.CONTROL_AF_MODE) ?: CaptureRequest.CONTROL_AF_MODE_OFF
        defaultAfRegions = builder.get(CaptureRequest.CONTROL_AF_REGIONS)
        defaultAeRegions = builder.get(CaptureRequest.CONTROL_AE_REGIONS)
        afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        aeLockAvailable = characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        awbLockAvailable = characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
        evRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        evStep = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 1)
        evIndex = builder.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
        locked = false
        touchRegion = null
        pendingLockSince = 0L
        Log.d(TAG, "attach afMode=$defaultAfMode afModes=${afModes.toList()} maxAf=$maxAfRegions maxAe=$maxAeRegions " +
            "aeLock=$aeLockAvailable awbLock=$awbLockAvailable ev=$evRange step=$evStep")
        onChanged?.invoke()
    }

    fun detach() {
        builder = null
        pendingLockSince = 0L
    }

    /**
     * Touch AF + AE metering on [region]: AF switches to AUTO and scans once (then holds focus),
     * AE meters on the box. Clears an active lock; with [lockWhenSettled] locks again once settled.
     */
    fun touch(region: MeteringRectangle, lockWhenSettled: Boolean) {
        val b = builder ?: return
        touchRegion = region
        if (locked) applyLock(b, false)
        locked = false
        if (maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        if (canTouchAf) {
            b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            trigger(b, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            trigger(b, CaptureRequest.CONTROL_AF_TRIGGER_START)
        }
        repeat()
        pendingLockArmed = false
        pendingLockSince = if (lockWhenSettled) SystemClock.uptimeMillis() else 0L
        Log.i(TAG, "touch $region afTouch=$canTouchAf aeRegion=${maxAeRegions > 0} lockWhenSettled=$lockWhenSettled")
        onChanged?.invoke()
    }

    fun setExposureCompensation(index: Int) {
        val b = builder ?: return
        evIndex = index.coerceIn(evRange.lower, evRange.upper)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex)
        repeat()
        Log.i(TAG, "ev index=$evIndex (${evValue}EV)")
        onChanged?.invoke()
    }

    /** AE + AWB lock (where available) and AF lock: a trigger in continuous AF; touch AF already holds focus. */
    fun setLocked(lock: Boolean) {
        val b = builder ?: return
        pendingLockSince = 0L
        if (locked == lock) return
        locked = lock
        applyLock(b, lock)
        repeat()
        Log.i(TAG, "3A ${if (lock) "locked" else "unlocked"}")
        onChanged?.invoke()
    }

    private fun applyLock(b: CaptureRequest.Builder, lock: Boolean) {
        if (aeLockAvailable) b.set(CaptureRequest.CONTROL_AE_LOCK, lock)
        if (awbLockAvailable) b.set(CaptureRequest.CONTROL_AWB_LOCK, lock)
        if (!hasAf) return
        val afMode = b.get(CaptureRequest.CONTROL_AF_MODE)
        if (lock) {
            if (afMode != CaptureRequest.CONTROL_AF_MODE_AUTO) trigger(b, CaptureRequest.CONTROL_AF_TRIGGER_START)
        } else {
            // Unlock resumes continuous AF (on the touch box, if any).
            trigger(b, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            b.set(CaptureRequest.CONTROL_AF_MODE, defaultAfMode)
        }
    }

    /** Back to the template's 3A: whole-frame metering, EV 0, unlocked, continuous AF. */
    fun reset() {
        val b = builder ?: return
        pendingLockSince = 0L
        touchRegion = null
        locked = false
        evIndex = 0
        if (aeLockAvailable) b.set(CaptureRequest.CONTROL_AE_LOCK, false)
        if (awbLockAvailable) b.set(CaptureRequest.CONTROL_AWB_LOCK, false)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0)
        if (maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, defaultAeRegions ?: arrayOf(ZERO_REGION))
        if (maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, defaultAfRegions ?: arrayOf(ZERO_REGION))
        if (hasAf) {
            trigger(b, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            b.set(CaptureRequest.CONTROL_AF_MODE, defaultAfMode)
        }
        repeat()
        Log.i(TAG, "reset to auto 3A")
        onChanged?.invoke()
    }

    /** Preview result (camera thread): completes a long-press lock once AF and AE settled. */
    fun onResult(result: CaptureResult) {
        val since = pendingLockSince
        if (since == 0L) return
        if (!pendingLockArmed) {
            // Results still in flight from before the touch report the previous AF scan as locked.
            val request = result.request
            pendingLockArmed = if (canTouchAf) {
                request.get(CaptureRequest.CONTROL_AF_TRIGGER) == CaptureRequest.CONTROL_AF_TRIGGER_START &&
                    request.get(CaptureRequest.CONTROL_AF_REGIONS)?.contains(touchRegion) == true
            } else {
                touchRegion == null || request.get(CaptureRequest.CONTROL_AE_REGIONS)?.contains(touchRegion) == true
            }
            if (!pendingLockArmed && SystemClock.uptimeMillis() - since <= PENDING_LOCK_TIMEOUT_MS) return
        }
        val af = result.get(CaptureResult.CONTROL_AF_STATE)
        val ae = result.get(CaptureResult.CONTROL_AE_STATE)
        val afDone = !canTouchAf || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
            af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
        val aeDone = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
        val timedOut = SystemClock.uptimeMillis() - since > PENDING_LOCK_TIMEOUT_MS
        if ((afDone && aeDone) || timedOut) {
            Log.i(TAG, "long-press lock af=$af ae=$ae timedOut=$timedOut")
            setLocked(true)
        }
    }

    /**
     * Still request: carries the preview's manual 3A (EV, locks, regions, AF mode) so the shot keeps
     * what the user set. Nothing is copied while the 3A is untouched.
     */
    fun applyToStill(still: CaptureRequest.Builder) {
        val b = builder ?: return
        if (touchRegion == null && !locked && evIndex == 0) return
        copy(b, still, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)
        if (aeLockAvailable) copy(b, still, CaptureRequest.CONTROL_AE_LOCK)
        if (awbLockAvailable) copy(b, still, CaptureRequest.CONTROL_AWB_LOCK)
        if (maxAeRegions > 0) copy(b, still, CaptureRequest.CONTROL_AE_REGIONS)
        if (maxAfRegions > 0) copy(b, still, CaptureRequest.CONTROL_AF_REGIONS)
        copy(b, still, CaptureRequest.CONTROL_AF_MODE)
    }

    private fun <T> copy(from: CaptureRequest.Builder, to: CaptureRequest.Builder, key: CaptureRequest.Key<T>) {
        from.get(key)?.let { to.set(key, it) }
    }

    /** One request with [trigger]; the repeating request keeps AF_TRIGGER_IDLE. */
    private fun trigger(b: CaptureRequest.Builder, trigger: Int) {
        try {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
            captureOnce(b.build())
        } catch (e: Exception) {
            Log.e(TAG, "AF trigger $trigger failed", e)
        } finally {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        }
    }
}

/** Weight 0: "no specific metering area" for HALs whose template carries no region. */
private val ZERO_REGION = MeteringRectangle(0, 0, 0, 0, 0)
