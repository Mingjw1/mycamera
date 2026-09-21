package com.mingjw.camera.core

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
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

    fun prepareMediaRecorder(videoSize: Size?) {
        if (videoSize == null) return
        val hasAudioPermission = ActivityCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPermission) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
            Toast.makeText(activity, "RECORD_AUDIO permission is required for video recording.", Toast.LENGTH_LONG).show()
            return
        }

        videoFile = File(activity.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "VID_${System.currentTimeMillis()}.mp4")
        mediaRecorder?.release()
        
        @Suppress("DEPRECATION")
        mediaRecorder = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(activity) else MediaRecorder()).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(videoFile!!.absolutePath)
            setVideoEncodingBitRate(10000000)
            setVideoFrameRate(30)
            setVideoSize(videoSize.width, videoSize.height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            prepare()
        }
    }

    private fun startRecording() {
        try {
            mediaRecorder?.start()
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
