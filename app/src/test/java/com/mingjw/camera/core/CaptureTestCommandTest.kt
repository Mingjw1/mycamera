package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureTestCommandTest {

    private fun parse(extras: Map<String, Any>): CaptureTestCommand = CaptureTestCommand.parse(
        getInt = { key, default -> extras[key] as? Int ?: default },
        getBoolean = { key, default -> extras[key] as? Boolean ?: default },
        getString = { key -> extras[key] as? String }
    )

    @Test
    fun defaultsToOneImmediateShot() {
        assertEquals(CaptureTestCommand(), parse(emptyMap()))
    }

    @Test
    fun readsEveryExtra() {
        val cmd = parse(mapOf("count" to 3, "interval_ms" to 100, "reconfig_first" to true, "delay_ms" to 50, "tag" to "TC2"))
        assertEquals(CaptureTestCommand(count = 3, intervalMs = 100, reconfigFirst = true, delayMs = 50, tag = "TC2"), cmd)
    }

    @Test
    fun readsRequestShape() {
        val cmd = parse(mapOf("template" to "video_snapshot", "with_repeating" to true, "flash" to true))
        assertEquals(
            CaptureTestCommand(videoSnapshot = true, withRepeating = true, shot = ShotOptions(flashMode = ShotOptions.FlashMode.ALWAYS)),
            cmd
        )
        assertEquals(false, parse(mapOf("template" to "still")).videoSnapshot)
        assertEquals(ShotOptions.FlashMode.OFF, parse(emptyMap()).shot.flashMode)
    }

    @Test
    fun clampsOutOfRangeValues() {
        val cmd = parse(mapOf("count" to 0, "interval_ms" to -5, "delay_ms" to -1, "tag" to " "))
        assertEquals(CaptureTestCommand(count = 1, intervalMs = 0, delayMs = 0, tag = "capture"), cmd)
        assertEquals(50, parse(mapOf("count" to 500)).count)
    }

    @Test
    fun shotsStartAfterDelayAndAreSpacedByInterval() {
        assertEquals(listOf(50L, 150L, 250L), CaptureTestCommand(count = 3, intervalMs = 100, delayMs = 50).shotDelaysMs())
        assertEquals(listOf(0L), CaptureTestCommand().shotDelaysMs())
    }

    @Test
    fun flashModeOverridesTheFlashSwitch() {
        assertEquals(ShotOptions.FlashMode.SINGLE, parse(mapOf("flash_mode" to "single")).shot.flashMode)
        assertEquals(ShotOptions.FlashMode.AUTO, parse(mapOf("flash_mode" to "AUTO", "flash" to true)).shot.flashMode)
        assertEquals(ShotOptions.FlashMode.OFF, parse(mapOf("flash_mode" to "off", "flash" to true)).shot.flashMode)
        // Unknown names fall back to the flash switch.
        assertEquals(ShotOptions.FlashMode.ALWAYS, parse(mapOf("flash_mode" to "torch", "flash" to true)).shot.flashMode)
        assertEquals(true, parse(mapOf("flash_mode" to "auto", "precapture" to true)).shot.precapture)
    }

    @Test
    fun manualExposureHasDefaults() {
        val manual = parse(mapOf("manual" to true)).shot
        assertEquals(true, manual.manual)
        assertEquals(ShotOptions.DEFAULT_EXPOSURE_NS, manual.exposureNs)
        assertEquals(ShotOptions.DEFAULT_ISO, manual.iso)
        val set = parse(mapOf("control_off" to true, "exposure_ns" to 33_000_000, "iso" to 1600)).shot
        assertEquals(ShotOptions(controlOff = true, exposureNs = 33_000_000, iso = 1600), set)
        assertEquals(ShotOptions.DEFAULT_ISO, parse(mapOf("iso" to -1)).shot.iso)
    }

    @Test
    fun captureIntentByName() {
        assertEquals(1, parse(mapOf("intent" to "preview")).shot.captureIntent)
        assertEquals(4, parse(mapOf("intent" to "video_snapshot")).shot.captureIntent)
        assertEquals(5, parse(mapOf("intent" to "ZSL")).shot.captureIntent)
        assertNull(parse(mapOf("intent" to "selfie")).shot.captureIntent)
        assertNull(parse(emptyMap()).shot.captureIntent)
    }

    @Test
    fun vendorTag() {
        val shot = parse(mapOf("vendor_key" to "com.vendor.camera.extension.night_request", "vendor_value" to "hdr")).shot
        assertEquals("com.vendor.camera.extension.night_request", shot.vendorKey)
        assertEquals("hdr", shot.vendorValue)
        assertNull(parse(mapOf("vendor_key" to " ")).shot.vendorKey)
    }

    @Test
    fun rawFormatCanBeOverriddenFromAdb() {
        assertEquals(RawFormat.RAW, parse(mapOf("raw_format" to "raw")).shot.rawFormatOverride)
        assertEquals(RawFormat.DNG, parse(mapOf("raw_format" to "dng")).shot.rawFormatOverride)
        assertEquals(RawFormat.DNG, parse(mapOf("raw_format" to "invalid")).shot.rawFormatOverride)
        assertNull(parse(emptyMap()).shot.rawFormatOverride)
    }

    @Test
    fun adbRawFormatOverridesTheSavedPreference() {
        assertEquals(
            RawFormat.RAW,
            parse(mapOf("raw_format" to "raw")).shot.resolveRawFormat(RawFormat.DNG)
        )
        assertEquals(RawFormat.RAW, ShotOptions().resolveRawFormat(RawFormat.RAW))
    }

    @Test
    fun describesOnlyWhatDiffers() {
        assertEquals("plain", ShotOptions().describe())
        assertEquals("flash=auto precapture", ShotOptions(flashMode = ShotOptions.FlashMode.AUTO, precapture = true).describe())
        assertEquals("manual exp=10000000ns iso=400 intent=1", ShotOptions(manual = true, captureIntent = 1).describe())
    }
}
