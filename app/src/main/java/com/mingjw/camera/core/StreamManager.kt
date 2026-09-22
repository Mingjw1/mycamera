package com.mingjw.camera.core

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.util.Log
import android.util.Size
import android.view.Surface
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.VideoSizePolicy
import com.mingjw.camera.core.combo.toDim
import com.mingjw.camera.core.combo.toSize
import java.util.*

class StreamManager(private val context: Context?) {

    private var previewSize: Size? = null
    private var captureSize: Size? = null
    private var videoSize: Size? = null

    private var imageReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null

    private var overridePreviewSize: Size? = null
    private var overrideCaptureSize: Size? = null
    private var overrideVideoSize: Size? = null
    private var overrideStreamFormat: Int = ImageFormat.JPEG

    fun setOverrideSizes(preview: Size?, capture: Size?, video: Size?) {
        this.overridePreviewSize = preview
        this.overrideCaptureSize = capture
        this.overrideVideoSize = video
    }

    fun getOverridePreviewSize() = overridePreviewSize
    fun getOverrideCaptureSize() = overrideCaptureSize

    fun setOverrideStreamFormat(format: Int) {
        this.overrideStreamFormat = format
    }

    fun getOverrideStreamFormat(): Int {
        return this.overrideStreamFormat
    }

    fun selectOptimalSizes(characteristics: CameraCharacteristics, ratio: Double) {
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        
        // 1. Preview (SurfaceTexture)
        if (overridePreviewSize != null) {
            previewSize = overridePreviewSize
        } else {
            val previewSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
            previewSize = findOptimalSize(previewSizes, ratio, 1920) // Limit to 1080p for preview
        }
        
        // 2. Capture (JPEG)
        if (overrideCaptureSize != null) {
            captureSize = overrideCaptureSize
        } else {
            val formatToQuery = overrideStreamFormat
            val captureSizes = map.getOutputSizes(formatToQuery) ?: map.getOutputSizes(ImageFormat.JPEG)
            captureSize = findOptimalSize(captureSizes, ratio, 4032) // Typical 12MP
        }

        // 3. Video (MediaRecorder) — camera output sizes are not encoder sizes; the HAL may list
        // 3264x2448 while the H.264 encoder rejects it at prepare(), so filter by encoder capability.
        if (overrideVideoSize != null) {
            videoSize = overrideVideoSize
        } else {
            val videoSizes = map.getOutputSizes(MediaRecorder::class.java) ?: map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
            val chosen = VideoSizePolicy.choose(videoSizes.map { it.toDim() }, ratio, 3840) { isEncodable(it) }
            videoSize = chosen?.toSize() ?: findOptimalSize(videoSizes, ratio, 3840)
            Log.d("StreamManager", "video size: ${videoSize} (encoder-checked=${chosen != null})")
        }
    }

    private val avcCapabilities: MediaCodecInfo.VideoCapabilities? by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .firstOrNull { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } }
            ?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
    }

    private fun isEncodable(size: Dim): Boolean {
        val caps = avcCapabilities ?: return true // no encoder info → don't filter
        return caps.isSizeSupported(size.width, size.height)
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

    fun setupImageReader(handler: Handler, format: Int = ImageFormat.JPEG, listener: ImageReader.OnImageAvailableListener): Surface {
        if (imageReader == null) {
            val size = captureSize ?: Size(1920, 1080)
            imageReader = ImageReader.newInstance(size.width, size.height, format, 2)
            currentSurface = imageReader!!.surface
        }
        imageReader?.setOnImageAvailableListener(listener, handler)
        return currentSurface!!
    }

    fun getCaptureSurface(): Surface? = currentSurface

    // --- Feature-combination path: one reader per stream index, explicit size, released together ---

    /** Keyed by stream index so two STILL or two ANALYSIS streams in one combo never evict each other. */
    private val streamReaders = sortedMapOf<Int, Pair<StreamRole, ImageReader>>()
    private val offscreenTextures = mutableListOf<SurfaceTexture>()
    private val offscreenSurfaces = mutableListOf<Surface>()

    /** Creates (or replaces) the ImageReader backing stream [index] with [role] at exactly [size]. */
    fun setupStreamImageReader(
        index: Int,
        role: StreamRole,
        handler: Handler,
        format: Int,
        size: Size,
        listener: ImageReader.OnImageAvailableListener
    ): Surface {
        streamReaders.remove(index)?.second?.close()
        val reader = ImageReader.newInstance(size.width, size.height, format, 3)
        reader.setOnImageAvailableListener(listener, handler)
        streamReaders[index] = role to reader
        return reader.surface
    }

    /** The lowest-index reader carrying [role]; this is the one takePicture targets. */
    private fun firstReaderFor(role: StreamRole): ImageReader? =
        streamReaders.values.firstOrNull { it.first == role }?.second

    fun getRoleSurface(role: StreamRole): Surface? = firstReaderFor(role)?.surface

    /** Swap the listener without recreating the reader (the session keeps its Surface). */
    fun setRoleImageListener(role: StreamRole, handler: Handler, listener: ImageReader.OnImageAvailableListener) {
        firstReaderFor(role)?.setOnImageAvailableListener(listener, handler)
    }

    /** A SurfaceTexture nobody draws; used for extra PREVIEW streams and as a fallback VIDEO target. */
    fun createOffscreenSurface(size: Size): Surface {
        val texture = SurfaceTexture(false).apply { setDefaultBufferSize(size.width, size.height) }
        val surface = Surface(texture)
        offscreenTextures += texture
        offscreenSurfaces += surface
        return surface
    }

    fun release() {
        imageReader?.close()
        imageReader = null
        mediaRecorder?.release()
        mediaRecorder = null
        streamReaders.values.forEach { it.second.close() }
        streamReaders.clear()
        offscreenSurfaces.forEach { it.release() }
        offscreenSurfaces.clear()
        offscreenTextures.forEach { it.release() }
        offscreenTextures.clear()
    }
}
