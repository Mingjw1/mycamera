package com.mingjw.camera.core

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.os.Handler
import android.util.Log
import android.util.Size
import android.view.Surface

class StreamConfigurator(
    private val cameraEngine: CameraEngine,
    private val backgroundHandler: Handler,
    private val onSingleStreamConfigured: (resolutionInfo: String) -> Unit,
    private val onSingleStreamFrame: () -> Unit
) {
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
        // 5: RAW_SENSOR, 6: YUV_420_888, 7: YCBCR_P010 (10-bit YUV)
        if (overrideStreamCombo == 5 || overrideStreamCombo == 6 || overrideStreamCombo == 7) {
            val format = when (overrideStreamCombo) {
                5 -> ImageFormat.RAW_SENSOR
                6 -> ImageFormat.YUV_420_888
                7 -> 0x36 // ImageFormat.YCBCR_P010
                else -> ImageFormat.YUV_420_888
            }
            val formatName = when (overrideStreamCombo) {
                5 -> "RAW_SENSOR (RAW16)"
                6 -> "YUV_420_888"
                7 -> "YCBCR_P010 (10-bit)"
                else -> "YUV"
            }
            Log.d("StreamConfigurator", "Configuring SINGLE stream bypass no-preview, format = $format ($formatName)")

            // Set Format override in StreamManager and re-select optimal sizes
            cameraEngine.streamManager.setOverrideStreamFormat(format)
            cameraEngine.streamManager.selectOptimalSizes(characteristics, 4.0/3.0)

            val captureSize = cameraEngine.streamManager.getCaptureSize() ?: Size(1920, 1080)
            onSingleStreamConfigured("Single Stream: ${captureSize.width}x${captureSize.height} | Format: $formatName")

            // Setup ImageReader for custom format
            val singleStreamSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler, format) { reader ->
                val image = reader.acquireLatestImage()
                if (image != null) {
                    Log.d("StreamConfigurator", "Frame received: Format=${image.format}, Size=${image.width}x${image.height}, ts=${image.timestamp}")
                    image.close() // Release buffer immediately to prevent driver blocks
                    onSingleStreamFrame()
                }
            }

            // Bind single Surface directly to Repeating Request Preview target without TextureView
            cameraEngine.startPreview(singleStreamSurface, emptyList(), isVideo = false)
            return true
        }
        return false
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
                Log.d("StreamConfigurator", "Configuring Combo 3: Preview + Video Recording streams")
                if (mediaRecorderSurface != null) {
                    cameraEngine.startPreview(previewSurface, listOf(mediaRecorderSurface), isVideo = true)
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
                cameraEngine.startPreview(previewSurface, outputSurfaces, isVideo = true)
            }
            else -> {
                // Default Tab Behavior
                if (isPhotoMode) {
                    val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler) { }
                    cameraEngine.startPreview(previewSurface, listOf(captureSurface), isVideo = false)
                } else {
                    if (mediaRecorderSurface != null) {
                        cameraEngine.startPreview(previewSurface, listOf(mediaRecorderSurface), isVideo = true)
                    } else {
                        cameraEngine.startPreview(previewSurface, emptyList(), isVideo = false)
                    }
                }
            }
        }
    }
}
