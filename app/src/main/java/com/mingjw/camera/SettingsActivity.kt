package com.mingjw.camera

import android.content.Context
import android.os.Bundle
import android.widget.AdapterView
import android.widget.Spinner
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val prefs = getSharedPreferences("camera_prefs", Context.MODE_PRIVATE)

        val spinnerVideoRes = findViewById<Spinner>(R.id.spinner_video_res)
        val spinnerVideoFps = findViewById<Spinner>(R.id.spinner_video_fps)
        val spinnerPhotoRatio = findViewById<Spinner>(R.id.spinner_photo_ratio)

        spinnerVideoRes.setSelection(prefs.getInt("video_res", 1)) // Default FHD
        spinnerVideoFps.setSelection(prefs.getInt("video_fps", 0)) // Default 30
        spinnerPhotoRatio.setSelection(prefs.getInt("photo_ratio", 0)) // Default 4:3

        spinnerVideoRes.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                prefs.edit().putInt("video_res", position).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerVideoFps.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                prefs.edit().putInt("video_fps", position).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        spinnerPhotoRatio.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                prefs.edit().putInt("photo_ratio", position).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }
}
