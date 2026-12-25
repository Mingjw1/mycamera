package com.mingjw.camera.core.combo

import android.graphics.ImageFormat

val dimComparator: Comparator<Dim> = compareByDescending<Dim> { it.area }
    .thenByDescending { it.width }
    .thenByDescending { it.height }

enum class CatalogSource { MANDATORY, TEN_BIT, PREVIEW_STABILIZATION, ULTRA_HDR, EXTRA }

/** One position inside a combination shape: format plus every size the HAL listed for it. */
data class ShapeStream(val format: Int, val sizes: List<Dim>, val is10BitCapable: Boolean)

data class ComboShape(val signature: String, val streams: List<ShapeStream>, val sources: Set<CatalogSource>) {
    fun label(): String {
        val tags = buildList {
            if (CatalogSource.ULTRA_HDR in sources) add("[Ultra HDR]")
            if (CatalogSource.TEN_BIT in sources) add("[10-bit]")
            if (CatalogSource.PREVIEW_STABILIZATION in sources) add("[EIS]")
            if (CatalogSource.EXTRA in sources) add("[Extra]")
        }
        return if (tags.isEmpty()) signature else "$signature  ${tags.joinToString(" ")}"
    }
}

/** A single MandatoryStreamCombination flattened into pure data. */
data class RawCombo(val streams: List<ShapeStream>, val hasInput: Boolean, val source: CatalogSource)

object ComboCatalogMerge {
    fun signatureOf(formats: List<Int>) = formats.joinToString("+") { Formats.token(it) }

    fun merge(raw: List<RawCombo>): List<ComboShape> {
        val usable = raw.filter { !it.hasInput && it.streams.isNotEmpty() && it.streams[0].format == ImageFormat.PRIVATE }
        val groups = usable.groupBy { signatureOf(it.streams.map { s -> s.format }) }
        return groups.map { (signature, combos) ->
            val positions = combos[0].streams.indices.map { i ->
                val format = combos[0].streams[i].format
                val sizes = combos.flatMap { it.streams[i].sizes }.distinct().sortedWith(dimComparator)
                val tenBit = combos.any { it.streams[i].is10BitCapable }
                ShapeStream(format, sizes, tenBit)
            }
            ComboShape(signature, positions, combos.map { it.source }.toSet())
        }.sortedWith(compareBy({ it.streams.size }, { it.signature }))
    }
}
