package com.mingjw.camera.core.combo

/** Spinner indices that reproduce a previously saved selection on the current catalog. Null = keep the default. */
data class RestorePlan(
    val shapeIndex: Int,
    val streams: List<StreamRestore>,
    val fpsIndex: Int?,
    val profileIndex: Int?,
    val stabIndex: Int?,
    val videoSizeIndex: Int?
)

data class StreamRestore(val sizeIndex: Int?, val consumer: ConsumerType, val useCaseIndex: Int?, val hlg10: Boolean)

/**
 * Maps a saved FeatureCombo back onto a Catalog. The shape must exist (same ordered format
 * signature); every other value that no longer exists — a size the HAL stopped listing, an fps
 * range, a profile — degrades to null individually so the rest of the selection still comes back.
 */
object SelectionRestore {
    fun plan(catalog: Catalog, saved: FeatureCombo, videoSize: Dim?): RestorePlan? {
        val signature = ComboCatalogMerge.signatureOf(saved.streams.map { it.format })
        val shapeIndex = catalog.shapes.indexOfFirst { it.signature == signature }
        if (shapeIndex < 0) return null
        val shape = catalog.shapes[shapeIndex]

        val streams = saved.streams.mapIndexed { i, spec ->
            StreamRestore(
                sizeIndex = shape.streams.getOrNull(i)?.sizes?.indexOf(spec.size)?.takeIf { it >= 0 },
                consumer = spec.consumer,
                useCaseIndex = catalog.streamUseCases.indexOf(spec.streamUseCase).takeIf { it >= 0 },
                hlg10 = spec.hlg10
            )
        }
        return RestorePlan(
            shapeIndex = shapeIndex,
            streams = streams,
            fpsIndex = catalog.fpsRanges.indexOf(saved.fpsRange).takeIf { it >= 0 },
            profileIndex = catalog.dynamicRangeProfiles.indexOf(saved.dynamicRangeProfile).takeIf { it >= 0 },
            stabIndex = catalog.stabilizationModes.indexOf(saved.stabilizationMode).takeIf { it >= 0 },
            videoSizeIndex = videoSize?.let { v -> catalog.recorderSizes.indexOf(v).takeIf { it >= 0 } }
        )
    }
}
