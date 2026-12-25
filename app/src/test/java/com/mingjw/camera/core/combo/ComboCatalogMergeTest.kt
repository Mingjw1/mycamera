package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComboCatalogMergeTest {

    private fun s(format: Int, vararg sizes: Dim, tenBit: Boolean = false) = ShapeStream(format, sizes.toList(), tenBit)
    private val fhd = Dim(1920, 1080)
    private val hd = Dim(1280, 720)
    private val uhd = Dim(3840, 2160)
    private val jpegMax = Dim(4096, 3072)

    @Test
    fun dedupesBySignatureAndUnionsSizes() {
        val raw = listOf(
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd), s(ImageFormat.JPEG, jpegMax)), false, CatalogSource.MANDATORY),
            RawCombo(listOf(s(ImageFormat.PRIVATE, hd), s(ImageFormat.JPEG, fhd)), false, CatalogSource.MANDATORY),
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd, tenBit = true), s(ImageFormat.JPEG, jpegMax)), false, CatalogSource.TEN_BIT)
        )
        val shapes = ComboCatalogMerge.merge(raw)
        assertEquals(1, shapes.size)
        val shape = shapes[0]
        assertEquals("priv+jpeg", shape.signature)
        assertEquals(listOf(fhd, hd), shape.streams[0].sizes)          // descending area, no dupes
        assertEquals(listOf(jpegMax, fhd), shape.streams[1].sizes)
        assertTrue(shape.streams[0].is10BitCapable)                     // OR-ed
        assertEquals(setOf(CatalogSource.MANDATORY, CatalogSource.TEN_BIT), shape.sources)
    }

    @Test
    fun dropsInputAndNonPrivFirst() {
        val raw = listOf(
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd)), false, CatalogSource.MANDATORY),
            RawCombo(listOf(s(ImageFormat.YUV_420_888, fhd), s(ImageFormat.JPEG, jpegMax)), false, CatalogSource.MANDATORY),
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd), s(ImageFormat.YUV_420_888, fhd)), true, CatalogSource.MANDATORY)
        )
        val shapes = ComboCatalogMerge.merge(raw)
        assertEquals(listOf("priv"), shapes.map { it.signature })
    }

    @Test
    fun ordersByStreamCountThenSignature() {
        val raw = listOf(
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd), s(ImageFormat.YUV_420_888, fhd), s(ImageFormat.PRIVATE, uhd)), false, CatalogSource.MANDATORY),
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd), s(ImageFormat.PRIVATE, uhd)), false, CatalogSource.PREVIEW_STABILIZATION),
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd), s(ImageFormat.JPEG, jpegMax)), false, CatalogSource.MANDATORY),
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd)), false, CatalogSource.MANDATORY)
        )
        val shapes = ComboCatalogMerge.merge(raw)
        assertEquals(listOf("priv", "priv+jpeg", "priv+priv", "priv+yuv+priv"), shapes.map { it.signature })
    }

    @Test
    fun labelShowsSourceTags() {
        val shape = ComboShape("priv+priv", emptyList(), setOf(CatalogSource.TEN_BIT, CatalogSource.PREVIEW_STABILIZATION))
        assertEquals("priv+priv  [10-bit] [EIS]", shape.label())
        assertEquals("priv", ComboShape("priv", emptyList(), setOf(CatalogSource.MANDATORY)).label())
        val ultraShape = ComboShape("priv+jpeg_r", emptyList(), setOf(CatalogSource.ULTRA_HDR))
        assertEquals("priv+jpeg_r  [Ultra HDR]", ultraShape.label())
    }

    @Test
    fun mergesJpegAndJpegRIntoSeparateShapes() {
        val raw = listOf(
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd), s(ImageFormat.JPEG, jpegMax)), false, CatalogSource.MANDATORY),
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhd), s(ImageFormat.JPEG_R, jpegMax)), false, CatalogSource.ULTRA_HDR)
        )
        val shapes = ComboCatalogMerge.merge(raw)
        assertEquals(listOf("priv+jpeg", "priv+jpeg_r"), shapes.map { it.signature })
        assertEquals(setOf(CatalogSource.MANDATORY), shapes[0].sources)
        assertEquals(setOf(CatalogSource.ULTRA_HDR), shapes[1].sources)
        assertEquals("priv+jpeg_r  [Ultra HDR]", shapes[1].label())
    }

    @Test
    fun preservesPortraitSizesAndOrdersTiesByDimensions() {
        val fhdPortrait = Dim(1080, 1920)
        val square = Dim(1080, 1080)
        val raw = listOf(
            RawCombo(listOf(s(ImageFormat.PRIVATE, fhdPortrait, fhd, square)), false, CatalogSource.MANDATORY)
        )
        val shapes = ComboCatalogMerge.merge(raw)
        assertEquals(1, shapes.size)
        // Area order: fhd & fhdPortrait (2073600) > square (1166400).
        // Tie-breaker between fhd (1920x1080) and fhdPortrait (1080x1920): width 1920 > width 1080.
        assertEquals(listOf(fhd, fhdPortrait, square), shapes[0].streams[0].sizes)
    }
}
