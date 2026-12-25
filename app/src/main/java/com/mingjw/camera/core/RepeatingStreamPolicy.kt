package com.mingjw.camera.core

import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec

/**
 * Determines which stream surfaces belong to the repeating request (and which are recording targets)
 * for both legacy and feature-combination sessions.
 *
 * In video mode, recording stream surfaces are registered in the SessionConfiguration so the HAL
 * stream pipeline is prepared without needing to rebuild the session on record start/stop. However,
 * recording surfaces must NOT be added to repeating requests during idle preview; they are only
 * added when recording is active, and removed once recording stops.
 */
object RepeatingStreamPolicy {

    /**
     * Legacy pipeline: select repeating targets.
     * When [isRecordingActive] is false, only [previewTarget] is returned (idle preview).
     * When [isRecordingActive] is true and [isVideo] is true, recording targets (otherTargets not in stillTargets)
     * are appended to [previewTarget].
     */
    fun <T> selectLegacyRepeatingTargets(
        previewTarget: T,
        otherTargets: List<T>,
        isVideo: Boolean,
        stillTargets: Set<T>,
        isRecordingActive: Boolean
    ): List<T> {
        val base = listOf(previewTarget)
        if (!isVideo || !isRecordingActive) return base
        val recTargets = otherTargets.filterNot { it in stillTargets }
        return (base + recTargets).distinct()
    }

    /**
     * Legacy pipeline: select recording targets (surfaces in otherTargets that are not still targets).
     */
    fun <T> selectLegacyRecordingTargets(
        otherTargets: List<T>,
        stillTargets: Set<T>,
        isVideo: Boolean
    ): List<T> {
        if (!isVideo) return emptyList()
        return otherTargets.filterNot { it in stillTargets }
    }

    /**
     * Feature-combination pipeline: select repeating targets.
     * Still streams are never repeating targets.
     * Video streams are repeating targets only when [isRecordingActive] is true.
     * Preview and analysis streams are always repeating targets.
     */
    fun <T> selectComboRepeatingTargets(
        streams: List<Pair<StreamSpec, T>>,
        isRecordingActive: Boolean
    ): List<T> {
        return streams.filter { (spec, _) ->
            spec.role != StreamRole.STILL && (spec.role != StreamRole.VIDEO || isRecordingActive)
        }.map { it.second }
    }

    /**
     * Feature-combination pipeline: select recording targets (streams with role == VIDEO).
     */
    fun <T> selectComboRecordingTargets(
        streams: List<Pair<StreamSpec, T>>
    ): List<T> {
        return streams.filter { it.first.role == StreamRole.VIDEO }.map { it.second }
    }
}
