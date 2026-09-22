package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Mirrors the reference algorithm in the CameraCharacteristics.SENSOR_ORIENTATION docs:
 * deviceOrientation = (360 - displayRotation) % 360, negated for front cameras,
 * jpeg = (sensorOrientation + deviceOrientation + 360) % 360.
 */
class JpegOrientationTest {

    @Test
    fun backCameraSensor90() {
        // Typical rear sensor mounted at 90°: portrait needs 90, landscape-left needs 0.
        assertEquals(90, JpegOrientation.compute(sensorOrientation = 90, displayRotation = 0, frontFacing = false))
        assertEquals(0, JpegOrientation.compute(sensorOrientation = 90, displayRotation = 90, frontFacing = false))
        assertEquals(270, JpegOrientation.compute(sensorOrientation = 90, displayRotation = 180, frontFacing = false))
        assertEquals(180, JpegOrientation.compute(sensorOrientation = 90, displayRotation = 270, frontFacing = false))
    }

    @Test
    fun frontCameraSensor270() {
        assertEquals(270, JpegOrientation.compute(sensorOrientation = 270, displayRotation = 0, frontFacing = true))
        assertEquals(0, JpegOrientation.compute(sensorOrientation = 270, displayRotation = 90, frontFacing = true))
        assertEquals(90, JpegOrientation.compute(sensorOrientation = 270, displayRotation = 180, frontFacing = true))
        assertEquals(180, JpegOrientation.compute(sensorOrientation = 270, displayRotation = 270, frontFacing = true))
    }

    @Test
    fun backCameraSensor270Portrait() {
        // Some rear sensors are mounted at 270°: portrait needs 270.
        assertEquals(270, JpegOrientation.compute(sensorOrientation = 270, displayRotation = 0, frontFacing = false))
    }
}
