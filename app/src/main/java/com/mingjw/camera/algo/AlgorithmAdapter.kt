package com.mingjw.camera.algo

import android.media.Image
import android.util.Log

/**
 * Adapter for 3rd party or self-developed algorithms.
 */
class AlgorithmAdapter {

    enum class ProcessMode { PREVIEW, CAPTURE, VIDEO }

    /**
     * Process YUV data from ImageReader.
     * In a real implementation, this would involve JNI calls to native C++ code.
     */
    fun processImage(image: Image, mode: ProcessMode) {
        // Log.d("AlgorithmAdapter", "Processing image in mode: $mode")
        
        // Step 1: Extract YUV buffers
        // Step 2: Pass to Native algorithm
        // Step 3: Draw back to surface or save
    }
    
    fun init() {
        // Load native libraries
        // System.loadLibrary("camera_algo")
    }
    
    fun release() {
        // Free native resources
    }
}
