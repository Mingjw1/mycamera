package com.mingjw.camera.core.combo

import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.SessionConfiguration
import android.util.Log

sealed class SupportResult {
    object Supported : SupportResult()
    object NotSupported : SupportResult()
    /** Query could not be made — maps to ITS SUPPORT_UNKNOWN. */
    data class Unavailable(val reason: String) : SupportResult()
}

/**
 * Thin wrapper over CameraDeviceSetup.isSessionConfigurationSupported.
 * Each call costs milliseconds; callers must debounce and never sweep the catalog with it.
 */
class SessionSupportQuery(private val cameraManager: CameraManager) {

    fun check(combo: FeatureCombo): SupportResult {
        return try {
            if (!cameraManager.isCameraDeviceSetupSupported(combo.cameraId)) {
                return SupportResult.Unavailable("CameraDeviceSetup not supported for camera ${combo.cameraId}")
            }
            val setup = cameraManager.getCameraDeviceSetup(combo.cameraId)
            val outputs = combo.streams.map { OutputConfigFactory.surfaceless(it, combo.dynamicRangeProfile) }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs)
            val params = setup.createCaptureRequest(OutputConfigFactory.templateFor(combo))
            OutputConfigFactory.applySessionParams(params, combo)
            config.setSessionParameters(params.build())
            val supported = setup.isSessionConfigurationSupported(config)
            Log.d(TAG, "${combo.toItsString()} fps=${combo.fpsRange} stab=${combo.stabilizationMode} hdr=${combo.dynamicRangeProfile} → $supported")
            if (supported) SupportResult.Supported else SupportResult.NotSupported
        } catch (e: Exception) {
            Log.w(TAG, "query failed for ${combo.toItsString()}", e)
            SupportResult.Unavailable("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private companion object { const val TAG = "SessionSupportQuery" }
}
