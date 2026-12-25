package com.mingjw.camera.core

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodec
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.util.Log
import android.util.Size
import android.view.Surface
import android.widget.Toast
import androidx.core.app.ActivityCompat
import com.mingjw.camera.core.combo.EncoderSupport
import com.mingjw.camera.core.combo.HdrEncoderPolicy
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Owns the MediaRecorder and a persistent encoder input Surface.
 *
 * The camera session targets [activeSurface], which is a MediaCodec persistent input surface:
 * it stays valid across recorder instances, so after stop() a fresh recorder is prepared on the
 * same Surface in the background and the session never has to be rebuilt. start()/stop()/reset()
 * and the copy into MediaStore all run off the main thread; only state callbacks touch the UI.
 */
class VideoRecorderController(
    private val activity: Activity,
    private val mediaRepo: MediaRepository,
    private val onRecordingStateChanged: (isRecording: Boolean) -> Unit,
    /** Called on the UI thread once the take is in the gallery; [thumbnail] is its first frame, if one could be extracted. */
    private val onVideoSaved: (thumbnail: Bitmap?) -> Unit
) {
    @Volatile var isRecording = false
        private set
    @Volatile var mediaRecorder: MediaRecorder? = null
        private set
    /** SystemClock-free wall clock of the current take (System.currentTimeMillis), 0 when idle. */
    @Volatile var recordingStartMillis = 0L
        private set

    private data class PrepareParams(val size: Size, val fps: Int, val dynamicRangeProfile: Long, val orientationHint: Int)

    /** setOrientationHint value for the device's current attitude (CameraEngine.currentCaptureOrientation). */
    var orientationHintProvider: () -> Int = { 0 }

    @Volatile private var lastPrepare: PrepareParams? = null
    @Volatile private var busy = false
    private var videoFile: File? = null
    private val io = Executors.newSingleThreadExecutor()
    private var persistentSurface: Surface? = null

    /** Session target for the VIDEO stream. Non-null once a recorder has been prepared. */
    val activeSurface: Surface? get() = if (mediaRecorder != null) persistentSurface else null

    /**
     * True when the currently prepared recorder already matches [videoSize], [fps] and
     * [dynamicRangeProfile]. Lets cold-start VIDEO launches prepare once before the camera opens
     * without re-preparing on every resume.
     */
    fun isPreparedFor(videoSize: Size?, fps: Int, dynamicRangeProfile: Long): Boolean {
        val prepared = lastPrepare ?: return false
        return mediaRecorder != null &&
            prepared.size == videoSize &&
            prepared.fps == fps &&
            prepared.dynamicRangeProfile == dynamicRangeProfile
    }

    fun toggleRecording() {
        if (busy) return // stop/re-prepare still running in the background
        if (isRecording) stopRecording() else startRecording()
    }

    /**
     * Prepares a recorder for [videoSize] at [fps] on the persistent input Surface. The encoder
     * follows the camera stream's [dynamicRangeProfile] (HdrEncoderPolicy), so the file carries the
     * same transfer function the preview shows. Returns false (after a Toast) if the encoder refuses
     * the configuration. Safe to call from any thread.
     */
    fun prepareMediaRecorder(
        videoSize: Size?,
        fps: Int = 30,
        dynamicRangeProfile: Long = DynamicRangeProfiles.STANDARD
    ): Boolean {
        if (videoSize == null) return false
        val hasAudioPermission = ActivityCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPermission) {
            activity.runOnUiThread {
                ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
                Toast.makeText(activity, "RECORD_AUDIO permission is required for video recording.", Toast.LENGTH_LONG).show()
            }
            return false
        }

        videoFile = File(activity.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "VID_${System.currentTimeMillis()}.mp4")
        mediaRecorder?.release()
        mediaRecorder = null
        val surface = persistentSurface ?: MediaCodec.createPersistentInputSurface().also { persistentSurface = it }
        val orientationHint = orientationHintProvider()
        val encoder = HdrEncoderPolicy.choose(
            dynamicRangeProfile, videoSize.width, videoSize.height, fps, EncoderSupport.hasDolbyVisionEncoder
        )
        val desc = "${videoSize.width}x${videoSize.height}@$fps profile=$dynamicRangeProfile → ${encoder.label}"

        return try {
            @Suppress("DEPRECATION")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(activity) else MediaRecorder()
            mediaRecorder = recorder
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setInputSurface(surface)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(videoFile!!.absolutePath)
                setVideoEncodingBitRate(bitRateFor(videoSize.width, videoSize.height, fps))
                setVideoFrameRate(fps)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(encoder.encoder)
                if (encoder.profile != null && encoder.level != null) {
                    setVideoEncodingProfileLevel(encoder.profile, encoder.level)
                }
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOrientationHint(orientationHint) // file plays upright the way the preview looked
                prepare()
            }
            lastPrepare = PrepareParams(videoSize, fps, dynamicRangeProfile, orientationHint)
            Log.d("VideoRecorderController", "prepared $desc orientationHint=$orientationHint")
            true
        } catch (e: Exception) {
            Log.e("VideoRecorderController", "MediaRecorder prepare failed ($desc)", e)
            activity.runOnUiThread {
                Toast.makeText(activity, "Recorder prepare failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
            mediaRecorder?.release()
            mediaRecorder = null
            false
        }
    }

    companion object {
        /** width*height*fps*0.1 clamped to [4 Mbps, 100 Mbps]. */
        fun bitRateFor(width: Int, height: Int, fps: Int): Int {
            val raw = width.toLong() * height.toLong() * fps.toLong() / 10L
            return raw.coerceIn(4_000_000L, 100_000_000L).toInt()
        }

        /** "mm:ss", or "h:mm:ss" once an hour is reached. Negative input reads as zero. */
        fun formatElapsed(elapsedMillis: Long): String {
            val total = (elapsedMillis / 1000L).coerceAtLeast(0L)
            val h = total / 3600L
            val m = (total % 3600L) / 60L
            val s = total % 60L
            return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            else String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    /** UI thread. Flips state immediately; the blocking MediaRecorder.start() runs in the background. */
    private fun startRecording() {
        val recorder = mediaRecorder
        if (recorder == null) {
            // Combo mode may have fallen back to an off-screen VIDEO target; never fake a recording.
            Log.w("VideoRecorderController", "startRecording: no MediaRecorder prepared")
            Toast.makeText(activity, "No recorder prepared for this combination", Toast.LENGTH_SHORT).show()
            return
        }
        isRecording = true
        recordingStartMillis = System.currentTimeMillis()
        onRecordingStateChanged(true)
        val params = lastPrepare
        val wantedHint = orientationHintProvider()
        io.execute {
            try {
                // The orientation hint is baked in at prepare(); if the phone was turned since, re-prepare
                // on the same persistent Surface first (session untouched) so the file matches the preview.
                val toStart = if (params != null && params.orientationHint != wantedHint) {
                    Log.d("VideoRecorderController", "orientation changed ${params.orientationHint}→$wantedHint, re-preparing")
                    if (prepareMediaRecorder(params.size, params.fps, params.dynamicRangeProfile)) mediaRecorder else null
                } else recorder
                (toStart ?: throw IllegalStateException("re-prepare failed")).start()
            } catch (e: Exception) {
                Log.e("VideoRecorderController", "Record start failed", e)
                activity.runOnUiThread {
                    isRecording = false
                    recordingStartMillis = 0L
                    onRecordingStateChanged(false)
                    Toast.makeText(activity, "Record start failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * UI thread. Flips state immediately; stop/release, re-prepare on the same persistent Surface
     * (so the camera session keeps its target) and the MediaStore copy all run in the background.
     */
    private fun stopRecording() {
        isRecording = false
        recordingStartMillis = 0L
        onRecordingStateChanged(false)
        val recorder = mediaRecorder ?: return
        val file = videoFile
        val params = lastPrepare
        busy = true
        mediaRecorder = null
        io.execute {
            try {
                recorder.stop()
            } catch (e: Exception) {
                Log.e("VideoRecorderController", "Record stop failed (no frames?)", e)
            }
            try { recorder.release() } catch (_: Exception) {}
            if (params != null) prepareMediaRecorder(params.size, params.fps, params.dynamicRangeProfile)
            busy = false
            file?.let { f ->
                mediaRepo.saveVideo(f) { thumbnail -> activity.runOnUiThread { onVideoSaved(thumbnail) } }
            }
        }
    }

    fun release() {
        io.shutdown()
        mediaRecorder?.release()
        mediaRecorder = null
        persistentSurface?.release()
        persistentSurface = null
    }
}
