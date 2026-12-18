package com.mingjw.camera.core

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.media.ImageReader
import android.os.Handler
import android.util.Log
import android.util.Size
import android.view.Surface
import com.mingjw.camera.core.combo.ConsumerType
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec
import com.mingjw.camera.core.combo.toSize

class StreamConfigurator(
    private val cameraEngine: CameraEngine,
    private val backgroundHandler: Handler,
    private val onSingleStreamConfigured: (resolutionInfo: String) -> Unit,
    private val onSingleStreamFrame: () -> Unit
) {
    private var singleStreamFormat: Int? = null
    private var singleStreamListener: ImageReader.OnImageAvailableListener? = null

    val isSingleStreamRaw: Boolean
        get() = singleStreamFormat == ImageFormat.RAW_SENSOR

    fun clearSingleStreamState() {
        singleStreamFormat = null
        singleStreamListener = null
    }

    fun setSingleStreamListener(listener: ImageReader.OnImageAvailableListener) {
        cameraEngine.streamManager.setImageReaderListener(backgroundHandler, listener)
    }

    fun restoreSingleStreamListener() {
        singleStreamListener?.let { setSingleStreamListener(it) }
    }

    /**
     * Dispatch and configure camera streams based on overrideStreamCombo
     * Returns true if handled by Custom Single Stream, false if standard preview pipeline is required.
     */
    fun dispatchConfiguration(
        characteristics: CameraCharacteristics,
        overrideStreamCombo: Int,
        mediaRecorderSurface: Surface?
    ): Boolean {
        // Handle Single Stream Bypass modes:
        // 5: RAW_SENSOR, 6: YUV_420_888, 7: YCBCR_P010 (10-bit YUV), 8: JPEG_R (Ultra HDR)
        if (overrideStreamCombo == 5 || overrideStreamCombo == 6 || overrideStreamCombo == 7 || overrideStreamCombo == 8) {
            val format = when (overrideStreamCombo) {
                5 -> ImageFormat.RAW_SENSOR
                6 -> ImageFormat.YUV_420_888
                7 -> 0x36 // ImageFormat.YCBCR_P010
                8 -> ImageFormat.JPEG_R
                else -> ImageFormat.YUV_420_888
            }
            val formatName = when (overrideStreamCombo) {
                5 -> "RAW_SENSOR (RAW16)"
                6 -> "YUV_420_888"
                7 -> "YCBCR_P010 (10-bit)"
                8 -> "JPEG_R (Ultra HDR)"
                else -> "YUV"
            }
            Log.d("StreamConfigurator", "Configuring SINGLE stream bypass no-preview, format = $format ($formatName)")

            // Set Format override in StreamManager and re-select optimal sizes
            cameraEngine.streamManager.setOverrideStreamFormat(format)
            cameraEngine.streamManager.selectOptimalSizes(characteristics, 4.0/3.0)
            singleStreamFormat = format

            val captureSize = cameraEngine.streamManager.getCaptureSize() ?: Size(1920, 1080)
            onSingleStreamConfigured("Single Stream: ${captureSize.width}x${captureSize.height} | Format: $formatName")

            // Setup ImageReader for custom format
            val listener = ImageReader.OnImageAvailableListener { reader ->
                val image = reader.acquireLatestImage()
                if (image != null) {
                    Log.d("StreamConfigurator", "Frame received: Format=${image.format}, Size=${image.width}x${image.height}, ts=${image.timestamp}")
                    image.close() // Release buffer immediately to prevent driver blocks
                    onSingleStreamFrame()
                }
            }
            singleStreamListener = listener
            val singleStreamSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler, format, listener)

            // Bind single Surface directly to Repeating Request Preview target without TextureView
            cameraEngine.startPreview(singleStreamSurface, emptyList(), isVideo = false)
            return true
        }
        return false
    }

    data class ComboSurfaces(val surfaces: List<Pair<StreamSpec, Surface>>, val notes: List<String>)

    /**
     * Feature-combination path: build one real Surface per StreamSpec and hand them to the engine.
     * [onScreenSurface] returns the on-screen consumer's Surface (TextureView or SurfaceView) sized
     * for the first PREVIEW stream; further PREVIEW streams go off-screen.
     */
    fun configureFromCombo(
        combo: FeatureCombo,
        onScreenSurface: (Size) -> Surface,
        recorder: VideoRecorderController
    ): ComboSurfaces {
        val sm = cameraEngine.streamManager
        val notes = mutableListOf<String>()
        var onScreenUsed = false
        var recorderUsed = false

        try {
            val surfaces = combo.streams.mapIndexed { i, spec ->
                val size = spec.size.toSize()
                // Query-only consumer: the HAL was asked about MediaCodec, but the only encoder we own
                // is the MediaRecorder. Say so on the HUD.
                if (spec.consumer == ConsumerType.MEDIA_CODEC) notes += "consumer codec not implemented, using recorder"
                val surface: Surface = when (spec.role) {
                    StreamRole.PREVIEW -> {
                        if (!onScreenUsed) {
                            onScreenUsed = true
                            onScreenSurface(size)
                        } else {
                            if (spec.consumer == ConsumerType.SURFACE_VIEW) notes += "view #$i: off-screen, using texture"
                            sm.createOffscreenSurface(size)
                        }
                    }
                    StreamRole.VIDEO -> {
                        if (recorderUsed) {
                            // A second prepareMediaRecorder would release the recorder whose Surface is already in the list.
                            notes += "video #$i: only one recorder supported"
                            sm.createOffscreenSurface(size)
                        } else {
                            recorderUsed = true
                            val ok = recorder.prepareMediaRecorder(size, combo.fpsRange.upper, combo.streamProfile(spec))
                            // Persistent input Surface: survives stop()/re-prepare, so the session is never rebuilt per take.
                            val recorderSurface = if (ok) recorder.activeSurface else null
                            if (recorderSurface != null) {
                                recorderSurface
                            } else {
                                notes += "video: no encoder"
                                sm.createOffscreenSurface(size)
                            }
                        }
                    }
                    StreamRole.STILL -> sm.setupStreamImageReader(i, StreamRole.STILL, backgroundHandler, spec.format, size) { }
                    StreamRole.ANALYSIS -> sm.setupStreamImageReader(i, StreamRole.ANALYSIS, backgroundHandler, spec.format, size) { reader ->
                        reader.acquireLatestImage()?.close() // never let the analysis stream back-pressure the HAL
                    }
                }
                spec to surface
            }

            if (combo.previewVideoProfileMismatch()) notes += "preview/video dynamic range differ: preview won't match the file"
            Log.d("StreamConfigurator", "combo surfaces: ${combo.toSpecString()} notes=$notes")
            cameraEngine.startSession(combo, surfaces)
            return ComboSurfaces(surfaces, notes)
        } catch (e: Exception) {
            Log.e("StreamConfigurator", "combo surface setup failed for ${combo.toItsString()}", e)
            cameraEngine.streamManager.release()
            return ComboSurfaces(emptyList(), notes + "surface setup failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Handle standard preview-based multi-stream combos (1, 2, 3, 4)
     */
    fun configureStandardCombos(
        overrideStreamCombo: Int,
        previewSurface: Surface,
        isPhotoMode: Boolean,
        mediaRecorderSurface: Surface?
    ) {
        when (overrideStreamCombo) {
            1 -> {
                Log.d("StreamConfigurator", "Configuring Combo 1: Preview Only stream")
                cameraEngine.startPreview(previewSurface, emptyList(), isVideo = false)
            }
            2 -> {
                Log.d("StreamConfigurator", "Configuring Combo 2: Preview + JPEG streams")
                val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler) { }
                cameraEngine.startPreview(previewSurface, listOf(captureSurface), isVideo = false)
            }
            3 -> {
                Log.d("StreamConfigurator", "Configuring Combo 3: Preview + Video Recording + Snapshot streams")
                if (mediaRecorderSurface != null) {
                    val snapshotSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler) { }
                    cameraEngine.startPreview(
                        previewSurface,
                        listOf(mediaRecorderSurface, snapshotSurface),
                        isVideo = true,
                        hdrSurfaces = setOf(mediaRecorderSurface),
                        stillSurfaces = setOf(snapshotSurface)
                    )
                } else {
                    cameraEngine.startPreview(previewSurface, emptyList(), isVideo = false)
                }
            }
            4 -> {
                Log.d("StreamConfigurator", "Configuring Combo 4: Preview + JPEG + Video recording streams")
                val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler) { }
                val outputSurfaces = mutableListOf<Surface>().apply {
                    add(captureSurface)
                    if (mediaRecorderSurface != null) {
                        add(mediaRecorderSurface)
                    }
                }
                cameraEngine.startPreview(
                    previewSurface,
                    outputSurfaces,
                    isVideo = true,
                    hdrSurfaces = setOfNotNull(mediaRecorderSurface),
                    stillSurfaces = setOf(captureSurface)
                )
            }
            else -> {
                // Default Tab Behavior
                if (isPhotoMode) {
                    val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler) { }
                    cameraEngine.startPreview(previewSurface, listOf(captureSurface), isVideo = false)
                } else {
                    if (mediaRecorderSurface != null) {
                        val snapshotSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler) { }
                        cameraEngine.startPreview(
                            previewSurface,
                            listOf(mediaRecorderSurface, snapshotSurface),
                            isVideo = true,
                            hdrSurfaces = setOf(mediaRecorderSurface),
                            stillSurfaces = setOf(snapshotSurface)
                        )
                    } else {
                        cameraEngine.startPreview(previewSurface, emptyList(), isVideo = false)
                    }
                }
            }
        }
    }
}
