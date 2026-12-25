package com.mingjw.camera.core

import android.hardware.camera2.CameraMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class RawMediaSpecTest {
    @Test
    fun usesDngMimeTypeAndExtension() {
        assertEquals("image/x-adobe-dng", RawMediaSpec.MIME_TYPE)
        assertEquals("RAW_123.dng", RawMediaSpec.fileName(123L))
    }

    @Test
    fun parsesRawFormatsAndDefaultsUnknownCodesToDng() {
        assertEquals(RawFormat.DNG, RawFormat.fromCode("dng"))
        assertEquals(RawFormat.RAW, RawFormat.fromCode("raw"))
        assertEquals(RawFormat.RAW, RawFormat.fromCode("RAW"))
        assertEquals(RawFormat.DNG, RawFormat.fromCode(null))
        assertEquals(RawFormat.DNG, RawFormat.fromCode("unsupported"))
    }

    @Test
    fun namesHalRawFilesWithDimensionsStrideCfaAndTimestamp() {
        assertEquals(
            "RAW16_4000x3000_stride8192_RGGB_123.raw",
            RawMediaSpec.rawFileName(4000, 3000, 8192, "RGGB", 123L)
        )
        assertEquals("application/octet-stream", RawMediaSpec.RAW_MIME_TYPE)
        assertEquals("Documents/MyCamera/", RawMediaSpec.RAW_RELATIVE_PATH)
    }

    @Test
    fun usesGenericBayerNameWhenCharacteristicsAreUnavailable() {
        assertEquals("BAYER", RawMediaSpec.getCfaName(null))
    }

    @Test
    fun labelsKnownNonBayerSensorsAccurately() {
        assertEquals(
            "RGB",
            RawMediaSpec.getCfaNameForArrangement(CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB)
        )
        assertEquals(
            "MONO",
            RawMediaSpec.getCfaNameForArrangement(CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO)
        )
    }
}
