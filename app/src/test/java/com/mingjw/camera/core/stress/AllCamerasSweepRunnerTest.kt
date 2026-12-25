package com.mingjw.camera.core.stress

import android.hardware.camera2.CameraCharacteristics
import com.mingjw.camera.core.physical.PhysicalCameraDiscovery
import com.mingjw.camera.core.stress.AllCamerasSweepRunner.LogicalCameraSnapshot
import com.mingjw.camera.core.stress.AllCamerasSweepRunner.SweepCameraTarget
import com.mingjw.camera.core.stress.AllCamerasSweepRunner.SweepFormat
import com.mingjw.camera.core.stress.AllCamerasSweepRunner.SweepFormatScope
import com.mingjw.camera.core.stress.AllCamerasSweepRunner.SweepPlanner
import com.mingjw.camera.core.stress.AllCamerasSweepRunner.SweepQuality
import com.mingjw.camera.core.stress.AllCamerasSweepRunner.SweepSize
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AllCamerasSweepRunnerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun physicalMultiCameraFilterRequiresCapabilityAndPhysicalIds() {
        val logicalCap = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
        val backwardCompat = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE

        assertTrue(
            PhysicalCameraDiscovery.isEligibleLogicalMultiCamera(
                setOf(backwardCompat, logicalCap),
                listOf("2", "3")
            )
        )
        assertFalse(
            PhysicalCameraDiscovery.isEligibleLogicalMultiCamera(
                setOf(backwardCompat),
                listOf("2", "3")
            )
        )
        assertFalse(
            PhysicalCameraDiscovery.isEligibleLogicalMultiCamera(
                setOf(backwardCompat, logicalCap),
                emptyList()
            )
        )
        assertFalse(
            PhysicalCameraDiscovery.isEligibleLogicalMultiCamera(
                null,
                listOf("2", "3")
            )
        )
    }

    @Test
    fun filterLogicalMultiCamerasProducesExpectedWhitelistAndDisplayName() {
        val logicalCap = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
        val backwardCompat = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE
        val candidates = listOf(
            PhysicalCameraDiscovery.CameraCapabilitySnapshot(
                cameraId = "0",
                availableCapabilities = setOf(backwardCompat, logicalCap),
                physicalCameraIds = listOf("2", "3")
            ),
            PhysicalCameraDiscovery.CameraCapabilitySnapshot(
                cameraId = "1",
                availableCapabilities = setOf(backwardCompat, logicalCap),
                physicalCameraIds = emptyList()
            ),
            PhysicalCameraDiscovery.CameraCapabilitySnapshot(
                cameraId = "4",
                availableCapabilities = setOf(backwardCompat),
                physicalCameraIds = listOf("5")
            )
        )

        val options = PhysicalCameraDiscovery.filterLogicalMultiCameras(candidates)

        assertEquals(1, options.size)
        assertEquals("0", options[0].cameraId)
        assertEquals(listOf("2", "3"), options[0].physicalCameraIds)
        assertEquals(
            "Camera 0 (Logical Multi-Cam: 2 Physicals: [2, 3])",
            options[0].displayName
        )
    }

    @Test
    fun buildCameraTargetsIncludesEveryLogicalCameraAndEachPhysicalSubCamera() {
        val snapshots = listOf(
            LogicalCameraSnapshot("0", listOf("2", "3")),
            LogicalCameraSnapshot("1", listOf("4")),
            LogicalCameraSnapshot("5", emptyList())
        )

        val targets = SweepPlanner.buildCameraTargets(snapshots)

        assertEquals(listOf("0", "2", "3", "1", "4", "5"), targets.map { it.cameraId })
        val logical0 = targets.first { it.cameraId == "0" && !it.isPhysical }
        assertEquals(listOf("2", "3"), logical0.physicalIds)
        val physical2 = targets.first { it.cameraId == "2" && it.isPhysical }
        assertEquals("0", physical2.parentLogicalId)
        assertEquals("0", physical2.openCameraId)
        assertTrue(targets.any { it.cameraId == "3" && it.isPhysical && it.parentLogicalId == "0" })
        assertTrue(targets.any { it.cameraId == "4" && it.isPhysical && it.parentLogicalId == "1" })
        assertTrue(targets.any { it.cameraId == "5" && !it.isPhysical })
    }

    @Test
    fun formatProbeSelectsLargestSupportedSizeAndHonorsApiLevels() {
        val sizesByFormat = mapOf(
            SweepFormat.JPEG to listOf(
                SweepSize(1920, 1080),
                SweepSize(4000, 3000),
                SweepSize(4000, 2250)
            ),
            SweepFormat.RAW_SENSOR to listOf(SweepSize(4000, 3000)),
            SweepFormat.JPEG_R to listOf(SweepSize(4096, 3072)),
            SweepFormat.HEIC to emptyList()
        )

        val api34 = SweepPlanner.probeFormats(sizesByFormat, SweepFormatScope.ALL.formats, 34)
        assertEquals(
            listOf(SweepFormat.JPEG, SweepFormat.RAW_SENSOR, SweepFormat.JPEG_R, SweepFormat.HEIC),
            api34.map { it.format }
        )
        assertTrue(api34[0].supported)
        assertEquals(SweepSize(4000, 3000), api34[0].maxSize)
        assertTrue(api34[1].supported)
        assertEquals(SweepSize(4000, 3000), api34[1].maxSize)
        assertTrue(api34[2].supported)
        assertEquals(SweepSize(4096, 3072), api34[2].maxSize)
        assertFalse(api34[3].supported)
        assertNotNull(api34[3].reason)

        val api33 = SweepPlanner.probeFormats(sizesByFormat, SweepFormatScope.ALL.formats, 33)
        assertFalse(api33[2].supported)
        assertTrue(api33[2].reason!!.contains("Requires API 34"))

        val heicSizes = mapOf(SweepFormat.HEIC to listOf(SweepSize(4000, 3000)))
        assertFalse(
            SweepPlanner.probeFormats(heicSizes, listOf(SweepFormat.HEIC), 28)[0].supported
        )
        val api29 = SweepPlanner.probeFormats(heicSizes, listOf(SweepFormat.HEIC), 29)
        assertTrue(api29[0].supported)
        assertEquals(SweepSize(4000, 3000), api29[0].maxSize)
    }

    @Test
    fun buildPlanCreatesOneItemPerCameraAndSelectedFormat() {
        val targets = listOf(
            SweepCameraTarget("0"),
            SweepCameraTarget("2", parentLogicalId = "0", isPhysical = true)
        )
        val probesByKey = targets.associate { target ->
            target.uniqueKey to SweepPlanner.probeFormats(
                mapOf(SweepFormat.RAW_SENSOR to listOf(SweepSize(4000, 3000))),
                SweepFormatScope.RAW_ONLY.formats,
                34
            )
        }

        val plan = SweepPlanner.buildPlan(targets, probesByKey)

        assertEquals(2, plan.size)
        assertEquals(listOf("0", "2"), plan.map { it.camera.cameraId })
        assertTrue(plan.all { it.format == SweepFormat.RAW_SENSOR })
        assertTrue(plan.all { it.probe.supported && it.probe.maxSize == SweepSize(4000, 3000) })
    }

    @Test
    fun qualityMathFlagsBlackGreenPinkAndSolidFramesAndPassesNormalFrame() {
        val black = SweepQuality.computeColorStats(IntArray(25) { 0xFF000000.toInt() })
        assertTrue(SweepQuality.evaluateColorStats(black)!!.contains("All-black"))

        val greenPixels = intArrayOf(
            0xFF00FF00.toInt(), 0xFF00C800.toInt(), 0xFF00E000.toInt(),
            0xFF00D200.toInt(), 0xFF00B400.toInt(), 0xFF00F000.toInt(),
            0xFF00DC00.toInt(), 0xFF00C800.toInt(), 0xFF00E600.toInt()
        )
        val green = SweepQuality.computeColorStats(greenPixels)
        assertTrue(SweepQuality.evaluateColorStats(green)!!.contains("Green"))

        val pinkPixels = intArrayOf(
            0xFFFF00FF.toInt(), 0xFFCC00CC.toInt(), 0xFFE000E0.toInt(),
            0xFFD200D2.toInt(), 0xFFB400B4.toInt(), 0xFFF000F0.toInt(),
            0xFFDC00DC.toInt(), 0xFFC800C8.toInt(), 0xFFE600E6.toInt()
        )
        val pink = SweepQuality.computeColorStats(pinkPixels)
        assertTrue(SweepQuality.evaluateColorStats(pink)!!.contains("Pink"))

        val solid = SweepQuality.computeColorStats(IntArray(25) { 0xFF808080.toInt() })
        assertTrue(SweepQuality.evaluateColorStats(solid)!!.contains("Solid-color"))

        val normalPixels = intArrayOf(
            0xFF203040.toInt(), 0xFF607080.toInt(), 0xFFA0B0C0.toInt(),
            0xFF405060.toInt(), 0xFF708090.toInt(), 0xFFB0C0D0.toInt(),
            0xFF506070.toInt(), 0xFF8090A0.toInt(), 0xFFC0D0E0.toInt()
        )
        val normal = SweepQuality.computeColorStats(normalPixels)
        assertNull(SweepQuality.evaluateColorStats(normal))
    }

    @Test
    fun rawQualityAcceptsTiffHeaderOrBayerLengthAndRejectsBadFiles() {
        val tiffLittle = byteArrayOf(0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00)
        val tiffBig = byteArrayOf(0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08)
        assertTrue(SweepQuality.hasValidTiffHeader(tiffLittle))
        assertTrue(SweepQuality.hasValidTiffHeader(tiffBig))
        assertFalse(SweepQuality.hasValidTiffHeader(byteArrayOf(0x00, 0x01, 0x02, 0x03)))

        val minBytes = 2L * 1024L * 1024L
        val dng = SweepQuality.evaluateRaw(minBytes + 1L, tiffLittle, 4000, 3000, minBytes)
        assertTrue(dng.passed)
        assertTrue(dng.note!!.contains("DNG/TIFF"))

        val bayer = SweepQuality.evaluateRaw(4000L * 3000L * 2L, byteArrayOf(0, 0, 0, 0), 4000, 3000, minBytes)
        assertTrue(bayer.passed)
        assertTrue(bayer.note!!.contains("Bayer"))

        val tooSmall = SweepQuality.evaluateRaw(1024L, tiffLittle, 4000, 3000, minBytes)
        assertFalse(tooSmall.passed)
        assertTrue(tooSmall.reason!!.contains("too small"))

        val invalid = SweepQuality.evaluateRaw(minBytes + 100L, byteArrayOf(0, 0, 0, 0), 4000, 3000, minBytes)
        assertFalse(invalid.passed)
        assertTrue(invalid.reason!!.contains("Invalid DNG/TIFF"))
    }

    @Test
    fun compatibilityMatrixIsWrittenToJsonHtmlAndSummary() {
        val publicRoot = tempFolder.newFolder("public")
        val fallbackRoot = tempFolder.newFolder("fallback")
        val manager = StressReportManager(
            publicRootProvider = { publicRoot },
            fallbackRootProvider = { fallbackRoot },
            deviceInfoProvider = { StressReportManager.DeviceInfo("Test Camera Phone", "Android 15 (API 35)") },
            timestampProvider = { 1_766_655_000_000L },
            logcatProvider = { "sample logcat" }
        )
        val session = manager.startReport("AllCamerasSweep", mapOf("formatScope" to "全部格式"))
        manager.recordCycle(
            session = session,
            cycle = 1,
            cameraId = "0",
            elapsedMs = 120L,
            isSuccess = true,
            operation = "JPEG 4000x3000"
        )
        manager.recordCompatibility(
            session,
            StressReportManager.CompatibilityMatrixRow(
                cameraId = "0",
                cameraKind = "LOGICAL",
                format = "JPEG",
                width = 4000,
                height = 3000,
                status = "PASS",
                elapsedMs = 120L,
                fileBytes = 4_500_000L,
                outputPath = "/tmp/cam0_jpeg.jpg",
                details = "meanLuma=100.00"
            )
        )
        manager.recordCompatibility(
            session,
            StressReportManager.CompatibilityMatrixRow(
                cameraId = "1",
                cameraKind = "LOGICAL",
                format = "HEIC",
                width = 0,
                height = 0,
                status = "UNSUPPORTED",
                elapsedMs = 0L,
                details = "No HEIC output sizes reported"
            )
        )

        val result = manager.finishReport(session)

        assertEquals(2, result.compatibilityMatrix.size)
        val json = JSONObject(result.reportJson.readText())
        val matrix = json.getJSONArray("compatibilityMatrix")
        assertEquals(2, matrix.length())
        assertEquals("PASS", matrix.getJSONObject(0).getString("status"))
        assertEquals(4000, matrix.getJSONObject(0).getInt("width"))
        assertEquals("UNSUPPORTED", matrix.getJSONObject(1).getString("status"))

        val html = result.reportHtml.readText()
        assertTrue(html.contains("Full-Camera Compatibility Matrix"))
        assertTrue(html.contains("UNSUPPORTED"))
        assertTrue(html.contains("cam0_jpeg.jpg"))

        val summary = result.summaryTxt.readText()
        assertTrue(summary.contains("Compatibility Matrix:"))
        assertTrue(summary.contains("HEIC"))
        assertTrue(summary.contains("UNSUPPORTED"))
    }
}