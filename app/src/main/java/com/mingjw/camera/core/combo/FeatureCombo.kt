package com.mingjw.camera.core.combo

import android.graphics.ImageFormat

/** Pure value types. android.util.Size / Range return zeros/nulls under JVM unit tests, so we keep our own. */
data class Dim(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height.toLong()
    override fun toString() = "${width}x${height}"
}

data class FpsRange(val lower: Int, val upper: Int) {
    override fun toString() = "[$lower, $upper]"
}

enum class StreamRole { PREVIEW, VIDEO, STILL, ANALYSIS }

enum class ConsumerType(val token: String) {
    SURFACE_TEXTURE("texture"),
    SURFACE_VIEW("view"),
    MEDIA_RECORDER("recorder"),
    MEDIA_CODEC("codec"),
    IMAGE_READER("reader");

    companion object {
        fun fromToken(token: String): ConsumerType? = entries.firstOrNull { it.token == token }
    }
}

object Formats {
    const val STREAM_USE_CASE_DEFAULT = 0L

    private val tokens = linkedMapOf(
        ImageFormat.PRIVATE to "priv",
        ImageFormat.JPEG to "jpeg",
        ImageFormat.JPEG_R to "jpeg_r",
        ImageFormat.YUV_420_888 to "yuv",
        ImageFormat.RAW_SENSOR to "raw",
        ImageFormat.YCBCR_P010 to "p010"
    )

    /** ITS-style token: priv / jpeg / jpeg_r / yuv / raw / p010, else fmt0x<hex>. */
    fun token(format: Int): String = tokens[format] ?: "fmt0x${Integer.toHexString(format)}"

    fun fromToken(token: String): Int? {
        tokens.entries.firstOrNull { it.value == token }?.let { return it.key }
        if (token.startsWith("fmt0x")) return token.removePrefix("fmt0x").toIntOrNull(16)
        return null
    }

    fun roleFor(format: Int, consumer: ConsumerType): StreamRole = when (consumer) {
        ConsumerType.MEDIA_RECORDER, ConsumerType.MEDIA_CODEC -> StreamRole.VIDEO
        ConsumerType.SURFACE_TEXTURE, ConsumerType.SURFACE_VIEW -> StreamRole.PREVIEW
        ConsumerType.IMAGE_READER ->
            if (format == ImageFormat.JPEG || format == ImageFormat.JPEG_R) StreamRole.STILL else StreamRole.ANALYSIS
    }
}

data class StreamSpec(
    val format: Int,
    val size: Dim,
    val role: StreamRole,
    val consumer: ConsumerType,
    val streamUseCase: Long = Formats.STREAM_USE_CASE_DEFAULT,
    val hlg10: Boolean = false
) {
    /** ITS log form, e.g. "priv:1920x1080". */
    fun toItsToken() = "${Formats.token(format)}:$size"

    /** Intent form, e.g. "priv:1920x1080@texture#uc=3!hlg10". */
    fun toSpecToken(): String {
        val sb = StringBuilder(toItsToken()).append('@').append(consumer.token)
        if (streamUseCase != Formats.STREAM_USE_CASE_DEFAULT) sb.append("#uc=").append(streamUseCase)
        if (hlg10) sb.append("!hlg10")
        return sb.toString()
    }
}

data class FeatureCombo(
    val cameraId: String,
    val streams: List<StreamSpec>,
    val fpsRange: FpsRange,
    val stabilizationMode: Int,
    val dynamicRangeProfile: Long
) {
    fun toItsString() = streams.joinToString("+") { it.toItsToken() }
    fun toSpecString() = streams.joinToString("+") { it.toSpecToken() }
    fun hasVideoStream() = streams.any { it.role == StreamRole.VIDEO }

    fun rawAnalysisStream(): StreamSpec? =
        streams.firstOrNull { it.format == ImageFormat.RAW_SENSOR && it.role == StreamRole.ANALYSIS }

    /** The dynamic-range profile a stream is configured with: the combo's profile if the stream opts in, else STANDARD. */
    fun streamProfile(spec: StreamSpec): Long = if (spec.hlg10) dynamicRangeProfile else STANDARD_PROFILE

    /** Profile of the on-screen stream; drives the window's HDR color mode. */
    fun previewProfile(): Long = streams.firstOrNull { it.role == StreamRole.PREVIEW }?.let { streamProfile(it) } ?: STANDARD_PROFILE

    /** True when the preview and the recording use different profiles, so what is on screen is not what is recorded. */
    fun previewVideoProfileMismatch(): Boolean {
        val video = streams.firstOrNull { it.role == StreamRole.VIDEO } ?: return false
        return streams.any { it.role == StreamRole.PREVIEW } && previewProfile() != streamProfile(video)
    }

    /**
     * VIDEO mode like the system camera: a dedicated recording stream while the preview keeps
     * running. Returns this combo unchanged if it already has a VIDEO stream; otherwise appends a
     * PRIVATE @recorder stream of [size] right after the last PRIVATE stream (ITS video_stream_index).
     */
    fun withVideoStream(size: Dim): FeatureCombo {
        if (hasVideoStream()) return this
        val lastPriv = streams.indexOfLast { it.format == ImageFormat.PRIVATE }
        val hlg10 = dynamicRangeProfile != STANDARD_PROFILE &&
            streams.any { it.format == ImageFormat.PRIVATE && it.hlg10 }
        val video = StreamSpec(ImageFormat.PRIVATE, size, StreamRole.VIDEO, ConsumerType.MEDIA_RECORDER, Formats.STREAM_USE_CASE_DEFAULT, hlg10)
        val newStreams = streams.toMutableList().apply { add(lastPriv + 1, video) }
        return copy(streams = newStreams)
    }

    /**
     * Adds a JPEG still stream for snapshots taken while recording. Analysis streams stay last,
     * matching the preview + recording + JPEG + analysis shape used by [ExtraComboPreset].
     * Returns this combo unchanged if it already has a STILL stream.
     */
    fun withStillStream(size: Dim): FeatureCombo {
        if (streams.any { it.role == StreamRole.STILL }) return this
        val insertAt = streams.indexOfFirst { it.role == StreamRole.ANALYSIS }.let {
            if (it >= 0) it else streams.size
        }
        val still = StreamSpec(ImageFormat.JPEG, size, StreamRole.STILL, ConsumerType.IMAGE_READER)
        val newStreams = streams.toMutableList().apply { add(insertAt, still) }
        return copy(streams = newStreams)
    }

    /**
     * Things the HAL may accept but this app cannot execute faithfully. Purely informational: the
     * selector shows them next to the support result and never blocks Open.
     */
    fun validationNotes(): List<String> {
        val notes = mutableListOf<String>()
        val recorderStreams = streams.count {
            it.consumer == ConsumerType.MEDIA_RECORDER || it.consumer == ConsumerType.MEDIA_CODEC
        }
        if (recorderStreams > 1) notes += "more than one recorder stream"
        return notes
    }

    companion object {
        private const val STANDARD_PROFILE = 1L // DynamicRangeProfiles.STANDARD

        /** ITS convention: the last PRIVATE stream records when there are two or more; everything else previews or reads. */
        fun defaultConsumers(formats: List<Int>): List<ConsumerType> {
            val privIndices = formats.indices.filter { formats[it] == ImageFormat.PRIVATE }
            val recorderIndex = if (privIndices.size >= 2) privIndices.last() else -1
            return formats.mapIndexed { i, f ->
                when {
                    f != ImageFormat.PRIVATE -> ConsumerType.IMAGE_READER
                    i == recorderIndex -> ConsumerType.MEDIA_RECORDER
                    else -> ConsumerType.SURFACE_TEXTURE
                }
            }
        }

        private val tokenRegex = Regex("""^([a-z_0-9]+):(\d+)x(\d+)(?:@([a-z]+))?(?:#uc=(\d+))?(!hlg10)?$""")

        /** Returns null on any malformed token. */
        fun parseSpec(
            cameraId: String,
            spec: String,
            fpsRange: FpsRange,
            stabilizationMode: Int,
            dynamicRangeProfile: Long
        ): FeatureCombo? {
            if (spec.isBlank()) return null
            data class Parsed(val format: Int, val size: Dim, val consumer: ConsumerType?, val useCase: Long, val hlg10: Boolean)
            val parsed = spec.split('+').map { token ->
                val m = tokenRegex.matchEntire(token.trim()) ?: return null
                val format = Formats.fromToken(m.groupValues[1]) ?: return null
                val w = m.groupValues[2].toIntOrNull() ?: return null
                val h = m.groupValues[3].toIntOrNull() ?: return null
                if (w <= 0 || h <= 0) return null
                val consumer = m.groupValues[4].takeIf { it.isNotEmpty() }?.let { ConsumerType.fromToken(it) ?: return null }
                val useCase = m.groupValues[5].takeIf { it.isNotEmpty() }?.toLongOrNull() ?: Formats.STREAM_USE_CASE_DEFAULT
                Parsed(format, Dim(w, h), consumer, useCase, m.groupValues[6].isNotEmpty())
            }
            val defaults = defaultConsumers(parsed.map { it.format })
            val streams = parsed.mapIndexed { i, p ->
                val consumer = p.consumer ?: defaults[i]
                StreamSpec(p.format, p.size, Formats.roleFor(p.format, consumer), consumer, p.useCase, p.hlg10)
            }
            return FeatureCombo(cameraId, streams, fpsRange, stabilizationMode, dynamicRangeProfile)
        }
    }
}
