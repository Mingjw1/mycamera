package com.mingjw.camera.core.stress

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Persists embedded stress-test results into a public, user-visible report directory.
 *
 * Default location:
 *   /sdcard/Documents/MyCamera_Reports/<yyyyMMdd_HHmmss>_<testName>/
 *
 * If the public directory cannot be created or written (for example scoped storage on newer
 * Android releases or missing legacy storage permission), the manager falls back to
 * context.getExternalFilesDir("reports") so a test run never loses its report.
 */
class StressReportManager(
    private val publicRootProvider: () -> File?,
    private val fallbackRootProvider: () -> File?,
    private val deviceInfoProvider: () -> DeviceInfo = { DeviceInfo.current() },
    private val timestampProvider: () -> Long = { System.currentTimeMillis() },
    private val logcatProvider: () -> String? = { captureLogcat() }
) {
    @Volatile
    private var activeSession: ReportSession? = null
    constructor(context: Context) : this(
        publicRootProvider = { defaultPublicReportsRoot() },
        fallbackRootProvider = {
            context.getExternalFilesDir("reports") ?: File(context.filesDir, "reports")
        },
        deviceInfoProvider = { DeviceInfo.current() },
        timestampProvider = { System.currentTimeMillis() },
        logcatProvider = { captureLogcat() }
    )

    enum class ShareMode {
        /** Share only report.html as text/html. */
        HTML_ONLY,

        /** Share all generated report artifacts through ACTION_SEND_MULTIPLE. */
        REPORT_BUNDLE
    }

    data class DeviceInfo(val model: String, val osVersion: String) {
        companion object {
            fun current(): DeviceInfo {
                val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
                val rawModel = Build.MODEL?.trim().orEmpty().ifEmpty { "Unknown device" }
                val model = if (manufacturer.isNotEmpty() &&
                    !rawModel.startsWith(manufacturer, ignoreCase = true)
                ) {
                    "$manufacturer $rawModel"
                } else {
                    rawModel
                }
                val release = Build.VERSION.RELEASE?.trim().orEmpty().ifEmpty { "?" }
                return DeviceInfo(model, "Android $release (API ${Build.VERSION.SDK_INT})")
            }
        }
    }

    data class CycleRecord(
        val cycle: Int,
        val cameraId: String,
        val elapsedMs: Long,
        val isSuccess: Boolean,
        val errorMsg: String? = null,
        val operation: String? = null,
        val detail: String? = null
    )

    data class CompatibilityMatrixRow(
        val cameraId: String,
        val cameraKind: String,
        val format: String,
        val width: Int,
        val height: Int,
        val status: String,
        val elapsedMs: Long,
        val fileBytes: Long = 0L,
        val outputPath: String? = null,
        val details: String? = null
    )

    data class ReportSession(
        val testName: String,
        val timestamp: String,
        val directory: File,
        val config: Map<String, Any?>,
        val deviceInfo: DeviceInfo,
        val startedAtMillis: Long,
        val usedPublicStorage: Boolean,
        internal val cycles: MutableList<CycleRecord> = mutableListOf(),
        internal val compatibilityRows: MutableList<CompatibilityMatrixRow> = mutableListOf(),
        internal var finished: Boolean = false,
        internal var cachedResult: ReportResult? = null,
        internal val lock: Any = Any()
    ) {
        /** Convenience overload matching the report-session API described in the design spec. */
        fun recordCycle(
            cycle: Int,
            cameraId: String,
            elapsedMs: Long,
            isSuccess: Boolean,
            errorMsg: String? = null,
            operation: String? = null,
            detail: String? = null
        ) {
            synchronized(lock) {
                if (finished) return
                cycles.add(
                    CycleRecord(
                        cycle = cycle,
                        cameraId = cameraId,
                        elapsedMs = elapsedMs.coerceAtLeast(0L),
                        isSuccess = isSuccess,
                        errorMsg = errorMsg?.takeIf { it.isNotBlank() },
                        operation = operation?.takeIf { it.isNotBlank() },
                        detail = detail?.takeIf { it.isNotBlank() }
                    )
                )
            }
        }

        fun recordCompatibility(row: CompatibilityMatrixRow) {
            synchronized(lock) {
                if (finished) return
                compatibilityRows.add(row)
            }
        }
    }

    data class ReportResult(
        val testName: String,
        val timestamp: String,
        val directory: File,
        val reportJson: File,
        val reportHtml: File,
        val summaryTxt: File,
        val failureLogcat: File?,
        val deviceInfo: DeviceInfo,
        val config: Map<String, Any?>,
        val cycles: List<CycleRecord>,
        val totalCycles: Int,
        val passed: Int,
        val failed: Int,
        val successRate: String,
        val avgElapsedMs: Double,
        val maxElapsedMs: Long,
        val totalDurationMs: Long,
        val failures: List<CycleRecord>,
        val status: String,
        val aborted: Boolean,
        val abortReason: String?,
        val usedPublicStorage: Boolean,
        val compatibilityMatrix: List<CompatibilityMatrixRow> = emptyList()
    )

    /**
     * Creates a new timestamped report directory and starts collecting cycles.
     * The public root is used when writable; otherwise the app-specific external fallback is used.
     */
    fun startReport(
        testName: String,
        configSummary: Map<String, Any?> = emptyMap()
    ): ReportSession {
        val now = timestampProvider()
        val (root, usedPublic) = resolveWritableRoot()
        val safeTestName = sanitizeTestName(testName)
        val dirTimestamp = formatTimestamp(now, "yyyyMMdd_HHmmss")
        val directory = createUniqueDirectory(root, "${dirTimestamp}_$safeTestName")

        val session = ReportSession(
            testName = testName,
            timestamp = formatTimestamp(now, "yyyy-MM-dd HH:mm:ss"),
            directory = directory,
            config = configSummary.toMap(),
            deviceInfo = deviceInfoProvider(),
            startedAtMillis = now,
            usedPublicStorage = usedPublic
        )
        activeSession = session
        return session
    }

    /**
     * Records a cycle on the most recently started report session. Kept for callers that follow
     * the short [startReport] -> recordCycle -> [finishReport] flow without threading the session.
     */
    fun recordCycle(
        cycle: Int,
        cameraId: String,
        elapsedMs: Long,
        isSuccess: Boolean,
        errorMsg: String? = null
    ) {
        activeSession?.recordCycle(cycle, cameraId, elapsedMs, isSuccess, errorMsg)
    }

    /**
     * Records one cycle. For switch/session tests [cameraId] is the camera id; for flush tests it is
     * the target camera while [operation] can describe the preset or action.
     */
    fun recordCycle(
        session: ReportSession,
        cycle: Int,
        cameraId: String,
        elapsedMs: Long,
        isSuccess: Boolean,
        errorMsg: String? = null,
        operation: String? = null,
        detail: String? = null
    ) {
        session.recordCycle(cycle, cameraId, elapsedMs, isSuccess, errorMsg, operation, detail)
    }

    /** Records one row of a full-camera/format compatibility matrix for sweep-style reports. */
    fun recordCompatibility(session: ReportSession, row: CompatibilityMatrixRow) {
        session.recordCompatibility(row)
    }

    /**
     * Writes report.json, report.html, summary.txt and, when there are failures or the run was
     * aborted, failure_logcat.txt. Safe to call more than once for the same session.
     */
    fun finishReport(
        session: ReportSession,
        aborted: Boolean = false,
        abortReason: String? = null
    ): ReportResult {
        synchronized(session.lock) {
            session.cachedResult?.let { return it }

            val records = session.cycles.toList()
            val total = records.size
            val passed = records.count { it.isSuccess }
            val failed = total - passed
            val failures = records.filter { !it.isSuccess }
            val successRateValue = if (total > 0) passed * 100.0 / total else 0.0
            val successRate = String.format(Locale.US, "%.1f%%", successRateValue)
            val rawAvg = if (total > 0) records.sumOf { it.elapsedMs }.toDouble() / total else 0.0
            val avgElapsed = (rawAvg * 10.0).roundToInt() / 10.0
            val maxElapsed = records.maxOfOrNull { it.elapsedMs } ?: 0L
            val totalDurationMs = (timestampProvider() - session.startedAtMillis).coerceAtLeast(0L)
            val status = when {
                aborted -> "ABORTED"
                total == 0 -> "FAILED"
                failed == 0 -> "PASSED"
                else -> "FAILED"
            }

            val reportJson = File(session.directory, REPORT_JSON)
            val reportHtml = File(session.directory, REPORT_HTML)
            val summaryTxt = File(session.directory, REPORT_SUMMARY)
            var failureLogcat: File? = null

            if (failed > 0 || aborted) {
                val logFile = File(session.directory, REPORT_LOGCAT)
                val logText = try {
                    logcatProvider()?.trim().orEmpty().ifEmpty { "No logcat output was captured." }
                } catch (t: Throwable) {
                    "Failed to capture logcat: ${t.javaClass.simpleName}: ${t.message}"
                }
                logFile.writeText(
                    buildString {
                        appendLine("MyCamera Stress Lab - failure logcat")
                        appendLine("Test: ${session.testName}")
                        appendLine("Command: logcat -d -t 1500")
                        appendLine("Captured at: ${formatTimestamp(timestampProvider(), "yyyy-MM-dd HH:mm:ss")}")
                        appendLine("=".repeat(72))
                        appendLine(logText)
                    },
                    Charsets.UTF_8
                )
                failureLogcat = logFile
            }

            val result = ReportResult(
                testName = session.testName,
                timestamp = session.timestamp,
                directory = session.directory,
                reportJson = reportJson,
                reportHtml = reportHtml,
                summaryTxt = summaryTxt,
                failureLogcat = failureLogcat,
                deviceInfo = session.deviceInfo,
                config = session.config,
                cycles = records,
                totalCycles = total,
                passed = passed,
                failed = failed,
                successRate = successRate,
                avgElapsedMs = avgElapsed,
                maxElapsedMs = maxElapsed,
                totalDurationMs = totalDurationMs,
                failures = failures,
                status = status,
                aborted = aborted,
                abortReason = abortReason?.takeIf { it.isNotBlank() },
                usedPublicStorage = session.usedPublicStorage,
                compatibilityMatrix = session.compatibilityRows.toList()
            )
            reportJson.writeText(buildJson(result), Charsets.UTF_8)
            reportHtml.writeText(buildHtml(result), Charsets.UTF_8)
            summaryTxt.writeText(buildSummary(result), Charsets.UTF_8)

            session.finished = true
            session.cachedResult = result
            if (activeSession === session) activeSession = null
            return result
        }
    }

    // ---------- Sharing / opening helpers ----------

    /** Builds a system share intent for either report.html alone or the complete report bundle. */
    fun createShareIntent(
        context: Context,
        result: ReportResult,
        mode: ShareMode = ShareMode.REPORT_BUNDLE
    ): Intent {
        val authority = "${context.packageName}.fileprovider"
        val files = when (mode) {
            ShareMode.HTML_ONLY -> listOf(result.reportHtml)
            ShareMode.REPORT_BUNDLE -> listOfNotNull(
                result.reportHtml.takeIf { it.isFile },
                result.reportJson.takeIf { it.isFile },
                result.summaryTxt.takeIf { it.isFile },
                result.failureLogcat?.takeIf { it.isFile }
            )
        }
        require(files.isNotEmpty()) { "No report files are available to share" }
        val uris = files.map { FileProvider.getUriForFile(context, authority, it) }
        val subject = "MyCamera stress report: ${result.testName} (${result.status})"
        val text = "MyCamera stress report · ${result.testName} · ${result.status} · ${result.successRate}"

        val intent = if (mode == ShareMode.HTML_ONLY || uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = if (mode == ShareMode.HTML_ONLY) "text/html" else "*/*"
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        }
        intent.putExtra(Intent.EXTRA_SUBJECT, subject)
        intent.putExtra(Intent.EXTRA_TEXT, text)
        intent.clipData = ClipData.newUri(context.contentResolver, "MyCamera stress reports", uris.first()).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return intent
    }

    fun createHtmlShareIntent(context: Context, result: ReportResult): Intent =
        createShareIntent(context, result, ShareMode.HTML_ONLY)

    fun createReportBundleShareIntent(context: Context, result: ReportResult): Intent =
        createShareIntent(context, result, ShareMode.REPORT_BUNDLE)

    /** Launches the system share sheet for the report bundle. */
    fun shareReport(
        context: Context,
        result: ReportResult,
        mode: ShareMode = ShareMode.REPORT_BUNDLE
    ) {
        val share = createShareIntent(context, result, mode)
        val chooser = Intent.createChooser(share, "Share stress test report")
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    /** Opens report.html in a browser using a FileProvider content URI. */
    fun createOpenHtmlIntent(context: Context, result: ReportResult): Intent {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, result.reportHtml)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "text/html")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Opens the report directory in the system DocumentsUI/Files app when the report lives in
     * public Documents. On devices whose file manager cannot open a directory URI (or when the
     * report is in app-specific fallback storage), report.html is opened instead.
     */
    fun createOpenDirectoryIntent(context: Context, result: ReportResult): Intent {
        try {
            val publicRoot = defaultPublicReportsRoot()?.canonicalFile
            val dir = result.directory.canonicalFile
            if (publicRoot != null && dir.path.startsWith(publicRoot.path + File.separator)) {
                val externalRoot = Environment.getExternalStorageDirectory().canonicalFile
                val relative = dir.relativeTo(externalRoot).invariantSeparatorsPath
                val documentUri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:$relative"
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(documentUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intent.resolveActivity(context.packageManager) != null) return intent
            }
        } catch (_: Throwable) {
            // Fall through to report.html; content-URI directory browsing is not standard.
        }
        return createOpenHtmlIntent(context, result)
    }

    // ---------- Storage ----------

    private fun resolveWritableRoot(): Pair<File, Boolean> {
        val public = try {
            publicRootProvider()
        } catch (_: Throwable) {
            null
        }
        if (public != null && ensureWritableDirectory(public)) {
            return public to true
        }

        val fallback = try {
            fallbackRootProvider()
        } catch (_: Throwable) {
            null
        }
        if (fallback != null && ensureWritableDirectory(fallback)) {
            return fallback to false
        }
        throw IOException(
            "No writable report directory. Public=${public?.absolutePath ?: "null"}, " +
                "fallback=${fallback?.absolutePath ?: "null"}"
        )
    }

    private fun ensureWritableDirectory(dir: File): Boolean = try {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            false
        } else if (!dir.isDirectory) {
            false
        } else {
            val probe = File(dir, ".mycamera_write_test_${System.nanoTime()}")
            probe.writeText("ok", Charsets.UTF_8)
            probe.delete()
            true
        }
    } catch (_: Throwable) {
        false
    }

    private fun createUniqueDirectory(root: File, baseName: String): File {
        var candidate = File(root, baseName)
        var suffix = 2
        while (candidate.exists()) {
            candidate = File(root, "${baseName}_$suffix")
            suffix++
        }
        if (!candidate.mkdirs() && !candidate.isDirectory) {
            throw IOException("Failed to create report directory: ${candidate.absolutePath}")
        }
        return candidate
    }

    private fun sanitizeTestName(raw: String): String {
        val sanitized = raw.trim()
            .map { ch -> if (ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.') ch else '_' }
            .joinToString("")
            .trim('_', '.')
            .take(60)
        return sanitized.ifEmpty { "StressTest" }
    }

    private fun formatTimestamp(epochMs: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(epochMs))

    // ---------- JSON ----------

    private fun buildJson(result: ReportResult): String = buildString {
        append("{\n")
        append("  \"testName\": ").append(jsonString(result.testName)).append(",\n")
        append("  \"timestamp\": ").append(jsonString(result.timestamp)).append(",\n")
        append("  \"status\": ").append(jsonString(result.status)).append(",\n")
        append("  \"aborted\": ").append(result.aborted).append(",\n")
        append("  \"abortReason\": ").append(result.abortReason?.let(::jsonString) ?: "null").append(",\n")
        append("  \"deviceModel\": ").append(jsonString(result.deviceInfo.model)).append(",\n")
        append("  \"osVersion\": ").append(jsonString(result.deviceInfo.osVersion)).append(",\n")
        append("  \"reportDirectory\": ").append(jsonString(result.directory.absolutePath)).append(",\n")
        append("  \"config\": ").append(jsonValue(result.config, 1)).append(",\n")
        append("  \"summary\": {\n")
        append("    \"totalCycles\": ").append(result.totalCycles).append(",\n")
        append("    \"passed\": ").append(result.passed).append(",\n")
        append("    \"failed\": ").append(result.failed).append(",\n")
        append("    \"successRate\": ").append(jsonString(result.successRate)).append(",\n")
        append("    \"avgOpenElapsedMs\": ").append(jsonNumber(result.avgElapsedMs)).append(",\n")
        append("    \"maxOpenElapsedMs\": ").append(result.maxElapsedMs).append(",\n")
        append("    \"avgExecutionElapsedMs\": ").append(jsonNumber(result.avgElapsedMs)).append(",\n")
        append("    \"maxExecutionElapsedMs\": ").append(result.maxElapsedMs).append(",\n")
        append("    \"totalDurationMs\": ").append(result.totalDurationMs).append("\n")
        append("  },\n")
        append("  \"failures\": [")
        result.failures.forEachIndexed { index, failure ->
            if (index > 0) append(",")
            append("\n    {")
            append("\"cycle\": ").append(failure.cycle).append(", ")
            append("\"cameraId\": ").append(jsonString(failure.cameraId)).append(", ")
            append("\"elapsedMs\": ").append(failure.elapsedMs).append(", ")
            append("\"error\": ").append(jsonString(failure.errorMsg ?: "")).append(", ")
            append("\"operation\": ").append(failure.operation?.let(::jsonString) ?: "null").append(", ")
            append("\"detail\": ").append(failure.detail?.let(::jsonString) ?: "null")
            append("}")
        }
        if (result.failures.isNotEmpty()) append("\n  ")
        append("],\n")
        append("  \"cycles\": [")
        result.cycles.forEachIndexed { index, cycle ->
            if (index > 0) append(",")
            append("\n    {")
            append("\"cycle\": ").append(cycle.cycle).append(", ")
            append("\"cameraId\": ").append(jsonString(cycle.cameraId)).append(", ")
            append("\"elapsedMs\": ").append(cycle.elapsedMs).append(", ")
            append("\"isSuccess\": ").append(cycle.isSuccess).append(", ")
            append("\"error\": ").append(cycle.errorMsg?.let(::jsonString) ?: "null").append(", ")
            append("\"operation\": ").append(cycle.operation?.let(::jsonString) ?: "null").append(", ")
            append("\"detail\": ").append(cycle.detail?.let(::jsonString) ?: "null")
            append("}")
        }
        if (result.cycles.isNotEmpty()) append("\n  ")
        append("],\n")
        append("  \"compatibilityMatrix\": [")
        result.compatibilityMatrix.forEachIndexed { index, row ->
            if (index > 0) append(",")
            append("\n    {")
            append("\"cameraId\": ").append(jsonString(row.cameraId)).append(", ")
            append("\"cameraKind\": ").append(jsonString(row.cameraKind)).append(", ")
            append("\"format\": ").append(jsonString(row.format)).append(", ")
            append("\"width\": ").append(row.width).append(", ")
            append("\"height\": ").append(row.height).append(", ")
            append("\"status\": ").append(jsonString(row.status)).append(", ")
            append("\"elapsedMs\": ").append(row.elapsedMs).append(", ")
            append("\"fileBytes\": ").append(row.fileBytes).append(", ")
            append("\"outputPath\": ").append(row.outputPath?.let(::jsonString) ?: "null").append(", ")
            append("\"details\": ").append(row.details?.let(::jsonString) ?: "null")
            append("}")
        }
        if (result.compatibilityMatrix.isNotEmpty()) append("\n  ")
        append("]\n")
        append("}\n")
    }

    private fun jsonValue(value: Any?, indent: Int): String = when (value) {
        null -> "null"
        is String -> jsonString(value)
        is Char -> jsonString(value.toString())
        is Boolean -> value.toString()
        is Byte, is Short, is Int, is Long -> value.toString()
        is Float -> jsonNumber(value.toDouble())
        is Double -> jsonNumber(value)
        is Enum<*> -> jsonString(value.name)
        is Map<*, *> -> {
            if (value.isEmpty()) {
                "{}"
            } else {
                val childIndent = "  ".repeat(indent + 1)
                val closeIndent = "  ".repeat(indent)
                buildString {
                    append("{\n")
                    value.entries.forEachIndexed { index, entry ->
                        append(childIndent).append(jsonString(entry.key?.toString() ?: "null"))
                        append(": ").append(jsonValue(entry.value, indent + 1))
                        if (index < value.size - 1) append(",")
                        append("\n")
                    }
                    append(closeIndent).append("}")
                }
            }
        }
        is Iterable<*> -> {
            val items = value.toList()
            if (items.isEmpty()) {
                "[]"
            } else {
                val childIndent = "  ".repeat(indent + 1)
                val closeIndent = "  ".repeat(indent)
                buildString {
                    append("[\n")
                    items.forEachIndexed { index, item ->
                        append(childIndent).append(jsonValue(item, indent + 1))
                        if (index < items.size - 1) append(",")
                        append("\n")
                    }
                    append(closeIndent).append("]")
                }
            }
        }
        is Array<*> -> jsonValue(value.toList(), indent)
        is IntArray -> jsonValue(value.toList(), indent)
        is LongArray -> jsonValue(value.toList(), indent)
        else -> jsonString(value.toString())
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private fun jsonNumber(value: Double): String {
        if (!value.isFinite()) return "0"
        return if (value == Math.rint(value) && abs(value) < 1e15) {
            value.toLong().toString()
        } else {
            value.toString()
        }
    }

    // ---------- HTML ----------

    private fun buildHtml(result: ReportResult): String {
        val isPass = result.status == "PASSED"
        val isAborted = result.status == "ABORTED"
        val statusClass = if (isPass) "pass" else "fail"
        val badgeText = when {
            isPass -> "PASSED"
            isAborted -> "ABORTED"
            else -> "FAILED"
        }
        val headline = when {
            isPass -> "ALL CYCLES PASSED"
            isAborted -> "TEST ABORTED"
            else -> "FAILURES DETECTED"
        }
        val statusDescription = when {
            isPass -> "All ${result.totalCycles} recorded cycles completed successfully."
            isAborted -> buildString {
                append(result.abortReason ?: "The stress test was stopped before completion.")
                append(" · ${result.passed}/${result.totalCycles} recorded cycles passed.")
            }
            else -> "${result.failed} of ${result.totalCycles} cycles failed. Review the failure details below."
        }
        val maxElapsed = result.maxElapsedMs.coerceAtLeast(1L)
        val generatedAt = formatTimestamp(System.currentTimeMillis(), "yyyy-MM-dd HH:mm:ss")
        val css = """
            :root {
              color-scheme: dark;
              --bg: #0b1016;
              --panel: #131b25;
              --panel-2: #182331;
              --line: #26364a;
              --text: #eaf1f8;
              --muted: #9fb0c3;
              --green: #19c37d;
              --green-soft: rgba(25, 195, 125, .14);
              --red: #ff5d5d;
              --red-soft: rgba(255, 93, 93, .14);
            }
            * { box-sizing: border-box; }
            html, body { margin: 0; padding: 0; background: var(--bg); color: var(--text); }
            body {
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif;
              line-height: 1.5;
              -webkit-font-smoothing: antialiased;
            }
            .wrap { width: min(1180px, 100%); margin: 0 auto; padding: 24px 16px 48px; }
            .eyebrow { color: var(--green); font-size: 12px; font-weight: 700; letter-spacing: .12em; text-transform: uppercase; }
            h1 { margin: 6px 0 4px; font-size: clamp(24px, 4vw, 38px); line-height: 1.15; }
            h2 { margin: 0 0 8px; font-size: 20px; }
            h3 { margin: 0 0 10px; font-size: 16px; }
            p { margin: 0; color: var(--muted); }
            .meta { display: flex; flex-wrap: wrap; gap: 8px 18px; margin-top: 10px; color: var(--muted); font-size: 13px; }
            .banner {
              display: flex; align-items: center; gap: 16px; margin: 20px 0;
              padding: 18px 20px; border-radius: 16px; border: 1px solid;
            }
            .banner.pass { background: linear-gradient(135deg, var(--green-soft), rgba(25,195,125,.04)); border-color: rgba(25,195,125,.55); }
            .banner.fail { background: linear-gradient(135deg, var(--red-soft), rgba(255,93,93,.04)); border-color: rgba(255,93,93,.55); }
            .banner-icon { width: 46px; height: 46px; flex: 0 0 46px; display: grid; place-items: center; border-radius: 50%; }
            .banner.pass .banner-icon { background: var(--green); color: #052317; }
            .banner.fail .banner-icon { background: var(--red); color: #2c0707; }
            .banner-icon svg { width: 26px; height: 26px; display: block; }
            .badge {
              display: inline-flex; align-items: center; gap: 6px; padding: 3px 10px; border-radius: 999px;
              font-size: 11px; font-weight: 800; letter-spacing: .08em; margin-bottom: 6px;
            }
            .pass .badge { background: var(--green); color: #052317; }
            .fail .badge { background: var(--red); color: #2c0707; }
            .metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(148px, 1fr)); gap: 12px; margin: 16px 0; }
            .metric { background: var(--panel); border: 1px solid var(--line); border-radius: 14px; padding: 14px; }
            .metric .label { color: var(--muted); font-size: 11px; text-transform: uppercase; letter-spacing: .07em; font-weight: 700; }
            .metric .value { margin-top: 5px; font-size: 24px; font-weight: 750; font-variant-numeric: tabular-nums; }
            .metric .sub { color: var(--muted); font-size: 11px; margin-top: 2px; }
            .metric.good .value { color: var(--green); }
            .metric.bad .value { color: var(--red); }
            .section { background: var(--panel); border: 1px solid var(--line); border-radius: 16px; padding: 18px; margin-top: 16px; }
            .config-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 8px 16px; }
            .config-item { display: flex; justify-content: space-between; gap: 12px; padding: 8px 10px; background: var(--panel-2); border-radius: 9px; }
            .config-key { color: var(--muted); font-size: 12px; overflow-wrap: anywhere; }
            .config-val { font-size: 12px; font-weight: 650; text-align: right; overflow-wrap: anywhere; }
            .table-wrap { overflow-x: auto; border: 1px solid var(--line); border-radius: 12px; }
            table { width: 100%; border-collapse: collapse; min-width: 720px; font-size: 13px; }
            th {
              text-align: left; padding: 10px 12px; background: var(--panel-2); color: var(--muted);
              font-size: 11px; letter-spacing: .06em; text-transform: uppercase; border-bottom: 1px solid var(--line);
            }
            td { padding: 10px 12px; border-bottom: 1px solid rgba(38,54,74,.7); vertical-align: top; }
            tr:last-child td { border-bottom: 0; }
            tr.row-fail td { background: rgba(255,93,93,.055); }
            tr.row-unsupported td { background: rgba(240,180,41,.055); }
            .pill { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 10px; font-weight: 800; letter-spacing: .05em; }
            .pill.pass { color: #062317; background: var(--green); }
            .pill.fail { color: #2c0707; background: var(--red); }
            .pill.unsupported { color: #2a1a00; background: #f0b429; }
            .time-cell { min-width: 136px; font-variant-numeric: tabular-nums; }
            .bar { height: 5px; margin-top: 5px; border-radius: 99px; background: #223044; overflow: hidden; }
            .bar > span { display: block; height: 100%; border-radius: 99px; background: var(--green); }
            .row-fail .bar > span { background: var(--red); }
            .detail { color: var(--muted); font-size: 12px; overflow-wrap: anywhere; }
            .failure-list { display: grid; gap: 10px; }
            details.failure { border: 1px solid rgba(255,93,93,.35); background: rgba(255,93,93,.06); border-radius: 12px; overflow: hidden; }
            details.failure summary { cursor: pointer; padding: 12px 14px; font-weight: 650; }
            details.failure pre {
              margin: 0; padding: 14px; background: #0c131c; color: #ffd6d6; border-top: 1px solid rgba(255,93,93,.25);
              white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px;
            }
            .empty { color: var(--muted); padding: 10px 2px; }
            .footer { color: var(--muted); font-size: 11px; margin-top: 18px; overflow-wrap: anywhere; }
            @media (max-width: 640px) {
              .wrap { padding: 16px 12px 34px; }
              .banner { align-items: flex-start; padding: 14px; }
              .section { padding: 14px; }
              .metric .value { font-size: 20px; }
            }
        """.trimIndent()

        val html = buildString {
            appendLine("<!DOCTYPE html>")
            appendLine("<html lang=\"en\">")
            appendLine("<head>")
            appendLine("<meta charset=\"utf-8\">")
            appendLine("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
            appendLine("<title>MyCamera Stress Report · ${htmlEscape(result.testName)} · $badgeText</title>")
            appendLine("<style>")
            appendLine(css)
            appendLine("</style>")
            appendLine("</head>")
            appendLine("<body>")
            appendLine("<main class=\"wrap\">")
            appendLine("<header>")
            appendLine("  <div class=\"eyebrow\">MyCamera · Reliability &amp; Stress Lab</div>")
            appendLine("  <h1>${htmlEscape(result.testName)}</h1>")
            appendLine("  <div class=\"meta\">")
            appendLine("    <span>🗓 ${htmlEscape(result.timestamp)}</span>")
            appendLine("    <span>📱 ${htmlEscape(result.deviceInfo.model)}</span>")
            appendLine("    <span>🤖 ${htmlEscape(result.deviceInfo.osVersion)}</span>")
            appendLine("  </div>")
            appendLine("</header>")
            appendLine("<section class=\"banner $statusClass\">")
            appendLine("  <div class=\"banner-icon\">")
            if (isPass) {
                appendLine("    <svg viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"3\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\"><path d=\"M5 12.5l4.2 4.2L19 7\"/></svg>")
            } else {
                appendLine("    <svg viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" stroke-width=\"3\" stroke-linecap=\"round\" stroke-linejoin=\"round\" aria-hidden=\"true\"><path d=\"M12 7v6\"/><circle cx=\"12\" cy=\"17.5\" r=\"1\"/></svg>")
            }
            appendLine("  </div>")
            appendLine("  <div>")
            appendLine("    <span class=\"badge\">$badgeText</span>")
            appendLine("    <h2>$headline</h2>")
            appendLine("    <p>${htmlEscape(statusDescription)}</p>")
            appendLine("  </div>")
            appendLine("</section>")
            appendLine("<section class=\"metrics\" aria-label=\"Key metrics\">")
            appendLine("  <div class=\"metric\"><div class=\"label\">Total Cycles</div><div class=\"value\">${result.totalCycles}</div><div class=\"sub\">recorded executions</div></div>")
            appendLine("  <div class=\"metric good\"><div class=\"label\">Passed</div><div class=\"value\">${result.passed}</div><div class=\"sub\">successful cycles</div></div>")
            appendLine("  <div class=\"metric ${if (result.failed > 0) "bad" else ""}\"><div class=\"label\">Failed</div><div class=\"value\">${result.failed}</div><div class=\"sub\">failed cycles</div></div>")
            appendLine("  <div class=\"metric ${if (isPass) "good" else "bad"}\"><div class=\"label\">Success Rate</div><div class=\"value\">${htmlEscape(result.successRate)}</div><div class=\"sub\">${result.passed}/${result.totalCycles} cycles</div></div>")
            appendLine("  <div class=\"metric\"><div class=\"label\">Avg Open / Cycle</div><div class=\"value\">${formatMs(result.avgElapsedMs)}</div><div class=\"sub\">mean execution time</div></div>")
            appendLine("  <div class=\"metric\"><div class=\"label\">Max Open / Cycle</div><div class=\"value\">${result.maxElapsedMs} ms</div><div class=\"sub\">slowest execution</div></div>")
            appendLine("  <div class=\"metric\"><div class=\"label\">Wall Duration</div><div class=\"value\">${formatDuration(result.totalDurationMs)}</div><div class=\"sub\">${result.totalDurationMs} ms</div></div>")
            appendLine("</section>")

            appendLine("<section class=\"section\">")
            appendLine("  <h3>Configuration</h3>")
            if (result.config.isEmpty()) {
                appendLine("  <p class=\"empty\">No configuration parameters were recorded.</p>")
            } else {
                appendLine("  <div class=\"config-grid\">")
                for ((key, value) in result.config) {
                    appendLine("    <div class=\"config-item\"><span class=\"config-key\">${htmlEscape(key)}</span><span class=\"config-val\">${htmlEscape(formatConfigValue(value))}</span></div>")
                }
                appendLine("  </div>")
            }
            appendLine("</section>")

            if (result.compatibilityMatrix.isNotEmpty()) {
                appendLine("<section class=\"section\">")
                appendLine("  <h3>Full-Camera Compatibility Matrix</h3>")
                appendLine("  <div class=\"table-wrap\">")
                appendLine("    <table>")
                appendLine("      <thead><tr><th>Camera</th><th>Type</th><th>Format</th><th>Resolution</th><th>Status</th><th>Elapsed</th><th>File Size</th><th>Output / Details</th></tr></thead>")
                appendLine("      <tbody>")
                for (row in result.compatibilityMatrix) {
                    val rowClass = when (row.status.uppercase(Locale.US)) {
                        "PASS" -> "row-pass"
                        "FAIL" -> "row-fail"
                        else -> "row-unsupported"
                    }
                    val pillClass = when (row.status.uppercase(Locale.US)) {
                        "PASS" -> "pass"
                        "FAIL" -> "fail"
                        else -> "unsupported"
                    }
                    val resolution = if (row.width > 0 && row.height > 0) "${row.width}x${row.height}" else "—"
                    val fileSize = if (row.fileBytes > 0L) formatBytes(row.fileBytes) else "—"
                    val output = listOfNotNull(row.outputPath, row.details).joinToString(" · ").ifBlank { "—" }
                    appendLine("        <tr class=\"$rowClass\">")
                    appendLine("          <td>${htmlEscape(row.cameraId)}</td>")
                    appendLine("          <td>${htmlEscape(row.cameraKind)}</td>")
                    appendLine("          <td>${htmlEscape(row.format)}</td>")
                    appendLine("          <td>${htmlEscape(resolution)}</td>")
                    appendLine("          <td><span class=\"pill $pillClass\">${htmlEscape(row.status)}</span></td>")
                    appendLine("          <td class=\"time-cell\">${row.elapsedMs} ms</td>")
                    appendLine("          <td>${htmlEscape(fileSize)}</td>")
                    appendLine("          <td class=\"detail\">${htmlEscape(output)}</td>")
                    appendLine("        </tr>")
                }
                appendLine("      </tbody>")
                appendLine("    </table>")
                appendLine("  </div>")
                appendLine("</section>")
            }

            appendLine("<section class=\"section\">")
            appendLine("  <h3>Cycle Execution Timeline</h3>")
            if (result.cycles.isEmpty()) {
                appendLine("  <p class=\"empty\">No cycles were recorded.</p>")
            } else {
                appendLine("  <div class=\"table-wrap\">")
                appendLine("    <table>")
                appendLine("      <thead><tr><th>Cycle</th><th>Operation</th><th>Camera / Target</th><th>Result</th><th>Elapsed</th><th>Details</th></tr></thead>")
                appendLine("      <tbody>")
                for (cycle in result.cycles) {
                    val pct = (cycle.elapsedMs.toDouble() * 100.0 / maxElapsed).coerceIn(0.0, 100.0)
                    val rowClass = if (cycle.isSuccess) "row-pass" else "row-fail"
                    val resultPill = if (cycle.isSuccess) "PASS" else "FAIL"
                    val pillClass = if (cycle.isSuccess) "pass" else "fail"
                    val details = listOfNotNull(cycle.detail, cycle.errorMsg).joinToString(" · ")
                    appendLine("        <tr class=\"$rowClass\">")
                    appendLine("          <td>#${cycle.cycle}</td>")
                    appendLine("          <td>${htmlEscape(cycle.operation ?: "Cycle")}</td>")
                    appendLine("          <td>${htmlEscape(cycle.cameraId)}</td>")
                    appendLine("          <td><span class=\"pill $pillClass\">$resultPill</span></td>")
                    appendLine("          <td class=\"time-cell\">${cycle.elapsedMs} ms<div class=\"bar\"><span style=\"width:${String.format(Locale.US, "%.1f", pct)}%\"></span></div></td>")
                    appendLine("          <td class=\"detail\">${htmlEscape(details.ifEmpty { "—" })}</td>")
                    appendLine("        </tr>")
                }
                appendLine("      </tbody>")
                appendLine("    </table>")
                appendLine("  </div>")
            }
            appendLine("</section>")

            appendLine("<section class=\"section\">")
            appendLine("  <h3>Failure Details</h3>")
            if (result.failures.isEmpty()) {
                appendLine("  <p class=\"empty\">No failures were recorded for this run.</p>")
            } else {
                appendLine("  <div class=\"failure-list\">")
                result.failures.forEachIndexed { index, failure ->
                    val openAttr = if (index < 3) " open" else ""
                    appendLine("    <details class=\"failure\"$openAttr>")
                    appendLine("      <summary>Cycle #${failure.cycle} · Camera ${htmlEscape(failure.cameraId)} · ${failure.elapsedMs} ms — ${htmlEscape(failure.errorMsg ?: "Unknown failure")}</summary>")
                    appendLine("      <pre>${htmlEscape(buildFailureText(failure))}</pre>")
                    appendLine("    </details>")
                }
                appendLine("  </div>")
            }
            appendLine("</section>")

            appendLine("<div class=\"footer\">")
            appendLine("  Generated $generatedAt by MyCamera Stress Lab · ${htmlEscape(result.directory.absolutePath)}")
            appendLine("</div>")
            appendLine("</main>")
            appendLine("</body>")
            appendLine("</html>")
        }
        return html
    }

    private fun buildFailureText(failure: CycleRecord): String = buildString {
        appendLine("Cycle: ${failure.cycle}")
        appendLine("Camera / target: ${failure.cameraId}")
        failure.operation?.let { appendLine("Operation: $it") }
        failure.detail?.let { appendLine("Detail: $it") }
        appendLine("Elapsed: ${failure.elapsedMs} ms")
        appendLine("Error: ${failure.errorMsg ?: "Unknown error"}")
    }.trimEnd()

    private fun htmlEscape(value: String): String = buildString(value.length + 16) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun formatConfigValue(value: Any?): String = when (value) {
        null -> "null"
        is Iterable<*> -> value.joinToString(", ")
        is Array<*> -> value.joinToString(", ")
        is Map<*, *> -> value.entries.joinToString(", ") { "${it.key}=${it.value}" }
        else -> value.toString()
    }

    private fun formatMs(value: Double): String =
        String.format(Locale.US, "%.1f ms", value)

    private fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "0 B"
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun formatDuration(ms: Long): String = when {
        ms < 1_000 -> "$ms ms"
        ms < 60_000 -> String.format(Locale.US, "%.1f s", ms / 1000.0)
        else -> {
            val minutes = ms / 60_000
            val seconds = (ms % 60_000) / 1000.0
            String.format(Locale.US, "%dm %.1fs", minutes, seconds)
        }
    }

    // ---------- Text summary ----------

    private fun buildSummary(result: ReportResult): String = buildString {
        appendLine("MyCamera Stress Test Report")
        appendLine("===========================")
        appendLine("Test: ${result.testName}")
        appendLine("Status: ${result.status}")
        val conclusion = when (result.status) {
            "PASSED" -> "ALL CYCLES PASSED"
            "ABORTED" -> "TEST ABORTED"
            else -> "FAILURES DETECTED"
        }
        appendLine("Conclusion: $conclusion")
        result.abortReason?.let { appendLine("Abort reason: $it") }
        appendLine("Timestamp: ${result.timestamp}")
        appendLine("Device: ${result.deviceInfo.model}")
        appendLine("OS: ${result.deviceInfo.osVersion}")
        appendLine("Total cycles: ${result.totalCycles}")
        appendLine("Passed: ${result.passed}")
        appendLine("Failed: ${result.failed}")
        appendLine("Success rate: ${result.successRate}")
        appendLine("Average time: ${formatMs(result.avgElapsedMs)}")
        appendLine("Max time: ${result.maxElapsedMs} ms")
        appendLine("Duration: ${formatDuration(result.totalDurationMs)} (${result.totalDurationMs} ms)")
        appendLine()
        appendLine("Configuration:")
        if (result.config.isEmpty()) {
            appendLine("  (none)")
        } else {
            result.config.forEach { (key, value) ->
                appendLine("  $key: ${formatConfigValue(value)}")
            }
        }
        if (result.failures.isNotEmpty()) {
            appendLine()
            appendLine("Failures:")
            result.failures.forEach { failure ->
                appendLine("  Cycle ${failure.cycle} [${failure.cameraId}] ${failure.elapsedMs} ms: ${failure.errorMsg ?: "Unknown error"}")
            }
        }
        if (result.compatibilityMatrix.isNotEmpty()) {
            appendLine()
            appendLine("Compatibility Matrix:")
            result.compatibilityMatrix.forEach { row ->
                val resolution = if (row.width > 0 && row.height > 0) "${row.width}x${row.height}" else "-"
                val fileSize = if (row.fileBytes > 0L) formatBytes(row.fileBytes) else "-"
                val details = listOfNotNull(row.outputPath, row.details).joinToString(" | ").ifBlank { "-" }
                appendLine("  [${row.cameraKind}] Cam ${row.cameraId} | ${row.format} | $resolution | ${row.status} | ${row.elapsedMs} ms | $fileSize | $details")
            }
        }
        appendLine()
        appendLine("Report files:")
        appendLine("  JSON: ${result.reportJson.absolutePath}")
        appendLine("  HTML: ${result.reportHtml.absolutePath}")
        appendLine("  Summary: ${result.summaryTxt.absolutePath}")
        result.failureLogcat?.let { appendLine("  Logcat: ${it.absolutePath}") }
        appendLine("Directory: ${result.directory.absolutePath}")
    }

    companion object {
        const val REPORT_JSON = "report.json"
        const val REPORT_HTML = "report.html"
        const val REPORT_SUMMARY = "summary.txt"
        const val REPORT_LOGCAT = "failure_logcat.txt"
        const val PUBLIC_REPORTS_FOLDER = "MyCamera_Reports"

        fun defaultPublicReportsRoot(): File? = try {
            @Suppress("DEPRECATION")
            val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            if (documents == null) null else File(documents, PUBLIC_REPORTS_FOLDER)
        } catch (_: Throwable) {
            null
        }

        private fun captureLogcat(): String? = try {
            val process = Runtime.getRuntime().exec("logcat -d -t 1500")
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val error = process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            process.waitFor(5, TimeUnit.SECONDS)
            if (!process.isAlive) process.destroy()
            output.ifBlank { error }.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }
}
