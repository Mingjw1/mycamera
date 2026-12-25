package com.mingjw.camera.core

import android.content.ContentValues
import android.graphics.ImageFormat
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.TotalCaptureResult
import android.media.ExifInterface
import android.media.Image
import android.hardware.camera2.DngCreator
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer

private const val RAW_WRITE_CHUNK_SIZE = 64 * 1024

internal fun writeRawBuffer(
    buffer: ByteBuffer,
    expectedSize: Long,
    minimumDataSize: Long,
    output: OutputStream
): Long {
    require(expectedSize >= 0L && minimumDataSize in 0L..expectedSize) {
        "invalid RAW buffer size bounds"
    }
    buffer.rewind()
    val availableSize = buffer.remaining().toLong()
    require(availableSize in minimumDataSize..expectedSize) {
        "RAW buffer has $availableSize bytes; expected at least $minimumDataSize and at most $expectedSize"
    }
    val chunk = ByteArray(RAW_WRITE_CHUNK_SIZE)
    while (buffer.hasRemaining()) {
        val count = minOf(buffer.remaining(), chunk.size)
        buffer.get(chunk, 0, count)
        output.write(chunk, 0, count)
    }
    val zeroPadding = ByteArray(RAW_WRITE_CHUNK_SIZE)
    var paddingRemaining = expectedSize - availableSize
    while (paddingRemaining > 0) {
        val count = minOf(paddingRemaining, zeroPadding.size.toLong()).toInt()
        output.write(zeroPadding, 0, count)
        paddingRemaining -= count
    }
    return expectedSize
}

internal fun requireRawPublication(updatedRows: Int) {
    check(updatedRows == 1) { "MediaStore did not publish RAW item (updated $updatedRows rows)" }
}

internal fun runRawCleanup(action: () -> Unit, onFailure: (Exception) -> Unit) {
    try {
        action()
    } catch (e: Exception) {
        onFailure(e)
    }
}

/**
 * Handles saving photos and videos to the system gallery.
 */
class MediaRepository(private val context: Context) {

    /**
     * Saves raw image bytes to DCIM/MyCamera or Documents/MyCamera according to format.
     */
    fun saveImage(bytes: ByteArray, tag: String? = null, format: Int = ImageFormat.JPEG, callback: (Bitmap?) -> Unit) {
        val ext = when (format) {
            0x1005 -> "_hdr.jpg" // JPEG_R (Ultra HDR)
            0x48454946 -> ".heic" // HEIC
            ImageFormat.RAW_SENSOR -> ".raw"
            ImageFormat.YUV_420_888 -> ".yuv"
            else -> ".jpg"
        }
        val mime = when (format) {
            0x48454946 -> "image/heic"
            ImageFormat.RAW_SENSOR -> "image/x-adobe-dng"
            ImageFormat.YUV_420_888 -> "image/x-raw"
            else -> "image/jpeg"
        }
        val cleanTag = tag?.replace(Regex("[^a-zA-Z0-9_-]"), "_")?.takeIf { it.isNotBlank() }
        val filename = if (cleanTag != null) "${cleanTag}_${System.currentTimeMillis()}$ext" else "IMG_${System.currentTimeMillis()}$ext"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/MyCamera")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        // Export copy to app-specific external storage for reliable adb pull
        val exportFile = try {
            val exportDir = context.getExternalFilesDir("captures")
            if (exportDir != null) {
                exportDir.mkdirs()
                val f = File(exportDir, filename)
                f.writeBytes(bytes)
                f
            } else null
        } catch (e: Exception) {
            Log.w("MediaRepository", "Failed to write export copy to app files dir", e)
            null
        }

        val sha256 = try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.digest(bytes).joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            ""
        }

        val uri = try {
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            Log.w("MediaRepository", "Insert into Images.Media failed, falling back to Files", e)
            try {
                context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
            } catch (e2: Exception) {
                null
            }
        }
        if (uri == null) {
            Log.e(CaptureTestCommand.LOG_TAG, "image save failed: no MediaStore entry for $filename")
        }
        uri?.let {
            try {
                context.contentResolver.openOutputStream(it)?.use { os ->
                    os.write(bytes)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    context.contentResolver.update(it, values, null, null)
                }
                Log.d("MediaRepository", "Image saved: $filename (${bytes.size} bytes)")
                Log.i(CaptureTestCommand.LOG_TAG, "image saved $filename bytes=${bytes.size} sha256=$sha256 exportPath=${exportFile?.absolutePath ?: "none"} uri=$it")

                callback(decodeThumbnail(bytes))
            } catch (e: Exception) {
                Log.e("MediaRepository", "Image save failed", e)
                Log.e(CaptureTestCommand.LOG_TAG, "image save failed $filename: ${e.message}")
            }
        }
    }

    /**
     * Saves a RAW_SENSOR image as a portable DNG using the matching capture result.
     */
    fun saveDng(
        image: Image,
        characteristics: CameraCharacteristics,
        result: TotalCaptureResult,
        tag: String? = null,
        callback: (Boolean) -> Unit
    ) {
        val cleanTag = tag?.replace(Regex("[^a-zA-Z0-9_-]"), "_")?.takeIf { it.isNotBlank() }
        val baseName = RawMediaSpec.fileName(System.currentTimeMillis())
        val filename = if (cleanTag != null) "${cleanTag}_$baseName" else baseName
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, RawMediaSpec.MIME_TYPE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/MyCamera")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        var uri: Uri? = null
        var saved = false
        var exportFile: File? = null
        var fileSize = 0L
        var sha256 = ""
        try {
            uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("no MediaStore entry for $filename")
            context.contentResolver.openOutputStream(uri)?.use { output ->
                DngCreator(characteristics, result).use { creator ->
                    creator.writeImage(output, image)
                }
            } ?: throw IllegalStateException("cannot open output stream for $uri")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }

            // Export copy to app-specific external storage for reliable adb pull
            try {
                val exportDir = context.getExternalFilesDir("captures")
                if (exportDir != null) {
                    exportDir.mkdirs()
                    val f = File(exportDir, filename)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        f.outputStream().use { fos ->
                            input.copyTo(fos)
                        }
                    }
                    exportFile = f
                    fileSize = f.length()
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    f.inputStream().use { fis ->
                        val buf = ByteArray(65536)
                        var read: Int
                        while (fis.read(buf).also { read = it } > 0) {
                            digest.update(buf, 0, read)
                        }
                    }
                    sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                }
            } catch (e: Exception) {
                Log.w("MediaRepository", "Failed to write export copy for DNG", e)
            }

            saved = true
            Log.i(CaptureTestCommand.LOG_TAG, "raw image saved $filename uri=$uri")
            Log.i(CaptureTestCommand.LOG_TAG, "image saved $filename bytes=$fileSize sha256=$sha256 exportPath=${exportFile?.absolutePath ?: "none"} uri=$uri")
        } catch (e: Exception) {
            Log.e("MediaRepository", "RAW save failed", e)
            Log.e(CaptureTestCommand.LOG_TAG, "raw image save failed $filename: ${e.message}")
            uri?.let { context.contentResolver.delete(it, null, null) }
        } finally {
            image.close()
            callback(saved)
        }
    }

    /**
     * Saves the complete RAW_SENSOR plane buffer, including row-stride padding, to Documents/MyCamera.
     */
    fun saveRawBuffer(
        image: Image,
        characteristics: CameraCharacteristics,
        tag: String? = null,
        callback: (Boolean) -> Unit
    ) {
        var uri: Uri? = null
        var filename: String? = null
        var saved = false
        var exportFile: File? = null
        var fileSize = 0L
        var sha256 = ""
        try {
            val plane = image.planes.firstOrNull()
                ?: throw IllegalArgumentException("RAW image has no planes")
            val baseName = RawMediaSpec.rawFileName(
                image.width,
                image.height,
                plane.rowStride,
                RawMediaSpec.getCfaName(characteristics),
                System.currentTimeMillis()
            )
            val cleanTag = tag?.replace(Regex("[^a-zA-Z0-9_-]"), "_")?.takeIf { it.isNotBlank() }
            filename = if (cleanTag != null) "${cleanTag}_$baseName" else baseName

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, RawMediaSpec.RAW_MIME_TYPE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, RawMediaSpec.RAW_RELATIVE_PATH)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                } else {
                    val directory = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                        "MyCamera"
                    )
                    if (!directory.exists() && !directory.mkdirs()) {
                        throw IllegalStateException("cannot create RAW output directory $directory")
                    }
                    put(MediaStore.MediaColumns.DATA, File(directory, filename).absolutePath)
                }
            }
            uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
                ?: throw IllegalStateException("no MediaStore entry for $filename")

            val rowStride = plane.rowStride
            val rowDataSize = image.width.toLong() * plane.pixelStride
            val expectedSize = rowStride.toLong() * image.height
            val minimumDataSize = (image.height - 1L) * rowStride + rowDataSize

            context.contentResolver.openOutputStream(uri)?.use { output ->
                writeRawBuffer(plane.buffer, expectedSize, minimumDataSize, output)
            } ?: throw IllegalStateException("cannot open output stream for $uri")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val published = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                requireRawPublication(context.contentResolver.update(uri, published, null, null))
            }

            // Export copy to app-specific external storage for reliable adb pull
            try {
                val exportDir = context.getExternalFilesDir("captures")
                if (exportDir != null) {
                    exportDir.mkdirs()
                    val f = File(exportDir, filename)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        f.outputStream().use { fos ->
                            input.copyTo(fos)
                        }
                    }
                    exportFile = f
                    fileSize = f.length()
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    f.inputStream().use { fis ->
                        val buf = ByteArray(65536)
                        var read: Int
                        while (fis.read(buf).also { read = it } > 0) {
                            digest.update(buf, 0, read)
                        }
                    }
                    sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                }
            } catch (e: Exception) {
                Log.w("MediaRepository", "Failed to write export copy for RAW", e)
            }

            saved = true
            Log.i(CaptureTestCommand.LOG_TAG, "HAL RAW saved $filename uri=$uri")
            Log.i(CaptureTestCommand.LOG_TAG, "image saved $filename bytes=$fileSize sha256=$sha256 exportPath=${exportFile?.absolutePath ?: "none"} uri=$uri")
        } catch (e: Exception) {
            Log.e("MediaRepository", "HAL RAW save failed", e)
            Log.e(CaptureTestCommand.LOG_TAG, "HAL RAW save failed ${filename ?: "<unknown>"}: ${e.message}")
            uri?.let { failedUri ->
                runRawCleanup(
                    action = {
                        val deletedRows = context.contentResolver.delete(failedUri, null, null)
                        check(deletedRows == 1) { "MediaStore did not delete failed RAW item" }
                    },
                    onFailure = { cleanupError ->
                        Log.e("MediaRepository", "HAL RAW cleanup failed for $failedUri", cleanupError)
                    }
                )
            }
        } finally {
            try {
                image.close()
            } finally {
                callback(saved)
            }
        }
    }

    fun saveRaw(
        image: Image,
        characteristics: CameraCharacteristics,
        result: TotalCaptureResult,
        format: RawFormat,
        tag: String? = null,
        callback: (Boolean) -> Unit
    ) {
        when (format) {
            RawFormat.RAW -> saveRawBuffer(image, characteristics, tag, callback)
            RawFormat.DNG -> saveDng(image, characteristics, result, tag, callback)
        }
    }

    /**
     * Small, upright thumbnail: downsampled via ThumbnailPolicy (a 12 MP JPEG must not become a
     * 50 MB bitmap for a 52 dp button) and rotated per the JPEG's EXIF orientation, since HALs
     * may honour JPEG_ORIENTATION with metadata rather than by rotating pixels.
     */
    private fun decodeThumbnail(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ThumbnailPolicy.sampleSizeFor(bounds.outWidth, bounds.outHeight, THUMBNAIL_MAX_SIDE)
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val exif = try { ExifInterface(ByteArrayInputStream(bytes)) } catch (e: Exception) { null }
        val orientation = exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            ?: ExifInterface.ORIENTATION_NORMAL
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
        }
        if (matrix.isIdentity) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private companion object { const val THUMBNAIL_MAX_SIDE = 512 }

    /**
     * Moves video from private temp file to Gallery.
     */
    fun saveVideo(file: File, callback: (Bitmap?) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/MyCamera")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        uri?.let {
            try {
                context.contentResolver.openOutputStream(it)?.use { os ->
                    file.inputStream().use { inputStream ->
                        inputStream.copyTo(os)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    context.contentResolver.update(it, values, null, null)
                }
                
                // Extract frame for thumbnail
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(file.absolutePath)
                val bitmap = retriever.getFrameAtTime(0)
                retriever.release()
                callback(bitmap)
            } catch (e: Exception) {
                Log.e("MediaRepository", "Video save failed", e)
            }
        }
    }
}
