package com.mingjw.camera.core

/**
 * Pairs the RAW image and its still capture result, which Camera2 may deliver in either order.
 */
class RawCaptureCoordinator<I, R>(
    private val onComplete: (image: I, result: R) -> Unit,
    private val onDiscardImage: (I) -> Unit = {},
    private val onTimeout: () -> Unit = {}
) {
    private var image: I? = null
    private var result: R? = null
    private var active = true

    val isPending: Boolean
        get() = active

    @Synchronized
    fun submitImage(value: I) {
        if (!active || image != null) {
            onDiscardImage(value)
            return
        }
        image = value
        completeIfReady()
    }

    @Synchronized
    fun submitResult(value: R) {
        if (!active || result != null) {
            return
        }
        result = value
        completeIfReady()
    }

    @Synchronized
    fun cancel() {
        image?.let(onDiscardImage)
        image = null
        result = null
        active = false
    }

    @Synchronized
    fun triggerTimeout() {
        if (!active) return
        cancel()
        onTimeout()
    }

    @Synchronized
    private fun completeIfReady() {
        val completedImage = image ?: return
        val completedResult = result ?: return
        image = null
        result = null
        active = false
        onComplete(completedImage, completedResult)
    }
}
