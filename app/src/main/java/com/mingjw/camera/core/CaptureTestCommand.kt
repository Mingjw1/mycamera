package com.mingjw.camera.core

/**
 * Capture driven from adb, for HAL test cases:
 *
 *   adb shell am broadcast -a com.mingjw.camera.action.CAPTURE -p com.mingjw.camera \
 *     --ei count 3 --ei interval_ms 100 --ez reconfig_first true --ei delay_ms 50 --es tag TC2
 *
 * MainActivity listens only while resumed and the broadcast does not pause it, so the shots run on the
 * camera and session that are already open (an `am start` intent would pause the activity first, which
 * closes and reopens the camera).
 * - count / interval_ms: shots, and the time between two shot triggers.
 * - reconfig_first: recreate the capture session first (legacy pipeline only), then wait delay_ms
 *   after onConfigured before the first shot; without it the first shot waits delay_ms from now.
 *   Same streams, so cameraserver does not call the HAL's configureStreams again.
 * - tag: written in every "CaptureTest" log line, to find the shots in the HAL logs.
 * - template: "still" (TEMPLATE_STILL_CAPTURE, default) or "video_snapshot" (TEMPLATE_VIDEO_SNAPSHOT).
 * - with_repeating: the still request also fills the streams of the repeating request (preview,
 *   video, analysis), like apps that capture the preview frame with the photo; default JPEG only.
 * - The settings of the still request: see [ShotOptions].
 */
data class CaptureTestCommand(
    val count: Int = 1,
    val intervalMs: Long = 0,
    val reconfigFirst: Boolean = false,
    val delayMs: Long = 0,
    val tag: String = "capture",
    val videoSnapshot: Boolean = false,
    val withRepeating: Boolean = false,
    val shot: ShotOptions = ShotOptions()
) {
    /** Delay of each shot trigger, counted from the start point (now, or onConfigured with reconfig_first). */
    fun shotDelaysMs(): List<Long> = List(count) { i -> delayMs + i * intervalMs }

    companion object {
        const val ACTION = "com.mingjw.camera.action.CAPTURE"
        /** Zoom on the open session, `--ef ratio 3.0` (see MainActivity.zoomTestReceiver). */
        const val ZOOM_ACTION = "com.mingjw.camera.action.ZOOM"
        const val LOG_TAG = "CaptureTest"
        private const val MAX_COUNT = 50

        /** Reads the extras through lookups, so the parsing runs in JVM unit tests without an Intent. */
        fun parse(
            getInt: (String, Int) -> Int,
            getBoolean: (String, Boolean) -> Boolean,
            getString: (String) -> String?
        ): CaptureTestCommand = CaptureTestCommand(
            count = getInt("count", 1).coerceIn(1, MAX_COUNT),
            intervalMs = getInt("interval_ms", 0).coerceAtLeast(0).toLong(),
            reconfigFirst = getBoolean("reconfig_first", false),
            delayMs = getInt("delay_ms", 0).coerceAtLeast(0).toLong(),
            tag = getString("tag")?.takeIf { it.isNotBlank() } ?: "capture",
            videoSnapshot = getString("template") == "video_snapshot",
            withRepeating = getBoolean("with_repeating", false),
            shot = ShotOptions.parse(getInt, getBoolean, getString)
        )
    }
}

/**
 * Settings of one still request, to exercise the per-request rules of the HAL (flash, manual exposure,
 * capture intent, vendor request tags):
 * - flash_mode: off (default) | always (AE ON_ALWAYS_FLASH + FLASH_MODE SINGLE) | single (AE ON +
 *   FLASH_MODE SINGLE) | auto (AE ON_AUTO_FLASH). The older `--ez flash true` means always.
 * - precapture: run the AE precapture sequence on the preview first (AE_PRECAPTURE_TRIGGER START, then
 *   wait for the AE to settle, at most 3 s), like apps do before an auto flash capture.
 * - manual: CONTROL_AE_MODE OFF with exposure_ns (default 10 ms) and iso (default 400).
 * - control_off: CONTROL_MODE OFF (no 3A at all), with the manual exposure above.
 * - intent: still | preview | video_record | video_snapshot | zsl | manual -> CONTROL_CAPTURE_INTENT;
 *   unset keeps the template's.
 * - vendor_key / vendor_value: a vendor request tag (byte array), e.g.
 *   com.vendor.camera.extension.night_request = hdr (a camera extension HDR request).
 */
data class ShotOptions(
    val flashMode: FlashMode = FlashMode.OFF,
    val precapture: Boolean = false,
    val manual: Boolean = false,
    val controlOff: Boolean = false,
    val exposureNs: Long = DEFAULT_EXPOSURE_NS,
    val iso: Int = DEFAULT_ISO,
    val captureIntent: Int? = null,
    val vendorKey: String? = null,
    val vendorValue: String? = null,
    val rawFormatOverride: RawFormat? = null
) {
    enum class FlashMode { OFF, ALWAYS, SINGLE, AUTO }

    fun resolveRawFormat(preference: RawFormat): RawFormat = rawFormatOverride ?: preference

    /** One line for the "CaptureTest" logs: only what differs from a plain still request. */
    fun describe(): String = buildList {
        if (flashMode != FlashMode.OFF) add("flash=${flashMode.name.lowercase()}")
        if (precapture) add("precapture")
        if (manual || controlOff) add("manual exp=${exposureNs}ns iso=$iso")
        if (controlOff) add("control_off")
        captureIntent?.let { add("intent=$it") }
        vendorKey?.let { add("vendor $it=$vendorValue") }
    }.joinToString(" ").ifEmpty { "plain" }

    companion object {
        const val DEFAULT_EXPOSURE_NS = 10_000_000L
        const val DEFAULT_ISO = 400

        // CaptureRequest.CONTROL_CAPTURE_INTENT_* values, kept here so the parsing stays a plain JVM test.
        private val INTENTS = mapOf(
            "custom" to 0, "preview" to 1, "still" to 2, "video_record" to 3,
            "video_snapshot" to 4, "zsl" to 5, "manual" to 6
        )

        fun parse(
            getInt: (String, Int) -> Int,
            getBoolean: (String, Boolean) -> Boolean,
            getString: (String) -> String?
        ): ShotOptions {
            val flashMode = when (getString("flash_mode")?.lowercase()) {
                "always" -> FlashMode.ALWAYS
                "single" -> FlashMode.SINGLE
                "auto" -> FlashMode.AUTO
                "off" -> FlashMode.OFF
                else -> if (getBoolean("flash", false)) FlashMode.ALWAYS else FlashMode.OFF
            }
            val exposure = getInt("exposure_ns", 0)
            val iso = getInt("iso", 0)
            return ShotOptions(
                flashMode = flashMode,
                precapture = getBoolean("precapture", false),
                manual = getBoolean("manual", false),
                controlOff = getBoolean("control_off", false),
                exposureNs = if (exposure > 0) exposure.toLong() else DEFAULT_EXPOSURE_NS,
                iso = if (iso > 0) iso else DEFAULT_ISO,
                captureIntent = getString("intent")?.lowercase()?.let { INTENTS[it] },
                vendorKey = getString("vendor_key")?.takeIf { it.isNotBlank() },
                vendorValue = getString("vendor_value"),
                rawFormatOverride = getString("raw_format")?.let(RawFormat::fromCode)
            )
        }
    }
}
