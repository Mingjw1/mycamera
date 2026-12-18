package com.mingjw.camera.core

import android.hardware.camera2.CameraCharacteristics

object CameraSwitchPolicy {
    fun findNextCameraId(
        currentId: String,
        allCameraIds: List<String>,
        facingMap: Map<String, Int>
    ): String {
        if (allCameraIds.isEmpty()) return currentId
        val currentFacing = facingMap[currentId]
        val oppositeFacing = when (currentFacing) {
            CameraCharacteristics.LENS_FACING_FRONT -> CameraCharacteristics.LENS_FACING_BACK
            CameraCharacteristics.LENS_FACING_BACK -> CameraCharacteristics.LENS_FACING_FRONT
            else -> null
        }
        if (oppositeFacing != null) {
            allCameraIds.firstOrNull { facingMap[it] == oppositeFacing }?.let { return it }
        }
        val currentIndex = allCameraIds.indexOf(currentId)
        return if (currentIndex >= 0) {
            allCameraIds[(currentIndex + 1) % allCameraIds.size]
        } else {
            allCameraIds.first()
        }
    }

    fun resolveConfigForSwitch(
        targetId: String,
        currentPrefs: SelectionPrefs.Saved?,
        targetSavedPrefs: SelectionPrefs.Saved?
    ): SelectionPrefs.Saved? {
        targetSavedPrefs?.let { return it }
        val current = currentPrefs ?: return null
        return current.copy(combo = current.combo.copy(cameraId = targetId))
    }
}
