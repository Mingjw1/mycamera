package com.mingjw.camera.core.physical

import android.graphics.ImageFormat
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest

/** Readable names for Camera2 integer constants, so API trace logs can be read without the SDK at hand. */
object Camera2ApiNames {

    fun deviceError(error: Int): String = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE"
        else -> "UNKNOWN($error)"
    }

    fun failureReason(reason: Int): String = when (reason) {
        CaptureFailure.REASON_ERROR -> "REASON_ERROR"
        CaptureFailure.REASON_FLUSHED -> "REASON_FLUSHED"
        else -> "UNKNOWN($reason)"
    }

    fun imageFormat(format: Int): String = when (format) {
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.JPEG_R -> "JPEG_R"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        ImageFormat.PRIVATE -> "PRIVATE"
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        0x36 -> "YCBCR_P010"
        else -> "0x${Integer.toHexString(format)}"
    }

    fun template(template: Int): String = when (template) {
        CameraDevice.TEMPLATE_PREVIEW -> "TEMPLATE_PREVIEW"
        CameraDevice.TEMPLATE_STILL_CAPTURE -> "TEMPLATE_STILL_CAPTURE"
        CameraDevice.TEMPLATE_RECORD -> "TEMPLATE_RECORD"
        CameraDevice.TEMPLATE_VIDEO_SNAPSHOT -> "TEMPLATE_VIDEO_SNAPSHOT"
        CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG -> "TEMPLATE_ZERO_SHUTTER_LAG"
        CameraDevice.TEMPLATE_MANUAL -> "TEMPLATE_MANUAL"
        else -> "UNKNOWN($template)"
    }

    fun captureIntent(intent: Int?): String = when (intent) {
        null -> "unset"
        CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW -> "PREVIEW"
        CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE -> "STILL_CAPTURE"
        CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD -> "VIDEO_RECORD"
        CaptureRequest.CONTROL_CAPTURE_INTENT_ZERO_SHUTTER_LAG -> "ZERO_SHUTTER_LAG"
        else -> "UNKNOWN($intent)"
    }
}
