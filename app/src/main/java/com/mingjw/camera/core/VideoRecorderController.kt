package com.mingjw.camera.core

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.util.Log
import android.util.Size
import android.view.Surface
import android.widget.Toast
import androidx.core.app.ActivityCompat
import java.io.File

class VideoRecorderController(
    private val activity: Activity,
    private val mediaRepo: MediaRepository,
    private val onRecordingStateChanged: (isRecording: Boolean) -> Unit,
    private val onVideoSaved: () -> Unit
) {
    var isRecording = false
        private set
    var mediaRecorder: MediaRecorder? = null
        private set
    private var videoFile: File? = null

    fun toggleRecording() {
        if (isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    /**
     * Prepares a recorder for [videoSize] at [fps]. Returns false (after a Toast) if the encoder
     * refuses the configuration, e.g. HEVC Main10 unavailable when [hlg10] is requested.
     */
    fun prepareMediaRecorder(videoSize: Size?, fps: Int = 30, hlg10: Boolean = false): Boolean {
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

        return try {
            @Suppress("DEPRECATION")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(activity) else MediaRecorder()
            mediaRecorder = recorder
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(videoFile!!.absolutePath)
                setVideoEncodingBitRate(bitRateFor(videoSize.width, videoSize.height, fps))
                setVideoFrameRate(fps)
                setVideoSize(videoSize.width, videoSize.height)
                if (hlg10) {
                    setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                    setVideoEncodingProfileLevel(
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                        MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                    )
                } else {
                    setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                }
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                prepare()
            }
            true
        } catch (e: Exception) {
            Log.e("VideoRecorderController", "MediaRecorder prepare failed (${videoSize.width}x${videoSize.height}@$fps hlg10=$hlg10)", e)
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
    }

    private fun startRecording() {
        val recorder = mediaRecorder
        if (recorder == null) {
            // Combo mode may have fallen back to an off-screen VIDEO target; never fake a recording.
            Log.w("VideoRecorderController", "startRecording: no MediaRecorder prepared")
            activity.runOnUiThread {
                Toast.makeText(activity, "No recorder prepared for this combination", Toast.LENGTH_SHORT).show()
            }
            return
        }
        try {
            recorder.start()
            isRecording = true
            onRecordingStateChanged(true)
        } catch (e: Exception) {
            Log.e("VideoRecorderController", "Record start failed", e)
        }
    }

    private fun stopRecording() {
        isRecording = false
        onRecordingStateChanged(false)
        try {
            mediaRecorder?.stop()
            mediaRecorder?.reset()
            videoFile?.let { file ->
                mediaRepo.saveVideo(file) {
                    activity.runOnUiThread {
                        onVideoSaved()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("VideoRecorderController", "Record stop failed", e)
        }
    }

    fun release() {
        mediaRecorder?.release()
        mediaRecorder = null
    }
}
