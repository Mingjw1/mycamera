package com.mingjw.camera.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.util.Log
import java.io.File

/**
 * BroadcastReceiver triggered via ADB to dump the full Camera2 capability manifest:
 *
 *   adb shell am broadcast -a com.mingjw.camera.action.DUMP_CAPABILITIES -p com.mingjw.camera
 *
 * Outputs to:
 *   <external files>/manifest/camera_capabilities.json
 *   <external files>/manifest/done
 */
class CameraCapabilityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appContext = context.applicationContext
        val requestedIds = intent.getStringExtra("camera_ids")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }

        Thread {
            try {
                val dir = File(appContext.getExternalFilesDir(null), "manifest")
                dir.mkdirs()
                File(dir, "done").delete()

                val cameraManager = appContext.getSystemService(CameraManager::class.java)
                val manifest = CameraCapabilityManifest.build(cameraManager, requestedIds)
                val outFile = File(dir, "camera_capabilities.json")
                manifest.writeToFile(outFile)

                File(dir, "done").writeText("ok\n")
                Log.i(TAG, "Capabilities manifest written to ${outFile.absolutePath} (${manifest.cameras.size} cameras)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to dump camera capabilities", e)
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION = "com.mingjw.camera.action.DUMP_CAPABILITIES"
        private const val TAG = "CameraCapabilityReceiver"
    }
}
