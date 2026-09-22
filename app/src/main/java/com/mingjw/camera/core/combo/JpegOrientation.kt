package com.mingjw.camera.core.combo

/**
 * JPEG_ORIENTATION per the CameraCharacteristics.SENSOR_ORIENTATION reference algorithm.
 *
 * [displayRotation] is the Surface.ROTATION_* value expressed in degrees (0/90/180/270). The
 * reference algorithm works with the device orientation reported by OrientationEventListener,
 * which is the opposite rotation of the display: deviceOrientation = (360 - displayRotation) % 360.
 */
object JpegOrientation {
    /** Same sentinel as OrientationEventListener.ORIENTATION_UNKNOWN. */
    const val ORIENTATION_UNKNOWN = -1

    fun compute(sensorOrientation: Int, displayRotation: Int, frontFacing: Boolean): Int {
        val deviceOrientation = (360 - displayRotation) % 360
        return fromDeviceOrientation(sensorOrientation, deviceOrientation, frontFacing)
    }

    /**
     * The reference algorithm verbatim: [deviceOrientation] is the clockwise device angle from
     * OrientationEventListener (motion sensors, independent of display rotation). Rounded to the
     * nearest quadrant; unknown is treated as upright portrait. Use for both JPEG_ORIENTATION and
     * MediaRecorder.setOrientationHint so files match what the preview showed.
     */
    fun fromDeviceOrientation(sensorOrientation: Int, deviceOrientation: Int, frontFacing: Boolean): Int {
        var device = if (deviceOrientation == ORIENTATION_UNKNOWN) 0 else ((deviceOrientation % 360 + 45) / 90 * 90) % 360
        if (frontFacing) device = -device
        return (sensorOrientation + device + 360) % 360
    }
}
