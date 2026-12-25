package com.mingjw.camera.core

import android.content.Context
import com.mingjw.camera.core.combo.Dim
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.FpsRange

/**
 * Remembers the selector's last choice per camera, stored in exactly the form the MainActivity
 * intent uses (combo_spec + fps + hdr + eis + video size), so save/restore reuse the same parser.
 */
class SelectionPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("selector_prefs", Context.MODE_PRIVATE)

    data class Saved(val combo: FeatureCombo, val videoSize: Dim?)

    var rawFormat: RawFormat
        get() = RawFormat.fromCode(prefs.getString("raw_format_selection", RawFormat.DNG.code))
        set(value) {
            prefs.edit().putString("raw_format_selection", value.code).apply()
        }

    val lastCameraId: String? get() = prefs.getString("last_camera", null)

    fun save(combo: FeatureCombo, videoSize: Dim?) {
        val k = combo.cameraId
        prefs.edit()
            .putString("last_camera", k)
            .putString("$k.spec", combo.toSpecString())
            .putInt("$k.fps_min", combo.fpsRange.lower)
            .putInt("$k.fps_max", combo.fpsRange.upper)
            .putLong("$k.hdr", combo.dynamicRangeProfile)
            .putInt("$k.eis", combo.stabilizationMode)
            .putInt("$k.video_w", videoSize?.width ?: -1)
            .putInt("$k.video_h", videoSize?.height ?: -1)
            .apply()
    }

    fun load(cameraId: String): Saved? {
        val spec = prefs.getString("$cameraId.spec", null) ?: return null
        val fps = FpsRange(prefs.getInt("$cameraId.fps_min", 30), prefs.getInt("$cameraId.fps_max", 30))
        val combo = FeatureCombo.parseSpec(cameraId, spec, fps, prefs.getInt("$cameraId.eis", 0), prefs.getLong("$cameraId.hdr", 1L)) ?: return null
        val w = prefs.getInt("$cameraId.video_w", -1)
        val h = prefs.getInt("$cameraId.video_h", -1)
        return Saved(combo, if (w > 0 && h > 0) Dim(w, h) else null)
    }
}
