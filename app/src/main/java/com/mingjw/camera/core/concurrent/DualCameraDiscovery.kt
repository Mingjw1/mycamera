package com.mingjw.camera.core.concurrent

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log

/**
 * Discovers camera pairs suitable for concurrent streaming.
 *
 * On Android 11+ the platform can advertise official concurrent camera sets through
 * [CameraManager.getConcurrentCameraIds]. Pairs that contain both a back and a front camera are
 * preferred (back as primary, front as secondary). Devices that do not advertise any cross-facing
 * concurrent set fall back to the first back camera plus the first front camera, marked as
 * unofficial so the UI can warn that the combination is a best-effort probe.
 */
object DualCameraDiscovery {

    private const val TAG = "DualCameraDiscovery"

    data class DualCameraPair(
        val primaryId: String,
        val secondaryId: String,
        val isOfficialConcurrent: Boolean
    )

    /**
     * Returns recommended pairs, official front/back concurrent combinations first. If no official
     * concurrent set contains both a back and a front camera, returns a single fallback pair made of
     * the first back camera and the first front camera. Returns an empty list when the device does
     * not expose both a back and a front camera.
     */
    fun getRecommendedPairs(cameraManager: CameraManager): List<DualCameraPair> {
        val cameraIds = try {
            cameraManager.cameraIdList?.toList().orEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to read cameraIdList", t)
            emptyList()
        }
        if (cameraIds.isEmpty()) return emptyList()

        val facingById = LinkedHashMap<String, Int>(cameraIds.size)
        for (id in cameraIds) {
            try {
                val facing = cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
                if (facing != null) {
                    facingById[id] = facing
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to read characteristics for camera $id", t)
            }
        }

        val concurrentSets: Set<Set<String>> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                cameraManager.concurrentCameraIds ?: emptySet()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to read concurrentCameraIds", t)
                emptySet()
            }
        } else {
            emptySet()
        }

        return recommendPairs(cameraIds, facingById, concurrentSets, Build.VERSION.SDK_INT)
    }

    /**
     * Pure pairing policy, separated from [CameraManager] so it can be unit tested without hardware.
     */
    internal fun recommendPairs(
        cameraIds: List<String>,
        facingById: Map<String, Int>,
        concurrentSets: Set<Set<String>>,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<DualCameraPair> {
        val orderedIds = cameraIds.distinct()
        val order = orderedIds.withIndex().associate { it.value to it.index }
        val backIds = orderedIds.filter { facingById[it] == CameraCharacteristics.LENS_FACING_BACK }
        val frontIds = orderedIds.filter { facingById[it] == CameraCharacteristics.LENS_FACING_FRONT }

        val officialPairs = LinkedHashSet<Pair<String, String>>()
        if (sdkInt >= Build.VERSION_CODES.R) {
            for (concurrentSet in concurrentSets) {
                val backs = concurrentSet
                    .filter { it in order && facingById[it] == CameraCharacteristics.LENS_FACING_BACK }
                    .sortedBy { order.getValue(it) }
                val fronts = concurrentSet
                    .filter { it in order && facingById[it] == CameraCharacteristics.LENS_FACING_FRONT }
                    .sortedBy { order.getValue(it) }
                if (backs.isEmpty() || fronts.isEmpty()) continue
                for (backId in backs) {
                    for (frontId in fronts) {
                        officialPairs.add(backId to frontId)
                    }
                }
            }
        }

        if (officialPairs.isNotEmpty()) {
            return officialPairs
                .sortedWith(
                    compareBy<Pair<String, String>>(
                        { order.getValue(it.first) },
                        { order.getValue(it.second) }
                    )
                )
                .map { (backId, frontId) ->
                    DualCameraPair(backId, frontId, isOfficialConcurrent = true)
                }
        }

        val firstBack = backIds.firstOrNull() ?: return emptyList()
        val firstFront = frontIds.firstOrNull() ?: return emptyList()
        return listOf(
            DualCameraPair(
                primaryId = firstBack,
                secondaryId = firstFront,
                isOfficialConcurrent = false
            )
        )
    }

    /**
     * Filters candidate secondary camera IDs for a given [selectedPrimaryId].
     *
     * Prevents selecting physically incompatible camera combinations (such as two BACK cameras
     * or two FRONT cameras on devices that do not support them in hardware), which inevitably
     * leads to [android.hardware.camera2.CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE].
     *
     * Official concurrent pairs are always preserved. Fallback candidates are strictly limited to
     * opposite lens facing.
     */
    fun filterCompatibleSecondaryIds(
        selectedPrimaryId: String,
        allCameraIds: List<String>,
        facingById: Map<String, Int>,
        recommendedPairs: List<DualCameraPair>
    ): List<String> {
        val primaryFacing = facingById[selectedPrimaryId] ?: return allCameraIds.filter { it != selectedPrimaryId }

        // 1. Official pairs linked to this primary camera
        val officialSecondary = recommendedPairs
            .filter { it.isOfficialConcurrent }
            .mapNotNull { pair ->
                when {
                    pair.primaryId == selectedPrimaryId -> pair.secondaryId
                    pair.secondaryId == selectedPrimaryId -> pair.primaryId
                    else -> null
                }
            }
            .distinct()

        // 2. Fallback opposite-facing cameras (excluding primary itself)
        val oppositeFacing = allCameraIds.filter { id ->
            id != selectedPrimaryId &&
                id !in officialSecondary &&
                facingById[id]?.let { it != primaryFacing } == true
        }

        val result = (officialSecondary + oppositeFacing).distinct()
        return result.ifEmpty { allCameraIds.filter { it != selectedPrimaryId } }
    }
}

