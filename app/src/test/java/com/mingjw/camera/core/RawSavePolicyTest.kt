package com.mingjw.camera.core

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawSavePolicyTest {
    @Test
    fun acceptsSuccessfulMediaStorePublication() {
        requireRawPublication(updatedRows = 1)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsUnpublishedMediaStoreEntry() {
        requireRawPublication(updatedRows = 0)
    }

    @Test
    fun reportsCleanupFailureWithoutThrowingIntoCaptureCallback() {
        var reportedMessage: String? = null
        var completed = false

        runRawCleanup(
            action = {
                completed = true
                throw IOException("delete failed")
            },
            onFailure = { reportedMessage = it.message }
        )

        assertTrue(completed)
        assertEquals("delete failed", reportedMessage)
    }
}
