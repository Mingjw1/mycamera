package com.mingjw.camera.core

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawBufferWriterTest {
    @Test
    fun writesWholeBufferFromItsStartRegardlessOfCurrentPosition() {
        val buffer = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4))
        buffer.position(2)
        val output = ByteArrayOutputStream()

        writeRawBuffer(buffer, expectedSize = 4, minimumDataSize = 4, output = output)

        assertArrayEquals(byteArrayOf(1, 2, 3, 4), output.toByteArray())
    }

    @Test
    fun padsOnlyUnmappedTrailingRowStrideBytes() {
        val output = ByteArrayOutputStream()

        writeRawBuffer(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5, 6)), 8, 6, output)

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 0, 0), output.toByteArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBuffersMissingImageData() {
        writeRawBuffer(ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 5)), 8, 6, ByteArrayOutputStream())
    }

    @Test
    fun writesLargeBufferInBoundedChunks() {
        val size = 2 * 1024 * 1024
        val buffer = ByteBuffer.allocate(size).apply {
            while (hasRemaining()) put(0x5a)
            rewind()
        }
        var bytesWritten = 0
        var largestWrite = 0
        val output = object : OutputStream() {
            override fun write(value: Int) {
                bytesWritten++
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                bytesWritten += length
                largestWrite = maxOf(largestWrite, length)
            }
        }

        writeRawBuffer(buffer, size.toLong(), size.toLong(), output)

        assertEquals(size, bytesWritten)
        assertTrue("writer allocated an oversized chunk: $largestWrite", largestWrite <= 64 * 1024)
    }
}
