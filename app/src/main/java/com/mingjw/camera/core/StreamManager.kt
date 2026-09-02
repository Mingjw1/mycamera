package com.mingjw.camera.core

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.util.Size
import android.view.Surface
import java.util.*

class StreamManager(private val context: Context) {

    private var previewSize: Size? = null
    private var captureSize: Size? = null
    private var videoSize: Size? = null

    private var imageReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null

    fun selectOptimalSizes(characteristics: CameraCharacteristics, ratio: Double) {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        
        // 1. Preview (SurfaceTexture)
        val previewSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
        previewSize = findOptimalSize(previewSizes, ratio, 1920) // Limit to 1080p for preview
        
        // 2. Capture (JPEG)
        val captureSizes = map.getOutputSizes(ImageFormat.JPEG)
        captureSize = findOptimalSize(captureSizes, ratio, 4032) // Typical 12MP

        // 3. Video (MediaRecorder)
        val videoSizes = map.getOutputSizes(MediaRecorder::class.java) ?: previewSizes
        videoSize = findOptimalSize(videoSizes, ratio, 3840) // Target 4K
    }

    private fun findOptimalSize(sizes: Array<Size>, ratio: Double, maxWidth: Int): Size {
        return sizes.filter { 
            val r = it.width.toDouble() / it.height.toDouble()
            Math.abs(r - ratio) < 0.1 || Math.abs((1.0/r) - ratio) < 0.1
        }.filter { it.width <= maxWidth }
         .maxByOrNull { it.width * it.height } ?: sizes[0]
    }

    fun getPreviewSize() = previewSize
    fun getCaptureSize() = captureSize
    fun getVideoSize() = videoSize

    private var currentSurface: Surface? = null

    fun setupImageReader(handler: Handler, listener: ImageReader.OnImageAvailableListener): Surface {
        if (imageReader == null) {
            val size = captureSize ?: Size(1920, 1080)
            imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
            currentSurface = imageReader!!.surface
        }
        imageReader?.setOnImageAvailableListener(listener, handler)
        return currentSurface!!
    }

    fun getCaptureSurface(): Surface? = currentSurface

    fun release() {
        imageReader?.close()
        imageReader = null
        mediaRecorder?.release()
        mediaRecorder = null
    }
}
