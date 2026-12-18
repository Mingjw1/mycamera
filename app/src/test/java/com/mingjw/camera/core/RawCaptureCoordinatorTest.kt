package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawCaptureCoordinatorTest {
    @Test
    fun completesWhenImageArrivesBeforeResult() {
        val completed = mutableListOf<Pair<String, String>>()
        val coordinator = RawCaptureCoordinator<String, String>(
            onComplete = { image, result -> completed += image to result }
        )

        coordinator.submitImage("image")
        assertTrue(coordinator.isPending)
        coordinator.submitResult("result")

        assertEquals(listOf("image" to "result"), completed)
        assertFalse(coordinator.isPending)
    }

    @Test
    fun completesWhenResultArrivesBeforeImage() {
        val completed = mutableListOf<Pair<String, String>>()
        val coordinator = RawCaptureCoordinator<String, String>(
            onComplete = { image, result -> completed += image to result }
        )

        coordinator.submitResult("result")
        coordinator.submitImage("image")

        assertEquals(listOf("image" to "result"), completed)
    }

    @Test
    fun completesOnlyOnceAndDiscardsLateImage() {
        val completed = mutableListOf<Pair<String, String>>()
        val discarded = mutableListOf<String>()
        val coordinator = RawCaptureCoordinator(
            onComplete = { image: String, result: String -> completed += image to result },
            onDiscardImage = { discarded += it }
        )

        coordinator.submitImage("first")
        coordinator.submitResult("result")
        coordinator.submitImage("late")

        assertEquals(listOf("first" to "result"), completed)
        assertEquals(listOf("late"), discarded)
    }

    @Test
    fun cancelDiscardsPendingImageAndIgnoresFutureResult() {
        val discarded = mutableListOf<String>()
        val coordinator = RawCaptureCoordinator(
            onComplete = { _: String, _: String -> },
            onDiscardImage = { discarded += it }
        )

        coordinator.submitImage("image")
        coordinator.cancel()
        coordinator.submitResult("result")

        assertEquals(listOf("image"), discarded)
        assertFalse(coordinator.isPending)
    }
}
