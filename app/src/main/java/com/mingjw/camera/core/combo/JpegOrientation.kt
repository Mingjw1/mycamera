package com.mingjw.camera.core.combo

/**
 * JPEG_ORIENTATION per the CameraCharacteristics.SENSOR_ORIENTATION reference algorithm.
 *
 * [displayRotation] is the Surface.ROTATION_* value expressed in degrees (0/90/180/270). The
 * reference algorithm works with the device orientation reported by OrientationEventListener,
 * which is the opposite rotation of the display: deviceOrientation = (360 - displayRotation) % 360.
 */
object JpegOrientation {
    fun compute(sensorOrientation: Int, displayRotation: Int, frontFacing: Boolean): Int {
        var deviceOrientation = (360 - displayRotation) % 360
        if (frontFacing) deviceOrientation = -deviceOrientation
        return (sensorOrientation + deviceOrientation + 360) % 360
    }
}
