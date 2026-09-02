package com.mingjw.camera.core

import android.media.Image
import java.nio.ByteBuffer

object ImageUtils {
    /**
     * Converts a JPEG image from ImageReader to a ByteArray.
     */
    fun imageToByteArray(image: Image): ByteArray {
        val buffer: ByteBuffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }
}
