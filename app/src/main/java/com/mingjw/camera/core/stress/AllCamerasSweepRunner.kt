package com.mingjw.camera.core.stress

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Native Kotlin replacement for tools/test_all_cameras_capture.py.
 *
 * Enumerates every logical camera and every exposed physical sub-camera, probes JPEG / RAW_SENSOR /
 * JPEG_R (API 34+) / HEIC (API 29+) output sizes, captures the largest supported size for each
 * format one at a time, saves the artifact into the active [StressReportManager] report directory,
 * runs lightweight on-device quality checks, and writes a full-camera compatibility matrix into
 * report.json, report.html and summary.txt.
 */
class AllCamerasSweepRunner(
    private val cameraManager: CameraManager,
    private val reportManager: StressReportManager,
    private val callback: Callback
) {
    enum class SweepFormat(
        val imageFormat: Int,
        val displayName: String,
        val extension: String,
        val minSdk: Int,
        val minBytes: Long
    ) {
        JPEG(android.graphics.ImageFormat.JPEG, "JPEG", "jpg", 26, 50L * 1024L),
        RAW_SENSOR(android.graphics.ImageFormat.RAW_SENSOR, "RAW_SENSOR", "dng", 26, 2L * 1024L * 1024L),
        JPEG_R(0x1005, "JPEG_R", "jpg", 34, 50L * 1024L),
        HEIC(0x48454946, "HEIC", "heic", 29, 20L * 1024L)
    }

    enum class SweepFormatScope(val label: String, val formats: List<SweepFormat>) {
        ALL("全部格式", listOf(SweepFormat.JPEG, SweepFormat.RAW_SENSOR, SweepFormat.JPEG_R, SweepFormat.HEIC)),
        RAW_ONLY("仅 RAW", listOf(SweepFormat.RAW_SENSOR)),
        ULTRA_HDR_ONLY("仅 Ultra HDR", listOf(SweepFormat.JPEG_R)),
        JPEG_ONLY("仅 JPEG", listOf(SweepFormat.JPEG))
    }

    enum class SweepStatus { PASS, FAIL, UNSUPPORTED }

    data class SweepSize(val width: Int, val height: Int) {
        val pixelCount: Long get() = width.toLong() * height.toLong()
        val label: String get() = "${width}x$height"
    }

    /** One sweep target: either a logical camera or a physical sub-camera reached through its parent. */
    data class SweepCameraTarget(
        val cameraId: String,
        val parentLogicalId: String? = null,
        val isPhysical: Boolean = false,
        val physicalIds: List<String> = emptyList()
    ) {
        val openCameraId: String get() = parentLogicalId ?: cameraId
        val kindLabel: String get() = if (isPhysical) "PHYSICAL" else "LOGICAL"
        val displayName: String get() = if (isPhysical) "Cam $cameraId (Phys $parentLogicalId)" else "Cam $cameraId"
        val uniqueKey: String get() = if (isPhysical) "${parentLogicalId ?: ""}:physical:$cameraId" else "logical:$cameraId"
        val matrixCameraLabel: String get() = if (isPhysical) "$cameraId (phys of $parentLogicalId)" else cameraId
    }

    data class LogicalCameraSnapshot(
        val cameraId: String,
        val physicalCameraIds: List<String>
    )

    data class SweepFormatProbe(
        val format: SweepFormat,
        val maxSize: SweepSize?,
        val supported: Boolean,
        val reason: String? = null
    )

    data class SweepPlanItem(
        val camera: SweepCameraTarget,
        val format: SweepFormat,
        val probe: SweepFormatProbe
    )

    data class SweepItemResult(
        val index: Int,
        val camera: SweepCameraTarget,
        val format: SweepFormat,
        val size: SweepSize?,
        val status: SweepStatus,
        val elapsedMs: Long,
        val fileBytes: Long = 0L,
        val outputPath: String? = null,
        val error: String? = null,
        val qualitySummary: String? = null
    ) {
        fun progressLine(total: Int): String {
            val resolution = size?.label ?: "-"
            return when (status) {
                SweepStatus.UNSUPPORTED ->
                    "[$index/$total] ${camera.displayName} ${format.displayName} -> UNSUPPORTED (${error ?: "not supported"})"
                SweepStatus.PASS ->
                    "[$index/$total] ${camera.displayName} ${format.displayName} $resolution -> PASS (${formatBytes(fileBytes)})"
                SweepStatus.FAIL ->
                    "[$index/$total] ${camera.displayName} ${format.displayName} $resolution -> FAIL (${formatBytes(fileBytes)})" +
                        (error?.let { " · $it" } ?: "")
            }
        }
    }

    data class SweepSummaryResult(
        val items: List<SweepItemResult>,
        val cameras: List<SweepCameraTarget> = emptyList(),
        val durationMs: Long = 0L,
        val aborted: Boolean = false,
        val abortReason: String? = null,
        val setupError: String? = null,
        val report: StressReportManager.ReportResult? = null
    ) {
        val passCount: Int get() = items.count { it.status == SweepStatus.PASS }
        val failCount: Int get() = items.count { it.status == SweepStatus.FAIL }
        val unsupportedCount: Int get() = items.count { it.status == SweepStatus.UNSUPPORTED }
        val testedCount: Int get() = passCount + failCount

        fun summaryLine(): String {
            val state = when {
                aborted -> "ABORTED"
                failCount > 0 -> "FAILED"
                testedCount > 0 -> "PASSED"
                else -> "NO SUPPORTED FORMATS"
            }
            return "$state · tested=$testedCount · pass=$passCount · fail=$failCount · unsupported=$unsupportedCount · " +
                "duration=${formatDuration(durationMs)}"
        }
    }

    data class Config(
        val formatScope: SweepFormatScope = SweepFormatScope.ALL,
        val openTimeoutMs: Long = 8_000L,
        val sessionTimeoutMs: Long = 8_000L,
        val captureTimeoutMs: Long = 12_000L,
        val delayBetweenItemsMs: Long = 120L
    )

    interface Callback {
        fun onPrepared(cameras: List<SweepCameraTarget>, total: Int) {}
        fun onProgress(current: Int, total: Int, item: SweepItemResult)
        fun onComplete(summary: SweepSummaryResult)
    }
    /** Pure planning/probing helpers shared with unit tests. */
    object SweepPlanner {
        fun isFormatApiSupported(format: SweepFormat, sdkInt: Int): Boolean = sdkInt >= format.minSdk

        fun selectLargestSize(sizes: List<SweepSize>): SweepSize? = sizes.asSequence()
            .filter { it.width > 0 && it.height > 0 }
            .maxWithOrNull(
                compareBy<SweepSize> { it.pixelCount }
                    .thenBy { it.width }
                    .thenBy { it.height }
            )

        fun probeFormats(
            sizesByFormat: Map<SweepFormat, List<SweepSize>>,
            requestedFormats: List<SweepFormat>,
            sdkInt: Int
        ): List<SweepFormatProbe> = requestedFormats.map { format ->
            if (!isFormatApiSupported(format, sdkInt)) {
                SweepFormatProbe(
                    format = format,
                    maxSize = null,
                    supported = false,
                    reason = "Requires API ${format.minSdk} (device API $sdkInt)"
                )
            } else {
                val maxSize = selectLargestSize(sizesByFormat[format].orEmpty())
                SweepFormatProbe(
                    format = format,
                    maxSize = maxSize,
                    supported = maxSize != null,
                    reason = if (maxSize == null) "No ${format.displayName} output sizes reported" else null
                )
            }
        }

        fun buildCameraTargets(logicalCameras: List<LogicalCameraSnapshot>): List<SweepCameraTarget> {
            val targets = mutableListOf<SweepCameraTarget>()
            for (logical in logicalCameras) {
                val physicalIds = logical.physicalCameraIds.distinct()
                targets.add(
                    SweepCameraTarget(
                        cameraId = logical.cameraId,
                        parentLogicalId = null,
                        isPhysical = false,
                        physicalIds = physicalIds
                    )
                )
                for (physId in physicalIds) {
                    if (physId == logical.cameraId) continue
                    targets.add(
                        SweepCameraTarget(
                            cameraId = physId,
                            parentLogicalId = logical.cameraId,
                            isPhysical = true
                        )
                    )
                }
            }
            return targets
        }

        fun buildPlan(
            cameras: List<SweepCameraTarget>,
            probesByCameraKey: Map<String, List<SweepFormatProbe>>
        ): List<SweepPlanItem> {
            val plan = mutableListOf<SweepPlanItem>()
            for (camera in cameras) {
                for (probe in probesByCameraKey[camera.uniqueKey].orEmpty()) {
                    plan.add(SweepPlanItem(camera, probe.format, probe))
                }
            }
            return plan
        }
    }

    /** Pure quality math; bitmap/file IO lives in the runner below. */
    object SweepQuality {
        data class ColorStats(
            val meanR: Double,
            val meanG: Double,
            val meanB: Double,
            val meanLuma: Double,
            val stdLuma: Double
        )

        data class RawCheck(val passed: Boolean, val reason: String? = null, val note: String? = null)

        fun computeColorStats(pixels: IntArray): ColorStats {
            if (pixels.isEmpty()) return ColorStats(0.0, 0.0, 0.0, 0.0, 0.0)
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            var sumLuma = 0.0
            val lumas = DoubleArray(pixels.size)
            for (i in pixels.indices) {
                val pixel = pixels[i]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                val luma = 0.299 * r + 0.587 * g + 0.114 * b
                sumR += r
                sumG += g
                sumB += b
                sumLuma += luma
                lumas[i] = luma
            }
            val count = pixels.size.toDouble()
            val meanLuma = sumLuma / count
            var variance = 0.0
            for (luma in lumas) {
                val delta = luma - meanLuma
                variance += delta * delta
            }
            return ColorStats(
                meanR = sumR / count,
                meanG = sumG / count,
                meanB = sumB / count,
                meanLuma = meanLuma,
                stdLuma = sqrt(variance / count)
            )
        }

        /** Returns null when the sampled center/edge pixels look healthy, or a failure reason. */
        fun evaluateColorStats(stats: ColorStats): String? {
            if (!stats.meanLuma.isFinite()) return "Unable to sample pixels"
            if (stats.meanLuma <= 2.0) {
                return String.format(Locale.US, "All-black / dead frame (mean luma=%.2f)", stats.meanLuma)
            }
            if (stats.stdLuma < 0.5) {
                return String.format(Locale.US, "Solid-color frame (std luma=%.2f)", stats.stdLuma)
            }
            if (stats.meanG > 95.0 && stats.meanG > 1.8 * stats.meanR && stats.meanG > 1.8 * stats.meanB) {
                return String.format(
                    Locale.US,
                    "Green screen anomaly (R=%.1f G=%.1f B=%.1f)",
                    stats.meanR, stats.meanG, stats.meanB
                )
            }
            if (stats.meanR > 1.5 * stats.meanG && stats.meanB > 1.5 * stats.meanG && stats.meanG < 50.0) {
                return String.format(
                    Locale.US,
                    "Pink/magenta screen anomaly (R=%.1f G=%.1f B=%.1f)",
                    stats.meanR, stats.meanG, stats.meanB
                )
            }
            return null
        }

        fun hasValidTiffHeader(header: ByteArray): Boolean {
            if (header.size < 4) return false
            val littleEndian = header[0].toInt() == 0x49 && header[1].toInt() == 0x49 &&
                header[2].toInt() == 0x2A && header[3].toInt() == 0x00
            val bigEndian = header[0].toInt() == 0x4D && header[1].toInt() == 0x4D &&
                header[2].toInt() == 0x00 && header[3].toInt() == 0x2A
            return littleEndian || bigEndian
        }

        fun evaluateRaw(
            fileBytes: Long,
            header: ByteArray,
            width: Int,
            height: Int,
            minBytes: Long
        ): RawCheck {
            if (fileBytes <= 0L) return RawCheck(false, "RAW file is empty")
            if (fileBytes < minBytes) {
                return RawCheck(false, "RAW file too small: $fileBytes bytes < $minBytes bytes")
            }
            if (hasValidTiffHeader(header)) {
                return RawCheck(true, note = "valid DNG/TIFF header")
            }
            val expectedBayerBytes = width.toLong() * height.toLong() * 2L
            if (width > 0 && height > 0 && fileBytes >= expectedBayerBytes) {
                return RawCheck(true, note = "Bayer raw buffer ${fileBytes}B >= ${width}x${height}x2")
            }
            return RawCheck(
                false,
                "Invalid DNG/TIFF header and size ${fileBytes}B < Bayer ${width}x${height}x2=$expectedBayerBytes"
            )
        }
    }

    private data class OpenResult(val camera: CameraDevice?, val error: String?)
    private data class SessionResult(val session: CameraCaptureSession?, val error: String?)
    private data class QualityOutcome(
        val passed: Boolean,
        val reason: String? = null,
        val metrics: String? = null
    )

    private class CaptureGate {
        val latch = CountDownLatch(1)
        val lock = Any()
        var done = false
        var image: Image? = null
        var result: TotalCaptureResult? = null
        var bytes: ByteArray? = null
        var failure: String? = null
        var processingError: String? = null
    }

    private val running = AtomicBoolean(false)
    private val abortReason = AtomicReference<String?>(null)
    private var workerThread: HandlerThread? = null
    private var controlThread: Thread? = null

    val isRunning: Boolean get() = running.get()

    fun start(config: Config = Config()) {
        if (!running.compareAndSet(false, true)) return
        abortReason.set(null)
        val worker = HandlerThread("AllCamerasSweepWorker").apply { start() }
        val handler = Handler(worker.looper)
        workerThread = worker
        val control = Thread({ run(config, handler) }, "AllCamerasSweepControl").apply { isDaemon = true }
        controlThread = control
        control.start()
    }

    fun stop(reason: String = "Manually stopped") {
        abortReason.compareAndSet(null, reason)
        running.set(false)
        controlThread?.interrupt()
    }
    private fun run(config: Config, handler: Handler) {
        val startedAtElapsed = SystemClock.elapsedRealtime()
        val itemResults = mutableListOf<SweepItemResult>()
        var cameras: List<SweepCameraTarget> = emptyList()
        var plan: List<SweepPlanItem> = emptyList()
        var reportSession: StressReportManager.ReportSession? = null
        var reportResult: StressReportManager.ReportResult? = null
        var setupError: String? = null
        var aborted = false

        try {
            val requestedFormats = config.formatScope.formats
            cameras = enumerateCameraTargets()
            val probesByKey = LinkedHashMap<String, List<SweepFormatProbe>>()
            for (camera in cameras) {
                probesByKey[camera.uniqueKey] = SweepPlanner.probeFormats(
                    sizesByFormat = querySizesByFormat(camera, requestedFormats),
                    requestedFormats = requestedFormats,
                    sdkInt = Build.VERSION.SDK_INT
                )
            }
            plan = SweepPlanner.buildPlan(cameras, probesByKey)

            reportSession = reportManager.startReport(
                "AllCamerasSweep",
                linkedMapOf(
                    "formatScope" to config.formatScope.label,
                    "formats" to requestedFormats.map { it.displayName },
                    "cameras" to cameras.map { it.displayName },
                    "plannedCombinations" to plan.size,
                    "operation" to "Single-frame still capture sweep + on-device quality check"
                )
            )
            val capturesDir = File(reportSession.directory, "captures").apply { if (!exists()) mkdirs() }
            notifyPrepared(cameras, plan.size)
            if (plan.isEmpty()) {
                setupError = "No cameras available for all-camera sweep"
            }

            for ((zeroBasedIndex, planItem) in plan.withIndex()) {
                if (!running.get() || Thread.currentThread().isInterrupted) {
                    aborted = true
                    break
                }
                val index = zeroBasedIndex + 1
                val item = if (!planItem.probe.supported) {
                    SweepItemResult(
                        index = index,
                        camera = planItem.camera,
                        format = planItem.format,
                        size = null,
                        status = SweepStatus.UNSUPPORTED,
                        elapsedMs = 0L,
                        error = planItem.probe.reason ?: "Format not supported"
                    )
                } else {
                    captureSingle(index, planItem, config, handler, capturesDir)
                }

                if (item.error == "Aborted") {
                    aborted = true
                    break
                }

                itemResults.add(item)
                reportManager.recordCompatibility(
                    session = reportSession,
                    row = StressReportManager.CompatibilityMatrixRow(
                        cameraId = item.camera.matrixCameraLabel,
                        cameraKind = item.camera.kindLabel,
                        format = item.format.displayName,
                        width = item.size?.width ?: 0,
                        height = item.size?.height ?: 0,
                        status = item.status.name,
                        elapsedMs = item.elapsedMs,
                        fileBytes = item.fileBytes,
                        outputPath = item.outputPath,
                        details = listOfNotNull(item.error, item.qualitySummary)
                            .joinToString(" · ")
                            .takeIf { it.isNotBlank() }
                    )
                )

                if (item.status == SweepStatus.PASS || item.status == SweepStatus.FAIL) {
                    val isPass = item.status == SweepStatus.PASS
                    reportManager.recordCycle(
                        session = reportSession,
                        cycle = index,
                        cameraId = item.camera.matrixCameraLabel,
                        elapsedMs = item.elapsedMs,
                        isSuccess = isPass,
                        errorMsg = if (isPass) null else (item.error ?: "Capture failed"),
                        operation = "${item.format.displayName} ${item.size?.label ?: "-"}",
                        detail = listOfNotNull(
                            item.camera.kindLabel,
                            item.outputPath?.let { File(it).name },
                            item.fileBytes.takeIf { it > 0L }?.let { "size=${formatBytes(it)}" },
                            item.qualitySummary
                        ).joinToString(" · ")
                    )
                }

                notifyProgress(index, plan.size, item)

                if (!running.get() || Thread.currentThread().isInterrupted) {
                    aborted = true
                    break
                }
                if (config.delayBetweenItemsMs > 0L && index < plan.size) {
                    try {
                        Thread.sleep(config.delayBetweenItemsMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        aborted = true
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            aborted = true
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            setupError = "${t.javaClass.simpleName}: ${t.message ?: "All-cameras sweep failed"}"
            Log.e(TAG, "All-cameras sweep failed", t)
        } finally {
            workerThread?.quitSafely()
            workerThread = null
            controlThread = null
            running.set(false)
            val reason = abortReason.get()
            aborted = aborted || reason != null

            if (reportSession != null) {
                if (setupError != null && itemResults.none { it.status == SweepStatus.FAIL }) {
                    runCatching {
                        reportManager.recordCycle(
                            session = reportSession,
                            cycle = (itemResults.size + 1).coerceAtLeast(1),
                            cameraId = "sweep",
                            elapsedMs = 0L,
                            isSuccess = false,
                            errorMsg = setupError,
                            operation = "Setup"
                        )
                    }
                } else if (!aborted && itemResults.none { it.status == SweepStatus.PASS || it.status == SweepStatus.FAIL }) {
                    runCatching {
                        reportManager.recordCycle(
                            session = reportSession,
                            cycle = 1,
                            cameraId = cameras.joinToString(",") { it.matrixCameraLabel }.ifEmpty { "none" },
                            elapsedMs = 0L,
                            isSuccess = false,
                            errorMsg = "No supported capture combinations for scope ${config.formatScope.label}",
                            operation = "Sweep plan",
                            detail = "combinations=${plan.size}, unsupported=${itemResults.count { it.status == SweepStatus.UNSUPPORTED }}"
                        )
                    }
                }
                reportResult = try {
                    reportManager.finishReport(
                        session = reportSession,
                        aborted = aborted,
                        abortReason = if (aborted) (reason ?: setupError ?: "Aborted") else null
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to finish all-cameras sweep report", t)
                    if (setupError == null) setupError = "Report generation failed: ${t.javaClass.simpleName}: ${t.message}"
                    null
                }
            }

            val durationMs = (SystemClock.elapsedRealtime() - startedAtElapsed).coerceAtLeast(0L)
            val summary = SweepSummaryResult(
                items = itemResults.toList(),
                cameras = cameras,
                durationMs = durationMs,
                aborted = aborted,
                abortReason = reason,
                setupError = setupError,
                report = reportResult
            )
            try {
                callback.onComplete(summary)
            } catch (t: Throwable) {
                Log.w(TAG, "callback.onComplete failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }
    private fun enumerateCameraTargets(): List<SweepCameraTarget> {
        val logicalIds = try {
            cameraManager.cameraIdList?.toList().orEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to enumerate cameraIdList", t)
            emptyList()
        }
        val snapshots = logicalIds.map { id ->
            val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    cameraManager.getCameraCharacteristics(id).physicalCameraIds.toList()
                } catch (t: Throwable) {
                    Log.w(TAG, "Unable to read physicalCameraIds for camera $id", t)
                    emptyList()
                }
            } else {
                emptyList()
            }
            LogicalCameraSnapshot(id, physicalIds)
        }
        return SweepPlanner.buildCameraTargets(snapshots)
    }

    private fun querySizesByFormat(
        target: SweepCameraTarget,
        formats: List<SweepFormat>
    ): Map<SweepFormat, List<SweepSize>> {
        val map = characteristicsForSizes(target)?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val result = LinkedHashMap<SweepFormat, List<SweepSize>>()
        for (format in formats) {
            val sizes = if (map == null || !SweepPlanner.isFormatApiSupported(format, Build.VERSION.SDK_INT)) {
                emptyList()
            } else {
                try {
                    map.getOutputSizes(format.imageFormat)
                        ?.map { SweepSize(it.width, it.height) }
                        .orEmpty()
                } catch (t: Throwable) {
                    Log.w(TAG, "getOutputSizes(${format.displayName}) failed for ${target.displayName}", t)
                    emptyList()
                }
            }
            result[format] = sizes
        }
        return result
    }

    private fun characteristicsForSizes(target: SweepCameraTarget): CameraCharacteristics? {
        if (target.isPhysical) {
            val physical = try {
                cameraManager.getCameraCharacteristics(target.cameraId)
            } catch (_: Throwable) {
                null
            }
            if (physical != null) return physical
        }
        return try {
            cameraManager.getCameraCharacteristics(target.openCameraId)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to read characteristics for ${target.displayName}", t)
            null
        }
    }

    private fun characteristicsForCapture(target: SweepCameraTarget): CameraCharacteristics? = try {
        cameraManager.getCameraCharacteristics(target.openCameraId)
    } catch (t: Throwable) {
        Log.w(TAG, "Unable to read capture characteristics for ${target.displayName}", t)
        null
    }

    private fun captureSingle(
        index: Int,
        planItem: SweepPlanItem,
        config: Config,
        handler: Handler,
        capturesDir: File
    ): SweepItemResult {
        val started = SystemClock.elapsedRealtime()
        val target = planItem.camera
        val format = planItem.format
        val size = planItem.probe.maxSize ?: return SweepItemResult(
            index, target, format, null, SweepStatus.FAIL, 0L,
            error = "No capture size selected"
        )
        if (target.isPhysical && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return SweepItemResult(
                index, target, format, size, SweepStatus.FAIL, 0L,
                error = "Physical stream capture requires API 28+"
            )
        }
        if (!running.get() || Thread.currentThread().isInterrupted) {
            return SweepItemResult(index, target, format, size, SweepStatus.FAIL, 0L, error = "Aborted")
        }

        val outputFile = buildOutputFile(capturesDir, planItem, index)
        val captureCharacteristics = characteristicsForCapture(target)
            ?: return SweepItemResult(
                index, target, format, size, SweepStatus.FAIL,
                (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                error = "Camera ${target.openCameraId} characteristics unavailable"
            )

        var camera: CameraDevice? = null
        var reader: ImageReader? = null
        var session: CameraCaptureSession? = null
        val gate = CaptureGate()

        try {
            val opened = openCamera(target.openCameraId, handler, config.openTimeoutMs)
            camera = opened.camera
            if (camera == null) {
                return SweepItemResult(
                    index, target, format, size, SweepStatus.FAIL,
                    (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                    error = opened.error ?: "Failed to open camera ${target.openCameraId}"
                )
            }

            val imageReader = ImageReader.newInstance(size.width, size.height, format.imageFormat, 2)
            reader = imageReader
            imageReader.setOnImageAvailableListener(
                { r -> onImageAvailable(r, gate, format, outputFile, captureCharacteristics) },
                handler
            )

            val sessionResult = createSession(camera, target, imageReader, handler, config.sessionTimeoutMs)
            session = sessionResult.session
            if (session == null) {
                return SweepItemResult(
                    index, target, format, size, SweepStatus.FAIL,
                    (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                    error = "CaptureSession failed: ${sessionResult.error ?: "unknown error"}"
                )
            }

            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(imageReader.surface)
            runCatching {
                builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
            }
            if (format == SweepFormat.JPEG || format == SweepFormat.JPEG_R) {
                runCatching { builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte()) }
            }
            if (target.isPhysical) {
                runCatching {
                    builder.setPhysicalCameraKey(
                        CaptureRequest.CONTROL_AE_MODE,
                        CaptureRequest.CONTROL_AE_MODE_ON,
                        target.cameraId
                    )
                    builder.setPhysicalCameraKey(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                        target.cameraId
                    )
                }.onFailure {
                    Log.w(TAG, "setPhysicalCameraKey skipped for ${target.cameraId}: ${it.message}")
                }
            }

            val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    onCaptureCompletedGate(gate, result, format, outputFile, captureCharacteristics)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    failGate(
                        gate,
                        "HAL CaptureFailure reason=${failure.reason}, frame=${failure.frameNumber}, wasImageCaptured=${failure.wasImageCaptured()}"
                    )
                }

                override fun onCaptureBufferLost(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    target: android.view.Surface,
                    frameNumber: Long
                ) {
                    failGate(gate, "Capture buffer lost at frame $frameNumber")
                }
            }

            val sequenceId = session.capture(builder.build(), captureCallback, handler)
            Log.d(TAG, "Cam ${target.cameraId} ${format.displayName} ${size.label}: capture sequence=$sequenceId")

            val finished = try {
                gate.latch.await(config.captureTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                markGateDone(gate)
                throw e
            }
            if (!finished) {
                markGateDone(gate)
                return SweepItemResult(
                    index, target, format, size, SweepStatus.FAIL,
                    (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                    error = "Timeout after ${config.captureTimeoutMs}ms waiting for image + capture result"
                )
            }

            val gateError = synchronized(gate.lock) {
                gate.failure ?: gate.processingError ?: if (!outputFile.isFile) "No output file written" else null
            }
            if (gateError != null) {
                return SweepItemResult(
                    index, target, format, size, SweepStatus.FAIL,
                    (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                    fileBytes = if (outputFile.isFile) outputFile.length() else 0L,
                    outputPath = outputFile.takeIf { it.isFile }?.absolutePath,
                    error = gateError
                )
            }

            val quality = if (format == SweepFormat.RAW_SENSOR) {
                inspectRaw(outputFile, size, format)
            } else {
                inspectCompressed(outputFile, format, size)
            }
            val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
            return SweepItemResult(
                index = index,
                camera = target,
                format = format,
                size = size,
                status = if (quality.passed) SweepStatus.PASS else SweepStatus.FAIL,
                elapsedMs = elapsed,
                fileBytes = outputFile.length(),
                outputPath = outputFile.absolutePath,
                error = quality.reason,
                qualitySummary = quality.metrics
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return SweepItemResult(
                index, target, format, size, SweepStatus.FAIL,
                (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                error = "Aborted"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Capture failed for ${target.displayName} ${format.displayName}", t)
            return SweepItemResult(
                index, target, format, size, SweepStatus.FAIL,
                (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                error = "${t.javaClass.simpleName}: ${t.message ?: "capture failed"}"
            )
        } finally {
            markGateDone(gate)
            runCatching { session?.close() }
            runCatching { reader?.close() }
            runCatching { camera?.close() }
        }
    }
    @SuppressLint("MissingPermission")
    private fun openCamera(cameraId: String, handler: Handler, timeoutMs: Long): OpenResult {
        val latch = CountDownLatch(1)
        val opened = AtomicReference<CameraDevice?>(null)
        val error = AtomicReference<String?>(null)
        val timedOut = AtomicBoolean(false)
        val callback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (timedOut.get() || !running.get()) {
                    runCatching { camera.close() }
                    if (!running.get()) error.compareAndSet(null, "Aborted")
                } else {
                    opened.set(camera)
                }
                latch.countDown()
            }

            override fun onDisconnected(camera: CameraDevice) {
                runCatching { camera.close() }
                error.compareAndSet(null, "Camera $cameraId disconnected")
                latch.countDown()
            }

            override fun onError(camera: CameraDevice, err: Int) {
                runCatching { camera.close() }
                error.compareAndSet(null, "Camera $cameraId onError code=$err")
                latch.countDown()
            }
        }
        try {
            cameraManager.openCamera(cameraId, callback, handler)
        } catch (t: Throwable) {
            return OpenResult(null, "openCamera($cameraId) threw ${t.javaClass.simpleName}: ${t.message}")
        }
        return try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                timedOut.set(true)
                runCatching { opened.get()?.close() }
                OpenResult(null, "Timeout after ${timeoutMs}ms opening camera $cameraId")
            } else {
                val camera = opened.get()
                OpenResult(camera, if (camera == null) (error.get() ?: "Failed to open camera $cameraId") else null)
            }
        } catch (e: InterruptedException) {
            timedOut.set(true)
            runCatching { opened.get()?.close() }
            throw e
        }
    }

    private fun createSession(
        camera: CameraDevice,
        target: SweepCameraTarget,
        reader: ImageReader,
        handler: Handler,
        timeoutMs: Long
    ): SessionResult {
        val latch = CountDownLatch(1)
        val configured = AtomicReference<CameraCaptureSession?>(null)
        val failure = AtomicReference<String?>(null)
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!running.get()) {
                    runCatching { session.close() }
                    failure.compareAndSet(null, "Aborted")
                } else {
                    configured.set(session)
                }
                latch.countDown()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                failure.compareAndSet(null, "onConfigureFailed")
                latch.countDown()
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputConfig = OutputConfiguration(reader.surface).apply {
                    if (target.isPhysical) setPhysicalCameraId(target.cameraId)
                }
                val executor = Executor { command -> handler.post(command) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(outputConfig),
                    executor,
                    callback
                )
                camera.createCaptureSession(sessionConfig)
            } else {
                if (target.isPhysical) return SessionResult(null, "Physical sessions require API 28+")
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(reader.surface), callback, handler)
            }
        } catch (t: Throwable) {
            return SessionResult(null, "createCaptureSession threw ${t.javaClass.simpleName}: ${t.message}")
        }
        return try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                runCatching { configured.get()?.close() }
                SessionResult(null, "Timeout after ${timeoutMs}ms waiting for onConfigured")
            } else {
                val session = configured.get()
                SessionResult(session, if (session == null) (failure.get() ?: "Session not configured") else null)
            }
        } catch (e: InterruptedException) {
            runCatching { configured.get()?.close() }
            throw e
        }
    }

    private fun onImageAvailable(
        reader: ImageReader,
        gate: CaptureGate,
        format: SweepFormat,
        outputFile: File,
        captureCharacteristics: CameraCharacteristics
    ) {
        val image = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            failGate(gate, "acquireNextImage failed: ${t.javaClass.simpleName}: ${t.message}")
            return
        } ?: return

        synchronized(gate.lock) {
            if (gate.done) {
                runCatching { image.close() }
                return
            }
            if (format == SweepFormat.RAW_SENSOR) {
                if (gate.image != null) {
                    runCatching { image.close() }
                } else {
                    gate.image = image
                }
            } else {
                try {
                    gate.bytes = readImageBytes(image)
                } catch (t: Throwable) {
                    gate.processingError = "Unable to read image buffer: ${t.javaClass.simpleName}: ${t.message}"
                } finally {
                    runCatching { image.close() }
                }
            }
            if (gate.processingError != null) {
                gate.done = true
                gate.latch.countDown()
                return
            }
            tryCompleteGateLocked(gate, format, outputFile, captureCharacteristics)
        }
    }

    private fun onCaptureCompletedGate(
        gate: CaptureGate,
        result: TotalCaptureResult,
        format: SweepFormat,
        outputFile: File,
        captureCharacteristics: CameraCharacteristics
    ) {
        synchronized(gate.lock) {
            if (gate.done) return
            gate.result = result
            tryCompleteGateLocked(gate, format, outputFile, captureCharacteristics)
        }
    }

    private fun tryCompleteGateLocked(
        gate: CaptureGate,
        format: SweepFormat,
        outputFile: File,
        captureCharacteristics: CameraCharacteristics
    ) {
        if (gate.done) return
        if (gate.failure != null || gate.processingError != null) {
            gate.done = true
            gate.latch.countDown()
            return
        }
        val result = gate.result ?: return
        if (format == SweepFormat.RAW_SENSOR) {
            val image = gate.image ?: return
            try {
                writeRawOutput(outputFile, image, captureCharacteristics, result)
            } catch (t: Throwable) {
                gate.processingError = "Unable to write RAW output: ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                runCatching { image.close() }
                gate.image = null
            }
            gate.done = true
            gate.latch.countDown()
        } else {
            val bytes = gate.bytes ?: return
            try {
                FileOutputStream(outputFile).use { it.write(bytes) }
            } catch (t: Throwable) {
                gate.processingError = "Unable to write image output: ${t.javaClass.simpleName}: ${t.message}"
            }
            gate.done = true
            gate.latch.countDown()
        }
    }

    private fun failGate(gate: CaptureGate, reason: String) {
        synchronized(gate.lock) {
            if (gate.done) return
            gate.failure = reason
            gate.done = true
            gate.image?.let { runCatching { it.close() } }
            gate.image = null
            gate.latch.countDown()
        }
    }

    private fun markGateDone(gate: CaptureGate) {
        synchronized(gate.lock) {
            gate.done = true
            gate.image?.let { runCatching { it.close() } }
            gate.image = null
        }
    }
    private fun readImageBytes(image: Image): ByteArray {
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    private fun rawBayerBytes(image: Image): ByteArray {
        val plane = image.planes[0]
        val width = image.width
        val height = image.height
        val rowBytes = width * 2
        val rowStride = plane.rowStride
        val buffer = plane.buffer.duplicate()
        if (rowStride < rowBytes || buffer.limit() < rowBytes * height) {
            buffer.rewind()
            val fallback = ByteArray(buffer.remaining())
            buffer.get(fallback)
            return fallback
        }
        val out = ByteArray(rowBytes * height)
        for (row in 0 until height) {
            buffer.position(row * rowStride)
            buffer.get(out, row * rowBytes, rowBytes)
        }
        return out
    }

    private fun writeRawOutput(
        outputFile: File,
        image: Image,
        captureCharacteristics: CameraCharacteristics,
        result: TotalCaptureResult
    ) {
        try {
            FileOutputStream(outputFile).use { output ->
                DngCreator(captureCharacteristics, result).use { creator ->
                    creator.writeImage(output, image)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "DngCreator failed for ${outputFile.name}; writing raw Bayer buffer: ${t.message}")
            val rawBytes = rawBayerBytes(image)
            FileOutputStream(outputFile).use { it.write(rawBytes) }
        }
    }

    private fun inspectRaw(file: File, size: SweepSize, format: SweepFormat): QualityOutcome {
        val header = try {
            file.inputStream().use { input ->
                val buffer = ByteArray(8)
                val read = input.read(buffer)
                if (read > 0) buffer.copyOf(read) else ByteArray(0)
            }
        } catch (t: Throwable) {
            return QualityOutcome(false, "Unable to read RAW header: ${t.javaClass.simpleName}: ${t.message}")
        }
        val check = SweepQuality.evaluateRaw(
            fileBytes = file.length(),
            header = header,
            width = size.width,
            height = size.height,
            minBytes = format.minBytes
        )
        if (!check.passed) return QualityOutcome(false, check.reason)
        val metrics = "DNG/TIFF=" + (if (SweepQuality.hasValidTiffHeader(header)) "valid" else "missing (raw Bayer accepted)") +
            ", bytes=${file.length()}"
        return QualityOutcome(true, null, metrics)
    }

    private fun inspectCompressed(file: File, format: SweepFormat, size: SweepSize): QualityOutcome {
        if (!file.isFile) return QualityOutcome(false, "Output file missing")
        val fileBytes = file.length()
        if (fileBytes <= 0L) return QualityOutcome(false, "Output file is empty")
        if (fileBytes < format.minBytes) {
            return QualityOutcome(false, "File too small: $fileBytes bytes < ${format.minBytes} bytes")
        }
        val bytes = try {
            file.readBytes()
        } catch (t: Throwable) {
            return QualityOutcome(false, "Unable to read output file: ${t.javaClass.simpleName}: ${t.message}")
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(size.width, size.height, 1024)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (t: Throwable) {
            return QualityOutcome(
                false,
                "BitmapFactory.decodeByteArray threw ${t.javaClass.simpleName}: ${t.message}"
            )
        } ?: return QualityOutcome(false, "BitmapFactory.decodeByteArray returned null (corrupt or unsupported image)")

        try {
            if (bitmap.width <= 0 || bitmap.height <= 0) {
                return QualityOutcome(false, "Decoded bitmap has invalid dimensions")
            }
            val stats = SweepQuality.computeColorStats(samplePixels(bitmap))
            val reason = SweepQuality.evaluateColorStats(stats)
            val metrics = String.format(
                Locale.US,
                "decoded=%dx%d, meanLuma=%.2f, stdLuma=%.2f, RGB=(%.1f,%.1f,%.1f)",
                bitmap.width, bitmap.height, stats.meanLuma, stats.stdLuma, stats.meanR, stats.meanG, stats.meanB
            )
            return QualityOutcome(reason == null, reason, metrics)
        } finally {
            bitmap.recycle()
        }
    }

    private fun computeSampleSize(width: Int, height: Int, targetMax: Int): Int {
        val maxDimension = max(width, height)
        if (maxDimension <= 0 || maxDimension <= targetMax) return 1
        var sample = 1
        while (maxDimension / sample > targetMax) sample *= 2
        return sample
    }

    /** Samples a 5x5 grid including the center and near-edge pixels. */
    private fun samplePixels(bitmap: Bitmap): IntArray {
        val fractions = floatArrayOf(0.02f, 0.25f, 0.5f, 0.75f, 0.98f)
        val maxX = (bitmap.width - 1).coerceAtLeast(0)
        val maxY = (bitmap.height - 1).coerceAtLeast(0)
        val pixels = IntArray(fractions.size * fractions.size)
        var index = 0
        for (fy in fractions) {
            val y = (maxY * fy).roundToInt()
            for (fx in fractions) {
                val x = (maxX * fx).roundToInt()
                pixels[index++] = bitmap.getPixel(x, y)
            }
        }
        return pixels
    }

    private fun buildOutputFile(capturesDir: File, item: SweepPlanItem, index: Int): File {
        if (!capturesDir.exists()) capturesDir.mkdirs()
        val cameraPart = if (item.camera.isPhysical) {
            "phys${item.camera.parentLogicalId}_${item.camera.cameraId}"
        } else {
            "cam${item.camera.cameraId}"
        }
        val sizePart = item.probe.maxSize?.label ?: "unknown"
        val rawName = "${index.toString().padStart(3, '0')}_${cameraPart}_${item.format.displayName}_$sizePart.${item.format.extension}"
        val safeName = rawName.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(capturesDir, safeName)
    }

    private fun notifyPrepared(cameras: List<SweepCameraTarget>, total: Int) {
        try {
            callback.onPrepared(cameras, total)
        } catch (t: Throwable) {
            Log.w(TAG, "callback.onPrepared failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun notifyProgress(current: Int, total: Int, item: SweepItemResult) {
        try {
            callback.onProgress(current, total, item)
        } catch (t: Throwable) {
            Log.w(TAG, "callback.onProgress failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "AllCamerasSweepRunner"

        internal fun formatBytes(bytes: Long): String = when {
            bytes <= 0L -> "0B"
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2fGB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
            else -> "${bytes}B"
        }

        internal fun formatDuration(ms: Long): String = when {
            ms < 1_000L -> "${ms}ms"
            ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
            else -> String.format(Locale.US, "%dm %.1fs", ms / 60_000L, (ms % 60_000L) / 1000.0)
        }
    }
}