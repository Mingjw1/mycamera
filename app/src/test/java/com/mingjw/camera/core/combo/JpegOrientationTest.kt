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

    /** Device orientation as reported by OrientationEventListener (clockwise angle of the device). */
    @Test
    fun fromDeviceOrientationBackSensor90() {
        assertEquals(90, JpegOrientation.fromDeviceOrientation(sensorOrientation = 90, deviceOrientation = 0, frontFacing = false))
        // Phone turned counter-clockwise into landscape (top edge on the left): listener reports 270.
        assertEquals(0, JpegOrientation.fromDeviceOrientation(90, 270, false))
        assertEquals(180, JpegOrientation.fromDeviceOrientation(90, 90, false))
        assertEquals(270, JpegOrientation.fromDeviceOrientation(90, 180, false))
    }

    @Test
    fun fromDeviceOrientationFrontSensor270() {
        assertEquals(270, JpegOrientation.fromDeviceOrientation(270, 0, true))
        assertEquals(0, JpegOrientation.fromDeviceOrientation(270, 270, true))
        assertEquals(180, JpegOrientation.fromDeviceOrientation(270, 90, true))
    }

    @Test
    fun fromDeviceOrientationRoundsToNearestQuadrant() {
        assertEquals(90, JpegOrientation.fromDeviceOrientation(90, 44, false))   // ≈0
        assertEquals(180, JpegOrientation.fromDeviceOrientation(90, 46, false))  // ≈90
        assertEquals(90, JpegOrientation.fromDeviceOrientation(90, 350, false))  // ≈360→0
    }

    @Test
    fun fromDeviceOrientationUnknownFallsBackToPortrait() {
        assertEquals(90, JpegOrientation.fromDeviceOrientation(90, JpegOrientation.ORIENTATION_UNKNOWN, false))
    }

    @Test
    fun backCameraSensor270Portrait() {
        // Some rear sensors are mounted at 270°: portrait needs 270.
        assertEquals(270, JpegOrientation.compute(sensorOrientation = 270, displayRotation = 0, frontFacing = false))
    }
}
