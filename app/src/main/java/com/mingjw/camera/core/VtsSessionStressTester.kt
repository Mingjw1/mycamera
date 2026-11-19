package com.mingjw.camera.core

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.os.Handler
import android.util.Log
import android.util.Size
import android.view.Surface

class VtsSessionStressTester(
    private val cameraEngine: CameraEngine,
    private val backgroundHandler: Handler,
    private val onTestFinished: (passed: Int, total: Int, report: List<String>) -> Unit,
    var onProgress: ((current: Int, total: Int, currentTag: String, isPass: Boolean) -> Unit)? = null
) {
    private var testThread: Thread? = null
    private var isRunning = false

    val isStressRunning: Boolean get() = isRunning

    fun startVtsStress(characteristics: CameraCharacteristics, cameraId: String, formatOverride: Int? = null) {
        if (isRunning) return
        isRunning = true

        testThread = Thread {
            try {
                Log.d("VtsTester", "=== STARTING NATIVE VTS SESSION STRESS FOR CAMERA $cameraId ===")
                val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                if (map == null) {
                    Log.e("VtsTester", "Failed to retrieve StreamConfigurationMap!")
                    onTestFinished(0, 0, listOf("Error: StreamConfigurationMap is null"))
                    return@Thread
                }

                // Determine formats to test based on CameraID
                val formatsToTest = if (formatOverride != null) {
                    listOf(formatOverride)
                } else if (cameraId == "5") {
                    listOf(ImageFormat.YUV_420_888, 0x36) // YUV + 10-bit P010
                } else {
                    listOf(ImageFormat.RAW_SENSOR, ImageFormat.YUV_420_888) // RAW16 + YUV
                }

                val report = mutableListOf<String>()
                var totalCount = 0
                var passedCount = 0

                for (format in formatsToTest) {
                    val formatName = when (format) {
                        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
                        ImageFormat.YUV_420_888 -> "YUV_420_888"
                        0x36 -> "YCBCR_P010"
                        ImageFormat.JPEG_R -> "JPEG_R"
                        else -> "UNKNOWN"
                    }

                    // Dynamically get support sizes for this exact format
                    val sizes = map.getOutputSizes(format)?.sortedByDescending { it.width * it.height } ?: emptyList()
                    if (sizes.isEmpty()) {
                        Log.w("VtsTester", "No sizes available for format $formatName")
                        continue
                    }

                    // Subset sizes to test (VTS standard: Max, Medium, Min) to optimize testing matrix
                    val targetSizes = if (sizes.size > 3) {
                        listOf(sizes.first(), sizes[sizes.size / 2], sizes.last())
                    } else {
                        sizes
                    }

                    Log.d("VtsTester", "Testing format: $formatName with dynamic size subsets: $targetSizes")

                    // Double loop Cartesian Product of Preview sizes x Still sizes
                    for (pSize in targetSizes) {
                        for (cSize in targetSizes) {
                            totalCount++
                            val tag = "Test #${totalCount} (Pre:${pSize.width}x${pSize.height} | Cap:${cSize.width}x${cSize.height} | Format:$formatName)"
                            Log.d("VtsTester", ">> Running $tag")

                            // 1. Re-configure StreamManager OVERRIDES
                            cameraEngine.streamManager.release() // Release previous ImageReader
                            cameraEngine.streamManager.setOverrideStreamFormat(format)
                            cameraEngine.streamManager.setOverrideSizes(pSize, cSize, null)
                            
                            // Force select sizes using characteristics
                            cameraEngine.streamManager.selectOptimalSizes(characteristics, 4.0/3.0)

                            // 2. Build ImageReader surface
                            val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler, format) { reader ->
                                val img = reader.acquireLatestImage()
                                img?.close()
                            }

                            // 3. Re-configure capture session on the SAME camera device (VTS style!)
                            var configuredSignal = false
                            var configureFailed = false

                            cameraEngine.startPreviewDirectWithCallback(
                                previewSurface = captureSurface, // Single stream target to match VTS
                                otherSurfaces = emptyList(),
                                onConfigured = {
                                    configuredSignal = true
                                },
                                onConfigureFailed = {
                                    configureFailed = true
                                }
                            )

                            // Wait for configuration result callback (typically extremely fast, 50-200ms)
                            val startTime = System.currentTimeMillis()
                            while (!configuredSignal && !configureFailed && (System.currentTimeMillis() - startTime < 1500)) {
                                Thread.sleep(20)
                            }

                            if (configuredSignal) {
                                passedCount++
                                val resStr = "PASS: $tag"
                                Log.d("VtsTester", "[vts_res] $resStr")
                                report.add(resStr)
                            } else {
                                val reason = if (configureFailed) "onConfigureFailed callback triggered" else "TIMEOUT waiting for HAL onConfigured"
                                val resStr = "FAIL: $tag - Reason: $reason"
                                Log.e("VtsTester", "[vts_res] $resStr")
                                report.add(resStr)
                            }
                            onProgress?.invoke(totalCount, totalCount, tag, configuredSignal)

                            if (!isRunning || Thread.currentThread().isInterrupted) break

                            // Interval delay to allow HAL queue to settle before slamming next session
                            Thread.sleep(150)
                        }
                        if (!isRunning || Thread.currentThread().isInterrupted) break
                    }
                    if (!isRunning || Thread.currentThread().isInterrupted) break
                }

                Log.d("VtsTester", "=== NATIVE VTS SESSION STRESS TEST COMPLETE FOR CAMERA $cameraId ===")
                Log.d("VtsTester", "=== Passed: $passedCount / $totalCount ===")
                onTestFinished(passedCount, totalCount, report)

            } catch (e: Exception) {
                Log.e("VtsTester", "Exception during VTS execution", e)
            } finally {
                isRunning = false
            }
        }.apply { start() }
    }

    fun stop() {
        isRunning = false
        testThread?.interrupt()
        testThread = null
    }
}
