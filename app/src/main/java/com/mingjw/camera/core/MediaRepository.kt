package com.mingjw.camera.core

import android.content.ContentValues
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

internal object RawMediaSpec {
    const val MIME_TYPE = "image/x-adobe-dng"

    fun fileName(timestamp: Long): String = "RAW_${timestamp}.dng"
}

/**
 * Handles saving photos and videos to the system gallery.
 */
class MediaRepository(private val context: Context) {

    /**
     * Saves raw JPEG bytes to DCIM/MyCamera.
     */
    fun saveImage(bytes: ByteArray, callback: (Bitmap) -> Unit) {
        val filename = "IMG_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/MyCamera")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            /**
             * Saves a RAW_SENSOR image as a portable DNG using the matching capture result.
             */
            fun saveDng(
                image: Image,
                characteristics: CameraCharacteristics,
                result: TotalCaptureResult,
                callback: (Boolean) -> Unit
            ) {
                val filename = RawMediaSpec.fileName(System.currentTimeMillis())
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
                    saved = true
                    Log.i(CaptureTestCommand.LOG_TAG, "raw image saved $filename uri=$uri")
                } catch (e: Exception) {
                    Log.e("MediaRepository", "RAW save failed", e)
                    Log.e(CaptureTestCommand.LOG_TAG, "raw image save failed $filename: ${e.message}")
                    uri?.let { context.contentResolver.delete(it, null, null) }
                } finally {
                    image.close()
                    callback(saved)
                }
            }
        }

        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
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
                Log.i(CaptureTestCommand.LOG_TAG, "image saved $filename bytes=${bytes.size} uri=$it")

                callback(decodeThumbnail(bytes))
            } catch (e: Exception) {
                Log.e("MediaRepository", "Image save failed", e)
                Log.e(CaptureTestCommand.LOG_TAG, "image save failed $filename: ${e.message}")
            }
        }
    }

    /**
     * Small, upright thumbnail: downsampled via ThumbnailPolicy (a 12 MP JPEG must not become a
     * 50 MB bitmap for a 52 dp button) and rotated per the JPEG's EXIF orientation, since HALs
     * may honour JPEG_ORIENTATION with metadata rather than by rotating pixels.
     */
    private fun decodeThumbnail(bytes: ByteArray): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ThumbnailPolicy.sampleSizeFor(bounds.outWidth, bounds.outHeight, THUMBNAIL_MAX_SIDE)
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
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
