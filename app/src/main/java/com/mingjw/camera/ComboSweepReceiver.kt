package com.mingjw.camera

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.util.Log
import com.mingjw.camera.core.combo.ComboSweep
import java.io.File

/**
 * Writes the stream combinations of the cameras for the adb-driven combo sweep (no activity needed):
 *
 *   adb shell am broadcast -a com.mingjw.camera.action.DUMP_COMBOS -p com.mingjw.camera --es camera_ids 0,1,4
 *
 * One file per camera, <external files>/sweep/combos_<id>.txt (see ComboSweep), then sweep/done.
 * Without camera_ids: every camera the camera service lists.
 */
class ComboSweepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appContext = context.applicationContext
        val ids = intent.getStringExtra("camera_ids")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        Thread {
            val dir = File(appContext.getExternalFilesDir(null), "sweep")
            try {
                dir.mkdirs()
                File(dir, "done").delete()
                val cameraManager = appContext.getSystemService(CameraManager::class.java)
                for (id in ids ?: cameraManager.cameraIdList.toList()) {
                    try {
                        ComboSweep.write(ComboSweep.build(cameraManager, id), File(dir, "combos_$id.txt"))
                    } catch (e: Exception) {
                        Log.e(TAG, "camera $id: combo query failed", e)
                    }
                }
                File(dir, "done").writeText("ok\n")
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION = "com.mingjw.camera.action.DUMP_COMBOS"
        private const val TAG = "ComboSweep"
    }
}
