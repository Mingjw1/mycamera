package com.mingjw.camera.core

import android.content.Context
import android.hardware.SensorManager
import android.view.OrientationEventListener

/**
 * Physical device orientation from the motion sensors (accelerometer/gyro fusion), independent
 * of the display rotation — which is fixed because MainActivity is locked to portrait.
 *
 * [degrees] is the clockwise angle of the device, quantised to 0/90/180/270; the last known
 * value is kept while the listener reports ORIENTATION_UNKNOWN (device flat on a table).
 */
class DeviceOrientationTracker(context: Context, private val onChanged: (degrees: Int) -> Unit) {

    @Volatile var degrees: Int = 0
        private set

    private val listener = object : OrientationEventListener(context, SensorManager.SENSOR_DELAY_NORMAL) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            val quantised = ((orientation + 45) / 90 * 90) % 360
            if (quantised != degrees) {
                degrees = quantised
                onChanged(quantised)
            }
        }
    }

    fun start() {
        if (listener.canDetectOrientation()) listener.enable()
    }

    fun stop() = listener.disable()
}
