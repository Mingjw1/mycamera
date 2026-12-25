package com.mingjw.camera.core.stress

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StressReportManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fixedTimestamp = 1_766_655_000_000L

    private fun manager(
        publicRoot: File?,
        fallbackRoot: File?,
        logcat: String? = "12-25 17:30:00.000  1000  1000 I FlushStress: sample camera logcat\n"
    ) = StressReportManager(
        publicRootProvider = { publicRoot },
        fallbackRootProvider = { fallbackRoot },
        deviceInfoProvider = { StressReportManager.DeviceInfo("Lenovo ThinkPhone", "Android 15 (API 35)") },
        timestampProvider = { fixedTimestamp },
        logcatProvider = { logcat }
    )

    @Test
    fun reportJsonContainsCompleteFieldsForFailures() {
        val publicRoot = tempFolder.newFolder("public")
        val fallbackRoot = tempFolder.newFolder("fallback")
        val mgr = manager(publicRoot, fallbackRoot)

        val session = mgr.startReport(
            "CameraSwitchStress",
            mapOf(
                "cameraA" to "5",
                "cameraB" to "6",
                "cycles" to 2,
                "delayMs" to 500,
                "syncSwitch" to true
            )
        )
        mgr.recordCycle(session, cycle = 1, cameraId = "5", elapsedMs = 201, isSuccess = true)
        mgr.recordCycle(
            session,
            cycle = 2,
            cameraId = "6",
            elapsedMs = 412,
            isSuccess = false,
            errorMsg = "CameraDevice.StateCallback.onError: ERROR_CAMERA_DEVICE (4)",
            operation = "Open",
            detail = "dual switch"
        )

        val result = mgr.finishReport(session)

        assertEquals("CameraSwitchStress", result.testName)
        assertEquals(2, result.totalCycles)
        assertEquals(1, result.passed)
        assertEquals(1, result.failed)
        assertEquals("50.0%", result.successRate)
        assertEquals(306.5, result.avgElapsedMs, 0.01)
        assertEquals(412L, result.maxElapsedMs)
        assertEquals("FAILED", result.status)
        assertTrue(result.directory.isDirectory)
        assertTrue(result.directory.path.contains("MyCamera_Reports") || result.directory.parentFile == publicRoot)
        assertTrue(result.directory.name.endsWith("_CameraSwitchStress"))
        assertTrue(result.reportJson.isFile)
        assertTrue(result.reportHtml.isFile)
        assertTrue(result.summaryTxt.isFile)
        assertNotNull(result.failureLogcat)
        assertTrue(result.failureLogcat!!.isFile)

        val json = JSONObject(result.reportJson.readText())
        assertEquals("CameraSwitchStress", json.getString("testName"))
        assertTrue(json.getString("timestamp").isNotBlank())
        assertEquals("FAILED", json.getString("status"))
        assertEquals("Lenovo ThinkPhone", json.getString("deviceModel"))
        assertEquals("Android 15 (API 35)", json.getString("osVersion"))

        val config = json.getJSONObject("config")
        assertEquals("5", config.getString("cameraA"))
        assertEquals("6", config.getString("cameraB"))
        assertEquals(2, config.getInt("cycles"))
        assertEquals(500, config.getInt("delayMs"))
        assertTrue(config.getBoolean("syncSwitch"))

        val summary = json.getJSONObject("summary")
        assertEquals(2, summary.getInt("totalCycles"))
        assertEquals(1, summary.getInt("passed"))
        assertEquals(1, summary.getInt("failed"))
        assertEquals("50.0%", summary.getString("successRate"))
        assertEquals(306.5, summary.getDouble("avgOpenElapsedMs"), 0.01)
        assertEquals(412L, summary.getLong("maxOpenElapsedMs"))
        assertEquals(306.5, summary.getDouble("avgExecutionElapsedMs"), 0.01)
        assertEquals(412L, summary.getLong("maxExecutionElapsedMs"))
        assertTrue(summary.has("totalDurationMs"))

        val failures = json.getJSONArray("failures")
        assertEquals(1, failures.length())
        val failure = failures.getJSONObject(0)
        assertEquals(2, failure.getInt("cycle"))
        assertEquals("6", failure.getString("cameraId"))
        assertTrue(failure.getString("error").contains("ERROR_CAMERA_DEVICE"))

        val cycles = json.getJSONArray("cycles")
        assertEquals(2, cycles.length())
        assertEquals("Open", cycles.getJSONObject(1).getString("operation"))
        assertTrue(cycles.getJSONObject(0).getBoolean("isSuccess"))
        assertFalse(cycles.getJSONObject(1).getBoolean("isSuccess"))

        assertTrue(result.failureLogcat!!.readText().contains("FlushStress: sample camera logcat"))
        assertTrue(result.summaryTxt.readText().contains("Success rate: 50.0%"))
    }

    @Test
    fun htmlIsSelfContainedAndContainsPassStatusAndTimeline() {
        val publicRoot = tempFolder.newFolder("public-pass")
        val mgr = manager(publicRoot, tempFolder.newFolder("fallback-pass"))

        val session = mgr.startReport("VtsSessionStress", mapOf("cameraId" to "0", "cycles" to 2))
        mgr.recordCycle(session, 1, "0", 120, true)
        mgr.recordCycle(session, 2, "0", 95, true)
        val result = mgr.finishReport(session)

        assertEquals("PASSED", result.status)
        assertNull(result.failureLogcat)
        assertFalse(File(result.directory, "failure_logcat.txt").exists())

        val html = result.reportHtml.readText()
        assertTrue(html.contains("<!DOCTYPE html>"))
        assertTrue(html.contains("<style>"))
        assertTrue(html.contains("PASSED"))
        assertTrue(html.contains("Total Cycles"))
        assertTrue(html.contains("Success Rate"))
        assertTrue(html.contains("Cycle Execution Timeline"))
        assertTrue(html.contains("VtsSessionStress"))
        assertTrue(html.contains("120 ms"))
        assertFalse(html.contains("http://"))
        assertFalse(html.contains("https://"))
        assertFalse(html.contains("<script"))
    }

    @Test
    fun htmlEscapesFailureDetailsAndRendersFailureSection() {
        val mgr = manager(tempFolder.newFolder("public-fail"), tempFolder.newFolder("fallback-fail"))
        val session = mgr.startReport("FlushStress", mapOf("tag" to "TC3"))

        mgr.recordCycle(
            session,
            cycle = 7,
            cameraId = "0",
            elapsedMs = 33,
            isSuccess = false,
            errorMsg = "<script>alert('bad')</script> HAL flush timeout & camera_error=4"
        )
        val result = mgr.finishReport(session)

        val html = result.reportHtml.readText()
        assertTrue(html.contains("FAILURES DETECTED"))
        assertTrue(html.contains("Failure Details"))
        assertTrue(html.contains("HAL flush timeout &amp; camera_error=4"))
        assertFalse(html.contains("<script>alert('bad')</script>"))
        assertTrue(html.contains("&lt;script&gt;alert(&#39;bad&#39;)&lt;/script&gt;"))
    }

    @Test
    fun writesToPublicDirectoryWhenWritableAndCreatesUniqueSubdirectories() {
        val publicRoot = tempFolder.newFolder("public-writable")
        val fallbackRoot = tempFolder.newFolder("fallback-unused")
        val mgr = manager(publicRoot, fallbackRoot)

        val first = mgr.startReport("CameraSwitchStress", emptyMap())
        val second = mgr.startReport("CameraSwitchStress", emptyMap())

        assertTrue(first.usedPublicStorage)
        assertTrue(second.usedPublicStorage)
        assertEquals(publicRoot.canonicalFile, first.directory.parentFile!!.canonicalFile)
        assertEquals(publicRoot.canonicalFile, second.directory.parentFile!!.canonicalFile)
        assertTrue(first.directory.isDirectory)
        assertTrue(second.directory.isDirectory)
        assertFalse(first.directory == second.directory)
        assertTrue(second.directory.name.startsWith(first.directory.name))
    }

    @Test
    fun fallsBackToAppExternalFilesWhenPublicDirectoryIsNotWritable() {
        val notADirectory = tempFolder.newFile("public-is-a-file")
        val fallbackRoot = tempFolder.newFolder("fallback-writable")
        val mgr = manager(notADirectory, fallbackRoot)

        val session = mgr.startReport("FlushStress", mapOf("tag" to "TC1"))
        mgr.recordCycle(session, 1, "0", 10, true)
        val result = mgr.finishReport(session)

        assertFalse(result.usedPublicStorage)
        assertEquals(fallbackRoot.canonicalFile, result.directory.parentFile!!.canonicalFile)
        assertTrue(result.reportJson.isFile)
        assertTrue(result.reportHtml.isFile)
        assertTrue(result.summaryTxt.isFile)
    }

    @Test
    fun abortedReportIsMarkedAsAbortedAndStillCapturesLogcat() {
        val publicRoot = tempFolder.newFolder("public-abort")
        val mgr = manager(publicRoot, tempFolder.newFolder("fallback-abort"), logcat = "abort logcat")

        val session = mgr.startReport("VtsSessionStress", mapOf("cycles" to 10))
        mgr.recordCycle(session, 1, "0", 50, true)
        val result = mgr.finishReport(session, aborted = true, abortReason = "Manually stopped")

        assertEquals("ABORTED", result.status)
        assertTrue(result.aborted)
        assertEquals("Manually stopped", result.abortReason)
        assertNotNull(result.failureLogcat)
        assertTrue(result.failureLogcat!!.readText().contains("abort logcat"))
        assertTrue(result.reportHtml.readText().contains("ABORTED"))
        assertTrue(result.summaryTxt.readText().contains("TEST ABORTED"))
        val json = JSONObject(result.reportJson.readText())
        assertTrue(json.getBoolean("aborted"))
        assertEquals("Manually stopped", json.getString("abortReason"))
    }

    @Test
    fun sessionAndActiveSessionRecordCycleOverloadsWork() {
        val mgr = manager(tempFolder.newFolder("public-overloads"), tempFolder.newFolder("fallback-overloads"))
        val session = mgr.startReport("OverloadCheck", mapOf("cycles" to 2))
        session.recordCycle(1, "0", 11, true)
        mgr.recordCycle(2, "0", 22, false, "second cycle failed")

        val result = mgr.finishReport(session)

        assertEquals(2, result.totalCycles)
        assertEquals(1, result.passed)
        assertEquals(1, result.failed)
        assertEquals("second cycle failed", result.failures.single().errorMsg)
    }

    @Test
    fun reportWithoutFailuresOmitsFailureArrayAndFailureLogcat() {
        val mgr = manager(tempFolder.newFolder("public-clean"), tempFolder.newFolder("fallback-clean"))
        val session = mgr.startReport("CleanRun", mapOf("cycles" to 1))
        mgr.recordCycle(session, 1, "0", 10, true)
        val result = mgr.finishReport(session)
        val json = JSONObject(result.reportJson.readText())
        val failures: JSONArray = json.getJSONArray("failures")
        assertEquals(0, failures.length())
        assertNull(result.failureLogcat)
    }
}
