# Feature Combination Runner Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the app pick one HAL-declared stream combination (+ fps range, HLG10, stabilization), check it with `CameraDeviceSetup.isSessionConfigurationSupported`, run it, and show measured fps — mirroring one iteration of CameraITS `test_feature_combination.py`.

**Architecture:** A new pure-Kotlin package `com.mingjw.camera.core.combo` holds the data model (`FeatureCombo`), HAL catalog merge logic, default role assignment, and an fps meter — all JVM-unit-testable. Thin Android adapters (`ComboCatalog.query`, `OutputConfigFactory`, `SessionSupportQuery`, `CameraEngine.startSession`) sit at the framework boundary. The legacy `stream_combo 1–7` intent path is untouched; the new path activates only when the `combo_spec` extra is present.

**Tech Stack:** Kotlin 2.2, AGP 8.5, minSdk/compileSdk 36, camera2 (`CameraDeviceSetup`, `MandatoryStreamCombination`, `SessionConfiguration`), JUnit 4 JVM unit tests with `unitTests.isReturnDefaultValues = true`, Material Components 1.10 (XML views, no Compose).

**Spec:** `docs/superpowers/specs/2026-09-21-feature-combination-runner-design.md`

## Global Constraints

- Compliance mode only: every size / fps / profile / mode shown in the UI comes from `CameraCharacteristics`. No free-text inputs.
- Existing intent extras keep their meaning: `camera_id`, `preview_width`, `preview_height`, `capture_width`, `capture_height`, `stream_combo` (1–7), `sync_switch`, `run_vts_stress`, `eis_mode`, `hdr_profile`. The scripts `stress_test_*.bat/.sh`, `vts_rapid_session_stress.*`, `vts_stream_tester.py` and `VtsSessionStressTester` must keep working.
- New extras: `combo_spec` (String), `fps_min` (Int), `fps_max` (Int).
- `isSessionConfigurationSupported` is called only for the currently selected combination, debounced 250 ms. Never loop over the catalog with it.
- **Deviation from spec (verified 2026-09-21):** with `isReturnDefaultValues = true`, `android.util.Size.getWidth()` returns 0 and `android.util.Range.getLower()` returns null in JVM tests. The combo model therefore uses its own `Dim(width, height)` and `FpsRange(lower, upper)` value classes; conversion to `android.util.Size` / `android.util.Range<Int>` happens only inside Android-side adapters.
- Framework `public static final` primitive constants (`ImageFormat.*`, `CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_*`, `DynamicRangeProfiles.STANDARD/HLG10`, `CameraDevice.TEMPLATE_*`) are compile-time constants and are safe to reference from pure code and tests.
- Build/test commands (Windows, Git Bash). `JAVA_HOME` is not set globally; use the Android Studio JBR:
  - Unit tests: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "<FQCN>"`
  - Compile only: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin --offline -q`
  - Install: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:installDebug --offline -q`
- Commit after every task. Commit only the files listed in the task (`git add <paths>`); the working tree already contains unrelated uncommitted changes that must not be swept in.
- Visual style: dark background `#121212`, accent `#FFCC00`, white text — matches the existing `activity_selector.xml`.

## File map

| Path | Responsibility |
|---|---|
| `app/src/main/java/com/mingjw/camera/core/combo/FeatureCombo.kt` | Pure model: `Dim`, `FpsRange`, `StreamRole`, `ConsumerType`, `Formats`, `StreamSpec`, `FeatureCombo` + ITS / spec string forms + parser |
| `app/src/main/java/com/mingjw/camera/core/combo/StreamRoleAssigner.kt` | Pure: default consumer / role / hlg10 / stabilization for a shape |
| `app/src/main/java/com/mingjw/camera/core/combo/ComboShape.kt` | Pure: `ShapeStream`, `ComboShape`, `CatalogSource`, `RawCombo`, `ComboCatalogMerge` |
| `app/src/main/java/com/mingjw/camera/core/combo/ComboCatalog.kt` | Android: reads `CameraCharacteristics` into `Catalog` |
| `app/src/main/java/com/mingjw/camera/core/combo/FpsMeter.kt` | Pure: sliding-window fps from sensor timestamps |
| `app/src/main/java/com/mingjw/camera/core/combo/OutputConfigFactory.kt` | Android: `OutputConfiguration` construction shared by query and real session; session-parameter application |
| `app/src/main/java/com/mingjw/camera/core/combo/SessionSupportQuery.kt` | Android: `CameraDeviceSetup.isSessionConfigurationSupported` wrapper |
| `core/MetadataProcessor.kt` | + fps meter |
| `core/LaunchOverrideManager.kt` | + `featureCombo` from `combo_spec` |
| `core/StreamManager.kt` | + role-keyed ImageReaders, off-screen SurfaceTexture, explicit size |
| `core/VideoRecorderController.kt` | + fps / hlg10 parameters |
| `core/CameraEngine.kt` | + `startSession(combo, surfaces)` + `onSessionConfigureFailed` |
| `core/StreamConfigurator.kt` | + `configureFromCombo` |
| `MainActivity.kt`, `res/layout/activity_main.xml` | + HUD, combo branch |
| `LegacySelectorActivity.kt`, `res/layout/activity_legacy_selector.xml` | Renamed current selector |
| `SelectorActivity.kt`, `res/layout/activity_selector.xml`, `res/layout/item_stream_row.xml` | New catalog-driven selector |
| `run_feature_combo.sh` | adb example for the new extras |
| `app/src/test/java/com/mingjw/camera/core/combo/*Test.kt` | JVM tests |

---

### Task 1: Pure model — `FeatureCombo` and string forms

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/combo/FeatureCombo.kt`
- Test: `app/src/test/java/com/mingjw/camera/core/combo/FeatureComboTest.kt`

**Interfaces:**
- Produces (used by every later task):
  - `data class Dim(val width: Int, val height: Int)` — `toString()` = `"1920x1080"`, `val area: Long`
  - `data class FpsRange(val lower: Int, val upper: Int)` — `toString()` = `"[30, 30]"`
  - `enum class StreamRole { PREVIEW, VIDEO, STILL, ANALYSIS }`
  - `enum class ConsumerType(val token: String) { SURFACE_TEXTURE("texture"), SURFACE_VIEW("view"), MEDIA_RECORDER("recorder"), MEDIA_CODEC("codec"), IMAGE_READER("reader") }`
  - `object Formats { fun token(format: Int): String; fun fromToken(token: String): Int?; fun roleFor(format: Int, consumer: ConsumerType): StreamRole; const val STREAM_USE_CASE_DEFAULT = 0L }`
  - `data class StreamSpec(val format: Int, val size: Dim, val role: StreamRole, val consumer: ConsumerType, val streamUseCase: Long = 0L, val hlg10: Boolean = false)`
  - `data class FeatureCombo(val cameraId: String, val streams: List<StreamSpec>, val fpsRange: FpsRange, val stabilizationMode: Int, val dynamicRangeProfile: Long)` with `toItsString()`, `toSpecString()`, `hasVideoStream()`, and `companion fun parseSpec(cameraId, spec, fpsRange, stabilizationMode, dynamicRangeProfile): FeatureCombo?`, `companion fun defaultConsumers(formats: List<Int>): List<ConsumerType>`

Spec-string grammar (one token per stream, joined by `+`):

```
<fmt>:<w>x<h>[@<consumer>][#uc=<long>][!hlg10]
fmt      := priv | jpeg | jpeg_r | yuv | raw | p010 | fmt<hex>
consumer := texture | view | recorder | codec | reader
```
Consumer omitted → `defaultConsumers` rule (last of ≥2 PRIV → `recorder`, other PRIV → `texture`, everything else → `reader`).

- [ ] **Step 1: Write the failing tests**

```kotlin
package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureComboTest {

    private fun priv(w: Int, h: Int, consumer: ConsumerType, hlg10: Boolean = false) = StreamSpec(
        format = ImageFormat.PRIVATE, size = Dim(w, h),
        role = Formats.roleFor(ImageFormat.PRIVATE, consumer), consumer = consumer, hlg10 = hlg10
    )

    private fun jpeg(w: Int, h: Int) = StreamSpec(
        format = ImageFormat.JPEG, size = Dim(w, h),
        role = StreamRole.STILL, consumer = ConsumerType.IMAGE_READER
    )

    @Test
    fun dimAndFpsRangeFormatting() {
        assertEquals("1920x1080", Dim(1920, 1080).toString())
        assertEquals(1920L * 1080L, Dim(1920, 1080).area)
        assertEquals("[30, 60]", FpsRange(30, 60).toString())
    }

    @Test
    fun itsStringMatchesCameraItsFormat() {
        val combo = FeatureCombo(
            cameraId = "0",
            streams = listOf(
                priv(1920, 1080, ConsumerType.SURFACE_TEXTURE),
                priv(3840, 2160, ConsumerType.MEDIA_RECORDER),
                jpeg(4096, 3072)
            ),
            fpsRange = FpsRange(30, 30),
            stabilizationMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON,
            dynamicRangeProfile = DynamicRangeProfiles.STANDARD
        )
        assertEquals("priv:1920x1080+priv:3840x2160+jpeg:4096x3072", combo.toItsString())
        assertTrue(combo.hasVideoStream())
    }

    @Test
    fun specStringRoundTrips() {
        val combo = FeatureCombo(
            cameraId = "0",
            streams = listOf(
                priv(1920, 1080, ConsumerType.SURFACE_TEXTURE, hlg10 = true),
                StreamSpec(ImageFormat.PRIVATE, Dim(3840, 2160), StreamRole.VIDEO, ConsumerType.MEDIA_CODEC, streamUseCase = 3L, hlg10 = true),
                jpeg(4096, 3072)
            ),
            fpsRange = FpsRange(30, 60),
            stabilizationMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION,
            dynamicRangeProfile = DynamicRangeProfiles.HLG10
        )
        val spec = combo.toSpecString()
        assertEquals("priv:1920x1080@texture!hlg10+priv:3840x2160@codec#uc=3!hlg10+jpeg:4096x3072@reader", spec)
        val parsed = FeatureCombo.parseSpec("0", spec, FpsRange(30, 60),
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION, DynamicRangeProfiles.HLG10)
        assertEquals(combo, parsed)
    }

    @Test
    fun parseWithoutConsumerUsesDefaults() {
        val parsed = FeatureCombo.parseSpec("0", "priv:1920x1080+priv:1920x1080+yuv:1920x1080",
            FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, DynamicRangeProfiles.STANDARD)!!
        assertEquals(listOf(ConsumerType.SURFACE_TEXTURE, ConsumerType.MEDIA_RECORDER, ConsumerType.IMAGE_READER),
            parsed.streams.map { it.consumer })
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.VIDEO, StreamRole.ANALYSIS),
            parsed.streams.map { it.role })
    }

    @Test
    fun singlePrivDefaultsToTexturePreview() {
        val parsed = FeatureCombo.parseSpec("0", "priv:1280x720",
            FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, DynamicRangeProfiles.STANDARD)!!
        assertEquals(ConsumerType.SURFACE_TEXTURE, parsed.streams[0].consumer)
        assertEquals(StreamRole.PREVIEW, parsed.streams[0].role)
    }

    @Test
    fun unknownFormatUsesHexTokenAndRoundTrips() {
        assertEquals("p010", Formats.token(ImageFormat.YCBCR_P010))
        assertEquals("fmt0x7f", Formats.token(0x7f))
        assertEquals(0x7f, Formats.fromToken("fmt0x7f"))
        assertEquals(ImageFormat.JPEG_R, Formats.fromToken("jpeg_r"))
        assertNull(Formats.fromToken("bogus"))
    }

    @Test
    fun malformedSpecReturnsNull() {
        val bad = listOf("", "priv", "priv:abc", "priv:1920x", "nope:1x1", "priv:1x1@rocket", "priv:1x1#uc=x")
        for (s in bad) assertNull("expected null for '$s'", FeatureCombo.parseSpec("0", s,
            FpsRange(30, 30), CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, DynamicRangeProfiles.STANDARD))
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.FeatureComboTest"`
Expected: compilation FAILS with `Unresolved reference: Dim` (and friends).

- [ ] **Step 3: Write the model**

```kotlin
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

    companion object {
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
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.FeatureComboTest"`
Expected: `BUILD SUCCESSFUL`, 7 tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/combo/FeatureCombo.kt app/src/test/java/com/mingjw/camera/core/combo/FeatureComboTest.kt
git commit -m "feat(combo): add FeatureCombo model with ITS and intent string forms"
```

---

### Task 2: Pure catalog shapes and merge logic

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/combo/ComboShape.kt`
- Test: `app/src/test/java/com/mingjw/camera/core/combo/ComboCatalogMergeTest.kt`

**Interfaces:**
- Consumes: `Dim` (Task 1)
- Produces:
  - `enum class CatalogSource { MANDATORY, TEN_BIT, PREVIEW_STABILIZATION }`
  - `data class ShapeStream(val format: Int, val sizes: List<Dim>, val is10BitCapable: Boolean)`
  - `data class ComboShape(val signature: String, val streams: List<ShapeStream>, val sources: Set<CatalogSource>)` with `label(): String` = `"priv+priv+jpeg  [10-bit] [EIS]"`
  - `data class RawCombo(val streams: List<ShapeStream>, val hasInput: Boolean, val source: CatalogSource)`
  - `object ComboCatalogMerge { fun merge(raw: List<RawCombo>): List<ComboShape> }`

- [ ] **Step 1: Write the failing tests**

```kotlin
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
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.ComboCatalogMergeTest"`
Expected: compilation FAILS with `Unresolved reference: ShapeStream`.

- [ ] **Step 3: Implement**

```kotlin
package com.mingjw.camera.core.combo

import android.graphics.ImageFormat

enum class CatalogSource { MANDATORY, TEN_BIT, PREVIEW_STABILIZATION }

/** One position inside a combination shape: format plus every size the HAL listed for it. */
data class ShapeStream(val format: Int, val sizes: List<Dim>, val is10BitCapable: Boolean)

data class ComboShape(val signature: String, val streams: List<ShapeStream>, val sources: Set<CatalogSource>) {
    fun label(): String {
        val tags = buildList {
            if (CatalogSource.TEN_BIT in sources) add("[10-bit]")
            if (CatalogSource.PREVIEW_STABILIZATION in sources) add("[EIS]")
        }
        return if (tags.isEmpty()) signature else "$signature  ${tags.joinToString(" ")}"
    }
}

/** A single MandatoryStreamCombination flattened into pure data. */
data class RawCombo(val streams: List<ShapeStream>, val hasInput: Boolean, val source: CatalogSource)

object ComboCatalogMerge {
    fun signatureOf(formats: List<Int>) = formats.joinToString("+") { Formats.token(it) }

    fun merge(raw: List<RawCombo>): List<ComboShape> {
        val usable = raw.filter { !it.hasInput && it.streams.isNotEmpty() && it.streams[0].format == ImageFormat.PRIVATE }
        val groups = usable.groupBy { signatureOf(it.streams.map { s -> s.format }) }
        return groups.map { (signature, combos) ->
            val positions = combos[0].streams.indices.map { i ->
                val format = combos[0].streams[i].format
                val sizes = combos.flatMap { it.streams[i].sizes }.distinct().sortedByDescending { it.area }
                val tenBit = combos.any { it.streams[i].is10BitCapable }
                ShapeStream(format, sizes, tenBit)
            }
            ComboShape(signature, positions, combos.map { it.source }.toSet())
        }.sortedWith(compareBy({ it.streams.size }, { it.signature }))
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.ComboCatalogMergeTest"`
Expected: 4 tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/combo/ComboShape.kt app/src/test/java/com/mingjw/camera/core/combo/ComboCatalogMergeTest.kt
git commit -m "feat(combo): add pure catalog shapes and mandatory-combination merge"
```

---

### Task 3: Pure default assignment — `StreamRoleAssigner`

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/combo/StreamRoleAssigner.kt`
- Test: `app/src/test/java/com/mingjw/camera/core/combo/StreamRoleAssignerTest.kt`

**Interfaces:**
- Consumes: `ComboShape`, `ShapeStream` (Task 2); `StreamSpec`, `FeatureCombo.defaultConsumers`, `Formats.roleFor` (Task 1)
- Produces:
  - `data class Defaults(val streams: List<StreamSpec>, val stabilizationMode: Int)`
  - `object StreamRoleAssigner { fun assignDefaults(shape: ComboShape, hlg10: Boolean, wantStabilization: Boolean): Defaults }`

Rules (from spec): consumers via `FeatureCombo.defaultConsumers`; size = largest candidate; `hlg10` only on PRIVATE streams with `is10BitCapable`; use case DEFAULT; stabilization `OFF` if not wanted, `PREVIEW_STABILIZATION` if the video stream index is 0 (single PRIV: preview doubles as video), else `ON`.

- [ ] **Step 1: Write the failing tests**

```kotlin
package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamRoleAssignerTest {

    private val fhd = Dim(1920, 1080)
    private val hd = Dim(1280, 720)
    private val uhd = Dim(3840, 2160)

    private fun shape(vararg streams: ShapeStream) =
        ComboShape(ComboCatalogMerge.signatureOf(streams.map { it.format }), streams.toList(), setOf(CatalogSource.MANDATORY))

    @Test
    fun singlePrivIsPreviewWithPreviewStabilization() {
        val d = StreamRoleAssigner.assignDefaults(shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd, hd), true)), hlg10 = true, wantStabilization = true)
        assertEquals(1, d.streams.size)
        assertEquals(StreamRole.PREVIEW, d.streams[0].role)
        assertEquals(ConsumerType.SURFACE_TEXTURE, d.streams[0].consumer)
        assertEquals(fhd, d.streams[0].size)
        assertEquals(true, d.streams[0].hlg10)
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION, d.stabilizationMode)
    }

    @Test
    fun privPlusJpeg() {
        val d = StreamRoleAssigner.assignDefaults(
            shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd), false), ShapeStream(ImageFormat.JPEG, listOf(Dim(4096, 3072)), false)),
            hlg10 = true, wantStabilization = false)
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.STILL), d.streams.map { it.role })
        assertEquals(listOf(false, false), d.streams.map { it.hlg10 })   // not 10-bit capable → no HLG10
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, d.stabilizationMode)
    }

    @Test
    fun twoPrivLastOneRecordsWithStabilizationOn() {
        val d = StreamRoleAssigner.assignDefaults(
            shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd), true), ShapeStream(ImageFormat.PRIVATE, listOf(uhd, fhd), true)),
            hlg10 = true, wantStabilization = true)
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.VIDEO), d.streams.map { it.role })
        assertEquals(listOf(ConsumerType.SURFACE_TEXTURE, ConsumerType.MEDIA_RECORDER), d.streams.map { it.consumer })
        assertEquals(uhd, d.streams[1].size)
        assertEquals(listOf(true, true), d.streams.map { it.hlg10 })
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, d.stabilizationMode)
    }

    @Test
    fun privYuvPriv() {
        val d = StreamRoleAssigner.assignDefaults(
            shape(ShapeStream(ImageFormat.PRIVATE, listOf(fhd), false),
                  ShapeStream(ImageFormat.YUV_420_888, listOf(fhd), false),
                  ShapeStream(ImageFormat.PRIVATE, listOf(fhd), false)),
            hlg10 = false, wantStabilization = true)
        assertEquals(listOf(StreamRole.PREVIEW, StreamRole.ANALYSIS, StreamRole.VIDEO), d.streams.map { it.role })
        assertEquals(listOf(Formats.STREAM_USE_CASE_DEFAULT, Formats.STREAM_USE_CASE_DEFAULT, Formats.STREAM_USE_CASE_DEFAULT),
            d.streams.map { it.streamUseCase })
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, d.stabilizationMode)
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.StreamRoleAssignerTest"`
Expected: compilation FAILS with `Unresolved reference: StreamRoleAssigner`.

- [ ] **Step 3: Implement**

```kotlin
package com.mingjw.camera.core.combo

import android.graphics.ImageFormat
import android.hardware.camera2.CameraMetadata

data class Defaults(val streams: List<StreamSpec>, val stabilizationMode: Int)

/** Produces the ITS-convention defaults for a shape. The UI may override any field afterwards. */
object StreamRoleAssigner {
    fun assignDefaults(shape: ComboShape, hlg10: Boolean, wantStabilization: Boolean): Defaults {
        val formats = shape.streams.map { it.format }
        val consumers = FeatureCombo.defaultConsumers(formats)
        val streams = shape.streams.mapIndexed { i, s ->
            val consumer = consumers[i]
            StreamSpec(
                format = s.format,
                size = s.sizes.first(),
                role = Formats.roleFor(s.format, consumer),
                consumer = consumer,
                streamUseCase = Formats.STREAM_USE_CASE_DEFAULT,
                hlg10 = hlg10 && s.format == ImageFormat.PRIVATE && s.is10BitCapable
            )
        }
        val videoIndex = streams.indexOfFirst { it.role == StreamRole.VIDEO }.let { if (it < 0) 0 else it }
        val stabilization = when {
            !wantStabilization -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            videoIndex == 0 -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
        }
        return Defaults(streams, stabilization)
    }
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.StreamRoleAssignerTest"`
Expected: 4 tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/combo/StreamRoleAssigner.kt app/src/test/java/com/mingjw/camera/core/combo/StreamRoleAssignerTest.kt
git commit -m "feat(combo): add ITS-convention default role assignment"
```

---

### Task 4: `FpsMeter` and `MetadataProcessor` integration

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/combo/FpsMeter.kt`
- Modify: `app/src/main/java/com/mingjw/camera/core/MetadataProcessor.kt` (whole file, 29 lines)
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt:139-148` (listener signature)
- Test: `app/src/test/java/com/mingjw/camera/core/combo/FpsMeterTest.kt`

**Interfaces:**
- Produces:
  - `class FpsMeter(private val window: Int = 30) { fun onTimestamp(ns: Long): Double?; fun reset() }`
  - `MetadataProcessor.MetadataListener.onMetadataAvailable(result: TotalCaptureResult, fps: Double?)`
  - `MetadataProcessor.resetFps()`

- [ ] **Step 1: Write the failing tests**

```kotlin
package com.mingjw.camera.core.combo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FpsMeterTest {
    private val frame30 = 33_333_333L   // ns per frame at 30 fps

    @Test
    fun nullUntilTwoSamples() {
        val m = FpsMeter()
        assertNull(m.onTimestamp(0L))
        assertEquals(30.0, m.onTimestamp(frame30)!!, 0.01)
    }

    @Test
    fun exactThirtyFpsOverFullWindow() {
        val m = FpsMeter(window = 30)
        var fps: Double? = null
        for (i in 0 until 30) fps = m.onTimestamp(i * frame30)
        assertEquals(30.0, fps!!, 0.01)
    }

    @Test
    fun windowSlidesAfterWraparound() {
        val m = FpsMeter(window = 4)
        for (i in 0 until 4) m.onTimestamp(i * frame30)          // 30 fps
        // now 60 fps frames; after 3 more only the 4 newest are kept → mixed, after 4 more → pure 60
        val frame60 = frame30 / 2
        var t = 3 * frame30
        var fps: Double? = null
        for (i in 0 until 4) { t += frame60; fps = m.onTimestamp(t) }
        assertEquals(60.0, fps!!, 0.01)
    }

    @Test
    fun resetForgetsHistory() {
        val m = FpsMeter()
        m.onTimestamp(0L); m.onTimestamp(frame30)
        m.reset()
        assertNull(m.onTimestamp(10L * frame30))
    }

    @Test
    fun nonMonotonicTimestampResets() {
        val m = FpsMeter()
        m.onTimestamp(5 * frame30); m.onTimestamp(6 * frame30)
        assertNull(m.onTimestamp(0L))          // timestamp went backwards → history dropped
        assertEquals(30.0, m.onTimestamp(frame30)!!, 0.01)
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.FpsMeterTest"`
Expected: compilation FAILS with `Unresolved reference: FpsMeter`.

- [ ] **Step 3: Implement `FpsMeter`**

```kotlin
package com.mingjw.camera.core.combo

/**
 * Sliding-window frame rate from SENSOR_TIMESTAMP values, computed the same way
 * CameraITS validates metadata fps: (n-1) * 1e9 / (t_last - t_first).
 */
class FpsMeter(private val window: Int = 30) {
    private val stamps = ArrayDeque<Long>(window)

    @Synchronized
    fun onTimestamp(ns: Long): Double? {
        if (stamps.isNotEmpty() && ns <= stamps.last()) stamps.clear()
        stamps.addLast(ns)
        while (stamps.size > window) stamps.removeFirst()
        if (stamps.size < 2) return null
        val span = stamps.last() - stamps.first()
        if (span <= 0L) return null
        return (stamps.size - 1) * 1_000_000_000.0 / span
    }

    @Synchronized
    fun reset() = stamps.clear()
}
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.combo.FpsMeterTest"`
Expected: 5 tests pass.

- [ ] **Step 5: Wire the meter into `MetadataProcessor`**

Replace the whole file:

```kotlin
package com.mingjw.camera.core

import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import com.mingjw.camera.core.combo.FpsMeter

class MetadataProcessor {

    interface MetadataListener {
        /** [fps] is null until at least two frames have arrived since the last [resetFps]. */
        fun onMetadataAvailable(result: TotalCaptureResult, fps: Double?)
    }

    private var listener: MetadataListener? = null
    private val fpsMeter = FpsMeter()

    fun setListener(listener: MetadataListener?) {
        this.listener = listener
    }

    /** Call when a new capture session starts so stale timestamps do not skew the first readings. */
    fun resetFps() = fpsMeter.reset()

    fun processResult(result: TotalCaptureResult) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
        val fps = if (ts != null) fpsMeter.onTimestamp(ts) else null
        listener?.onMetadataAvailable(result, fps)
    }
}
```

- [ ] **Step 6: Update the listener in `MainActivity`**

In `MainActivity.initEngine()` replace the `metadataProcessor.setListener` block (lines 139–148) with:

```kotlin
        cameraEngine.metadataProcessor.setListener(object : MetadataProcessor.MetadataListener {
            override fun onMetadataAvailable(result: TotalCaptureResult, fps: Double?) {
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val activeId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "-"
                val fpsText = if (fps == null) "--" else String.format("%.2f", fps)
                runOnUiThread {
                    txtHalMetadata.text = "ISO $iso, Shutter ${shutter?.div(1000000)}ms, ID: $activeId, ${fpsText} fps"
                }
            }
        })
```

- [ ] **Step 7: Compile and run all unit tests**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --offline -q`
Expected: no output, exit 0 (existing `StreamManagerTest` + the four new test classes pass).

- [ ] **Step 8: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/combo/FpsMeter.kt app/src/test/java/com/mingjw/camera/core/combo/FpsMeterTest.kt app/src/main/java/com/mingjw/camera/core/MetadataProcessor.kt app/src/main/java/com/mingjw/camera/MainActivity.kt
git commit -m "feat: measure live fps from SENSOR_TIMESTAMP in MetadataProcessor"
```

---

### Task 5: Android catalog reader — `ComboCatalog`

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/combo/ComboCatalog.kt`

**Interfaces:**
- Consumes: `RawCombo`, `ShapeStream`, `ComboShape`, `CatalogSource`, `ComboCatalogMerge` (Task 2); `Dim`, `FpsRange` (Task 1)
- Produces:
  - `data class Catalog(val shapes: List<ComboShape>, val fpsRanges: List<FpsRange>, val dynamicRangeProfiles: List<Long>, val stabilizationModes: List<Int>, val streamUseCases: List<Long>, val deviceSetupSupported: Boolean)`
  - `object ComboCatalog { fun query(cameraManager: CameraManager, cameraId: String): Catalog }`
  - `fun Size.toDim(): Dim`, `fun Dim.toSize(): Size`, `fun Range<Int>.toFpsRange(): FpsRange`, `fun FpsRange.toRange(): Range<Int>` (top-level in the same file)

No JVM test (everything here is framework calls). Verified by compile here and on-device in Task 11.

- [ ] **Step 1: Implement**

```kotlin
package com.mingjw.camera.core.combo

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MandatoryStreamCombination
import android.util.Log
import android.util.Range
import android.util.Size

fun Size.toDim() = Dim(width, height)
fun Dim.toSize() = Size(width, height)
fun Range<Int>.toFpsRange() = FpsRange(lower, upper)
fun FpsRange.toRange(): Range<Int> = Range(lower, upper)

/** Everything the selector UI may offer for one camera, all read from the HAL. */
data class Catalog(
    val shapes: List<ComboShape>,
    val fpsRanges: List<FpsRange>,
    val dynamicRangeProfiles: List<Long>,
    val stabilizationModes: List<Int>,
    val streamUseCases: List<Long>,
    val deviceSetupSupported: Boolean
)

object ComboCatalog {
    private const val TAG = "ComboCatalog"

    fun query(cameraManager: CameraManager, cameraId: String): Catalog {
        val chars = cameraManager.getCameraCharacteristics(cameraId)

        val raw = mutableListOf<RawCombo>()
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS), CatalogSource.MANDATORY)
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_TEN_BIT_OUTPUT_STREAM_COMBINATIONS), CatalogSource.TEN_BIT)
        raw += flatten(chars.get(CameraCharacteristics.SCALER_MANDATORY_PREVIEW_STABILIZATION_OUTPUT_STREAM_COMBINATIONS), CatalogSource.PREVIEW_STABILIZATION)
        val shapes = ComboCatalogMerge.merge(raw)
        Log.d(TAG, "camera $cameraId: ${raw.size} mandatory combos → ${shapes.size} shapes: ${shapes.map { it.signature }}")

        // ITS lists 30/60-capped ranges first (_FPS_30_60); keep that order, then everything else by upper bound.
        val fpsRanges = (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray())
            .map { it.toFpsRange() }
            .sortedWith(compareBy({ if (it.upper == 30 || it.upper == 60) 0 else 1 }, { it.upper }, { it.lower }))

        val profiles = mutableListOf(DynamicRangeProfiles.STANDARD)
        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles
            ?.filter { it != DynamicRangeProfiles.STANDARD }?.sorted()?.let { profiles += it }

        val stab = mutableListOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.filter { it != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF }?.sorted()?.let { stab += it }

        val useCases = chars.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)?.toList()
            ?.ifEmpty { null } ?: listOf(Formats.STREAM_USE_CASE_DEFAULT)

        val setupSupported = try {
            cameraManager.isCameraDeviceSetupSupported(cameraId)
        } catch (e: Exception) {
            Log.w(TAG, "isCameraDeviceSetupSupported failed", e); false
        }

        return Catalog(shapes, fpsRanges, profiles, stab, useCases, setupSupported)
    }

    private fun flatten(combos: Array<MandatoryStreamCombination>?, source: CatalogSource): List<RawCombo> =
        combos.orEmpty().map { combo ->
            val infos = combo.streamsInformation
            RawCombo(
                streams = infos.map { info ->
                    ShapeStream(info.format, info.availableSizes.map { it.toDim() }, info.is10BitCapable)
                },
                hasInput = combo.isReprocessable || infos.any { it.isInput },
                source = source
            )
        }
}
```

- [ ] **Step 2: Compile**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin --offline -q`
Expected: exit 0, no errors.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/combo/ComboCatalog.kt
git commit -m "feat(combo): read mandatory stream combinations, fps ranges and profiles into a Catalog"
```

---

### Task 6: `OutputConfigFactory` and `SessionSupportQuery`

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/combo/OutputConfigFactory.kt`
- Create: `app/src/main/java/com/mingjw/camera/core/combo/SessionSupportQuery.kt`

**Interfaces:**
- Consumes: `FeatureCombo`, `StreamSpec`, `ConsumerType`, `StreamRole`, `Formats` (Task 1); `toSize()`, `toRange()` (Task 5)
- Produces:
  - `object OutputConfigFactory { fun surfaceless(spec, profile): OutputConfiguration; fun withSurface(spec, surface, profile): OutputConfiguration; fun templateFor(combo): Int; fun applySessionParams(builder: CaptureRequest.Builder, combo) }`
  - `sealed class SupportResult { object Supported; object NotSupported; data class Unavailable(val reason: String) }`
  - `class SessionSupportQuery(cameraManager: CameraManager) { fun check(combo: FeatureCombo): SupportResult }`

The factory is the single place that maps `StreamSpec` → `OutputConfiguration`; Task 8 (`CameraEngine.startSession`) must reuse `withSurface` + `applySessionParams` so query and execution cannot drift.

- [ ] **Step 1: Implement `OutputConfigFactory`**

```kotlin
package com.mingjw.camera.core.combo

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.media.MediaCodec
import android.media.MediaRecorder
import android.view.Surface
import android.view.SurfaceHolder

/** Single source of truth for turning a StreamSpec into an OutputConfiguration. */
object OutputConfigFactory {

    /** Surface-less config, valid for CameraDeviceSetup.isSessionConfigurationSupported. */
    fun surfaceless(spec: StreamSpec, dynamicRangeProfile: Long): OutputConfiguration {
        val size = spec.size.toSize()
        val cfg = when (spec.consumer) {
            ConsumerType.SURFACE_TEXTURE -> OutputConfiguration(size, SurfaceTexture::class.java)
            ConsumerType.SURFACE_VIEW -> OutputConfiguration(size, SurfaceHolder::class.java)
            ConsumerType.MEDIA_RECORDER -> OutputConfiguration(size, MediaRecorder::class.java)
            ConsumerType.MEDIA_CODEC -> OutputConfiguration(size, MediaCodec::class.java)
            ConsumerType.IMAGE_READER -> OutputConfiguration(spec.format, size)
        }
        return decorate(cfg, spec, dynamicRangeProfile)
    }

    /** Real config for createCaptureSession. */
    fun withSurface(spec: StreamSpec, surface: Surface, dynamicRangeProfile: Long): OutputConfiguration =
        decorate(OutputConfiguration(surface), spec, dynamicRangeProfile)

    private fun decorate(cfg: OutputConfiguration, spec: StreamSpec, dynamicRangeProfile: Long): OutputConfiguration {
        cfg.dynamicRangeProfile = if (spec.hlg10) dynamicRangeProfile else DynamicRangeProfiles.STANDARD
        if (spec.streamUseCase != Formats.STREAM_USE_CASE_DEFAULT) cfg.streamUseCase = spec.streamUseCase
        return cfg
    }

    fun templateFor(combo: FeatureCombo): Int =
        if (combo.hasVideoStream()) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW

    /** The two session parameters ITS passes to is_stream_combination_supported. */
    fun applySessionParams(builder: CaptureRequest.Builder, combo: FeatureCombo) {
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, combo.fpsRange.toRange())
        builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, combo.stabilizationMode)
    }
}
```

- [ ] **Step 2: Implement `SessionSupportQuery`**

```kotlin
package com.mingjw.camera.core.combo

import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.SessionConfiguration
import android.util.Log

sealed class SupportResult {
    object Supported : SupportResult()
    object NotSupported : SupportResult()
    /** Query could not be made — maps to ITS SUPPORT_UNKNOWN. */
    data class Unavailable(val reason: String) : SupportResult()
}

/**
 * Thin wrapper over CameraDeviceSetup.isSessionConfigurationSupported.
 * Each call costs milliseconds; callers must debounce and never sweep the catalog with it.
 */
class SessionSupportQuery(private val cameraManager: CameraManager) {

    fun check(combo: FeatureCombo): SupportResult {
        return try {
            if (!cameraManager.isCameraDeviceSetupSupported(combo.cameraId)) {
                return SupportResult.Unavailable("CameraDeviceSetup not supported for camera ${combo.cameraId}")
            }
            val setup = cameraManager.getCameraDeviceSetup(combo.cameraId)
            val outputs = combo.streams.map { OutputConfigFactory.surfaceless(it, combo.dynamicRangeProfile) }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs)
            val params = setup.createCaptureRequest(OutputConfigFactory.templateFor(combo))
            OutputConfigFactory.applySessionParams(params, combo)
            config.setSessionParameters(params.build())
            val supported = setup.isSessionConfigurationSupported(config)
            Log.d(TAG, "${combo.toItsString()} fps=${combo.fpsRange} stab=${combo.stabilizationMode} hdr=${combo.dynamicRangeProfile} → $supported")
            if (supported) SupportResult.Supported else SupportResult.NotSupported
        } catch (e: Exception) {
            Log.w(TAG, "query failed for ${combo.toItsString()}", e)
            SupportResult.Unavailable("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private companion object { const val TAG = "SessionSupportQuery" }
}
```

- [ ] **Step 3: Compile**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin --offline -q`
Expected: exit 0.

- [ ] **Step 4: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/combo/OutputConfigFactory.kt app/src/main/java/com/mingjw/camera/core/combo/SessionSupportQuery.kt
git commit -m "feat(combo): add OutputConfiguration factory and CameraDeviceSetup support query"
```

---

### Task 7: `LaunchOverrideManager` reads `combo_spec`

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/LaunchOverrideManager.kt` (whole file, 55 lines)

**Interfaces:**
- Consumes: `FeatureCombo.parseSpec`, `FpsRange` (Task 1)
- Produces: `LaunchOverrideManager.featureCombo: FeatureCombo?` (null → legacy path). Extras `combo_spec`, `fps_min`, `fps_max`.

`readFromIntent` today only parses anything when `camera_id` is present; keep that gate (all scripts pass it). Legacy fields are still parsed exactly as before so `stream_combo` / `run_vts_stress` keep working.

- [ ] **Step 1: Implement**

Replace the whole file:

```kotlin
package com.mingjw.camera.core

import android.content.Intent
import android.hardware.camera2.CameraMetadata
import android.util.Log
import android.util.Size
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.FpsRange

class LaunchOverrideManager {
    var cameraId: String = "0"
        private set
    var previewSize: Size? = null
        private set
    var captureSize: Size? = null
        private set
    var eisMode: Int = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        private set
    var hdrProfile: Long = 1L // STANDARD
        private set
    var streamCombo: Int = 0
        private set
    var syncSwitch: Boolean = false
        private set
    var runVtsStress: Boolean = false
        private set

    /** Non-null only when the intent carried a parsable `combo_spec`; selects the feature-combination path. */
    var featureCombo: FeatureCombo? = null
        private set

    fun readFromIntent(intent: Intent) {
        val intentCameraId = intent.getStringExtra("camera_id")
        Log.d("LaunchOverrideManager", "readFromIntent: intentCameraId = $intentCameraId")
        if (intentCameraId != null) {
            cameraId = intentCameraId
            val pWidth = intent.getIntExtra("preview_width", -1)
            val pHeight = intent.getIntExtra("preview_height", -1)
            val cWidth = intent.getIntExtra("capture_width", -1)
            val cHeight = intent.getIntExtra("capture_height", -1)
            
            eisMode = intent.getIntExtra("eis_mode", CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            hdrProfile = intent.getLongExtra("hdr_profile", 1L)
            streamCombo = intent.getIntExtra("stream_combo", 0)
            syncSwitch = intent.getBooleanExtra("sync_switch", false)
            runVtsStress = intent.getBooleanExtra("run_vts_stress", false)

            Log.d("LaunchOverrideManager", "readFromIntent: parsed pSize=${pWidth}x${pHeight}, cSize=${cWidth}x${cHeight}, eis=$eisMode, hdr=$hdrProfile, combo=$streamCombo, sync=$syncSwitch, vts=$runVtsStress")

            previewSize = if (pWidth > 0 && pHeight > 0) Size(pWidth, pHeight) else null
            captureSize = if (cWidth > 0 && cHeight > 0) Size(cWidth, cHeight) else null

            featureCombo = readCombo(intent)
        }
    }

    private fun readCombo(intent: Intent): FeatureCombo? {
        val spec = intent.getStringExtra("combo_spec") ?: return null
        val fps = FpsRange(intent.getIntExtra("fps_min", 30), intent.getIntExtra("fps_max", 30))
        val combo = FeatureCombo.parseSpec(cameraId, spec, fps, eisMode, hdrProfile)
        if (combo == null) {
            Log.e("LaunchOverrideManager", "combo_spec unparsable, falling back to legacy path: '$spec'")
        } else {
            Log.d("LaunchOverrideManager", "readFromIntent: combo=${combo.toItsString()} fps=$fps")
        }
        return combo
    }

    fun clearOverrides() {
        previewSize = null
        captureSize = null
        eisMode = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        hdrProfile = 1L
        featureCombo = null
    }
}
```

- [ ] **Step 2: Compile**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin --offline -q`
Expected: exit 0.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/LaunchOverrideManager.kt
git commit -m "feat: parse combo_spec/fps_min/fps_max intent extras into a FeatureCombo"
```

---

### Task 8: `StreamManager` role readers and `VideoRecorderController` fps/HLG10

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/StreamManager.kt:86-106`
- Modify: `app/src/main/java/com/mingjw/camera/core/VideoRecorderController.kt:36-61`
- Test: `app/src/test/java/com/mingjw/camera/core/StreamManagerTest.kt` (must still pass unchanged)

**Interfaces:**
- Consumes: `StreamRole` (Task 1)
- Produces:
  - `StreamManager.setupRoleImageReader(role: StreamRole, handler: Handler, format: Int, size: Size, listener: ImageReader.OnImageAvailableListener): Surface`
  - `StreamManager.createOffscreenSurface(size: Size): Surface`
  - `VideoRecorderController.prepareMediaRecorder(videoSize: Size?, fps: Int = 30, hlg10: Boolean = false): Boolean`
  - `VideoRecorderController.bitRateFor(width: Int, height: Int, fps: Int): Int` (companion, pure)
- The legacy `setupImageReader(handler, format, listener)` and its `imageReader` field are untouched.

- [ ] **Step 1: Extend `StreamManager`**

Replace lines 86–106 (from `private var currentSurface` to the end of the class) with:

```kotlin
    private var currentSurface: Surface? = null

    fun setupImageReader(handler: Handler, format: Int = ImageFormat.JPEG, listener: ImageReader.OnImageAvailableListener): Surface {
        if (imageReader == null) {
            val size = captureSize ?: Size(1920, 1080)
            imageReader = ImageReader.newInstance(size.width, size.height, format, 2)
            currentSurface = imageReader!!.surface
        }
        imageReader?.setOnImageAvailableListener(listener, handler)
        return currentSurface!!
    }

    fun getCaptureSurface(): Surface? = currentSurface

    // --- Feature-combination path: one reader per role, explicit size, released together ---

    private val roleReaders = mutableMapOf<StreamRole, ImageReader>()
    private val offscreenTextures = mutableListOf<SurfaceTexture>()
    private val offscreenSurfaces = mutableListOf<Surface>()

    /** Creates (or replaces) the ImageReader backing [role] at exactly [size]. */
    fun setupRoleImageReader(
        role: StreamRole,
        handler: Handler,
        format: Int,
        size: Size,
        listener: ImageReader.OnImageAvailableListener
    ): Surface {
        roleReaders.remove(role)?.close()
        val reader = ImageReader.newInstance(size.width, size.height, format, 3)
        reader.setOnImageAvailableListener(listener, handler)
        roleReaders[role] = reader
        return reader.surface
    }

    fun getRoleSurface(role: StreamRole): Surface? = roleReaders[role]?.surface

    /** Swap the listener without recreating the reader (the session keeps its Surface). */
    fun setRoleImageListener(role: StreamRole, handler: Handler, listener: ImageReader.OnImageAvailableListener) {
        roleReaders[role]?.setOnImageAvailableListener(listener, handler)
    }

    /** A SurfaceTexture nobody draws; used for extra PREVIEW streams and as a fallback VIDEO target. */
    fun createOffscreenSurface(size: Size): Surface {
        val texture = SurfaceTexture(false).apply { setDefaultBufferSize(size.width, size.height) }
        val surface = Surface(texture)
        offscreenTextures += texture
        offscreenSurfaces += surface
        return surface
    }

    fun release() {
        imageReader?.close()
        imageReader = null
        mediaRecorder?.release()
        mediaRecorder = null
        roleReaders.values.forEach { it.close() }
        roleReaders.clear()
        offscreenSurfaces.forEach { it.release() }
        offscreenSurfaces.clear()
        offscreenTextures.forEach { it.release() }
        offscreenTextures.clear()
    }
}
```

Add the imports at the top of the file:

```kotlin
import android.graphics.SurfaceTexture
import com.mingjw.camera.core.combo.StreamRole
```

- [ ] **Step 2: Extend `VideoRecorderController.prepareMediaRecorder`**

Replace lines 36–61 with:

```kotlin
    /**
     * Prepares a recorder for [videoSize] at [fps]. Returns false (after a Toast) if the encoder
     * refuses the configuration, e.g. HEVC Main10 unavailable when [hlg10] is requested.
     */
    fun prepareMediaRecorder(videoSize: Size?, fps: Int = 30, hlg10: Boolean = false): Boolean {
        if (videoSize == null) return false
        val hasAudioPermission = ActivityCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPermission) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
            Toast.makeText(activity, "RECORD_AUDIO permission is required for video recording.", Toast.LENGTH_LONG).show()
            return false
        }

        videoFile = File(activity.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "VID_${System.currentTimeMillis()}.mp4")
        mediaRecorder?.release()
        mediaRecorder = null

        return try {
            @Suppress("DEPRECATION")
            mediaRecorder = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(activity) else MediaRecorder()).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(videoFile!!.absolutePath)
                setVideoEncodingBitRate(bitRateFor(videoSize.width, videoSize.height, fps))
                setVideoFrameRate(fps)
                setVideoSize(videoSize.width, videoSize.height)
                if (hlg10) {
                    setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
                    setVideoEncodingProfileLevel(
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                        MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
                    )
                } else {
                    setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                }
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                prepare()
            }
            true
        } catch (e: Exception) {
            Log.e("VideoRecorderController", "MediaRecorder prepare failed (${videoSize.width}x${videoSize.height}@$fps hlg10=$hlg10)", e)
            Toast.makeText(activity, "Recorder prepare failed: ${e.message}", Toast.LENGTH_LONG).show()
            mediaRecorder?.release()
            mediaRecorder = null
            false
        }
    }

    companion object {
        /** width*height*fps*0.1 clamped to [4 Mbps, 100 Mbps]. */
        fun bitRateFor(width: Int, height: Int, fps: Int): Int {
            val raw = width.toLong() * height.toLong() * fps.toLong() / 10L
            return raw.coerceIn(4_000_000L, 100_000_000L).toInt()
        }
    }
```

Add the import `import android.media.MediaCodecInfo`.

Existing callers (`MainActivity.initEngine` `onVideoSaved`, `MainActivity.switchMode`) pass one argument and ignore the return value — they keep compiling.

- [ ] **Step 3: Add a bit-rate test**

Create `app/src/test/java/com/mingjw/camera/core/VideoRecorderControllerTest.kt`:

```kotlin
package com.mingjw.camera.core

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoRecorderControllerTest {
    @Test
    fun bitRateScalesAndClamps() {
        assertEquals(6_220_800, VideoRecorderController.bitRateFor(1920, 1080, 30))
        assertEquals(24_883_200, VideoRecorderController.bitRateFor(3840, 2160, 30))
        assertEquals(4_000_000, VideoRecorderController.bitRateFor(176, 144, 30))     // floor
        assertEquals(100_000_000, VideoRecorderController.bitRateFor(7680, 4320, 60)) // ceiling
    }
}
```

- [ ] **Step 4: Run tests**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline --tests "com.mingjw.camera.core.*"`
Expected: `StreamManagerTest` (2) and `VideoRecorderControllerTest` (1) pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/StreamManager.kt app/src/main/java/com/mingjw/camera/core/VideoRecorderController.kt app/src/test/java/com/mingjw/camera/core/VideoRecorderControllerTest.kt
git commit -m "feat: role-keyed ImageReaders, off-screen surfaces, and fps/HLG10-aware recorder"
```

---

### Task 9: `CameraEngine.startSession(combo, surfaces)`

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/CameraEngine.kt:29-33` (listener) and add a method after `startPreview` (line 153)
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt:386` (implement the new listener method — a stub Toast here; the HUD text is wired in Task 10)

**Interfaces:**
- Consumes: `FeatureCombo`, `StreamSpec`, `StreamRole` (Task 1); `OutputConfigFactory` (Task 6); `MetadataProcessor.resetFps()` (Task 4)
- Produces:
  - `EngineListener.onSessionConfigureFailed(combo: FeatureCombo)`
  - `CameraEngine.startSession(combo: FeatureCombo, surfaces: List<Pair<StreamSpec, Surface>>)`

Repeating-request targets = every surface whose role is not `STILL` (the JPEG reader is only targeted by `takePicture`). Session parameters and repeating request share one builder so fps range + stabilization are identical in both, matching the query in Task 6.

- [ ] **Step 1: Extend the listener**

Replace lines 29–33 with:

```kotlin
    interface EngineListener {
        fun onCameraOpened(characteristics: CameraCharacteristics)
        fun onCameraClosed()
        fun onError(error: Int)
        /** createCaptureSession reported onConfigureFailed for a feature-combination session. */
        fun onSessionConfigureFailed(combo: FeatureCombo) {}
    }
```

- [ ] **Step 2: Add `startSession`**

Insert after `startPreview` (after line 153):

```kotlin
    /**
     * Feature-combination path. Every OutputConfiguration comes from OutputConfigFactory so this
     * session is byte-for-byte what SessionSupportQuery asked the HAL about.
     */
    fun startSession(combo: FeatureCombo, surfaces: List<Pair<StreamSpec, Surface>>) {
        val camera = cameraDevice ?: return
        try {
            selectedEisMode = combo.stabilizationMode
            selectedHdrProfile = combo.dynamicRangeProfile

            val builder = camera.createCaptureRequest(OutputConfigFactory.templateFor(combo))
            OutputConfigFactory.applySessionParams(builder, combo)
            surfaces.filter { it.first.role != StreamRole.STILL }.forEach { builder.addTarget(it.second) }

            val characteristics = cameraManager.getCameraCharacteristics(camera.id)
            val oisModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val hasOis = oisModes != null && oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (hasOis && combo.stabilizationMode != CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
            zoomController.applyZoom(zoomController.getGlobalZoom(), builder, camera.id)
            previewRequestBuilder = builder

            val outputs = surfaces.map { (spec, surface) ->
                OutputConfigFactory.withSurface(spec, surface, combo.dynamicRangeProfile)
            }
            val sessionConfig = android.hardware.camera2.params.SessionConfiguration(
                android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                outputs,
                context.mainExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        Log.d("CameraEngine", "combo session configured: ${combo.toItsString()} fps=${combo.fpsRange}")
                        captureSession = session
                        metadataProcessor.resetFps()
                        updateRepeatingRequest()
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e("CameraEngine", "combo session configure FAILED: ${combo.toItsString()}")
                        listener?.onSessionConfigureFailed(combo)
                    }
                }
            )
            sessionConfig.setSessionParameters(builder.build())
            camera.createCaptureSession(sessionConfig)
        } catch (e: Exception) {
            Log.e("CameraEngine", "Failed to start combo session", e)
            listener?.onSessionConfigureFailed(combo)
        }
    }
```

Add imports at the top of `CameraEngine.kt`:

```kotlin
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.OutputConfigFactory
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec
```

- [ ] **Step 3: Stub the listener in `MainActivity`**

Insert before `override fun onError(error: Int)` (line 386):

```kotlin
    override fun onSessionConfigureFailed(combo: FeatureCombo) {
        runOnUiThread {
            Toast.makeText(this, "SESSION CONFIGURE FAILED: ${combo.toItsString()}", Toast.LENGTH_LONG).show()
        }
    }
```

Add `import com.mingjw.camera.core.combo.FeatureCombo` to `MainActivity.kt`.

- [ ] **Step 4: Compile**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin --offline -q`
Expected: exit 0.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/CameraEngine.kt app/src/main/java/com/mingjw/camera/MainActivity.kt
git commit -m "feat: CameraEngine.startSession builds a combo session with session parameters"
```

---

### Task 10: `StreamConfigurator.configureFromCombo`, MainActivity branch, HUD

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/StreamConfigurator.kt` (add method after `dispatchConfiguration`, line 64)
- Modify: `app/src/main/res/layout/activity_main.xml:62-79` (replace the metadata dashboard block)
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt` — `initViews`, `setupListeners`, `switchMode`, `takePicture`, `onCameraOpened`, `onSessionConfigureFailed`, metadata listener

**Interfaces:**
- Consumes: `FeatureCombo`, `StreamSpec`, `StreamRole`, `ConsumerType` (Task 1); `toSize()` (Task 5); `StreamManager.setupRoleImageReader/createOffscreenSurface/getRoleSurface` (Task 8); `VideoRecorderController.prepareMediaRecorder(size, fps, hlg10): Boolean` (Task 8); `CameraEngine.startSession` (Task 9)
- Produces:
  - `data class ComboSurfaces(val surfaces: List<Pair<StreamSpec, Surface>>, val notes: List<String>)`
  - `StreamConfigurator.configureFromCombo(combo, previewTexture: SurfaceTexture, recorder: VideoRecorderController): ComboSurfaces`

Surface sources by role (spec): first `PREVIEW` → on-screen texture; further `PREVIEW` → off-screen; `VIDEO` → recorder surface prepared at `size / fpsRange.upper / hlg10`, off-screen fallback with note `"video: no encoder"` when prepare fails; `STILL` → JPEG/JPEG_R reader; `ANALYSIS` → reader that closes images immediately.

- [ ] **Step 1: Add `configureFromCombo`**

Insert after `dispatchConfiguration` (after line 64) in `StreamConfigurator.kt`:

```kotlin
    data class ComboSurfaces(val surfaces: List<Pair<StreamSpec, Surface>>, val notes: List<String>)

    /**
     * Feature-combination path: build one real Surface per StreamSpec and hand them to the engine.
     * [previewTexture] is the on-screen TextureView's SurfaceTexture.
     */
    fun configureFromCombo(
        combo: FeatureCombo,
        previewTexture: SurfaceTexture,
        recorder: VideoRecorderController
    ): ComboSurfaces {
        val sm = cameraEngine.streamManager
        val notes = mutableListOf<String>()
        var onScreenUsed = false

        val surfaces = combo.streams.map { spec ->
            val size = spec.size.toSize()
            val surface: Surface = when (spec.role) {
                StreamRole.PREVIEW -> {
                    if (!onScreenUsed) {
                        onScreenUsed = true
                        previewTexture.setDefaultBufferSize(size.width, size.height)
                        Surface(previewTexture)
                    } else {
                        sm.createOffscreenSurface(size)
                    }
                }
                StreamRole.VIDEO -> {
                    val ok = recorder.prepareMediaRecorder(size, combo.fpsRange.upper, spec.hlg10)
                    val recorderSurface = if (ok) recorder.mediaRecorder?.surface else null
                    if (recorderSurface != null) {
                        recorderSurface
                    } else {
                        notes += "video: no encoder"
                        sm.createOffscreenSurface(size)
                    }
                }
                StreamRole.STILL -> sm.setupRoleImageReader(StreamRole.STILL, backgroundHandler, spec.format, size) { }
                StreamRole.ANALYSIS -> sm.setupRoleImageReader(StreamRole.ANALYSIS, backgroundHandler, spec.format, size) { reader ->
                    reader.acquireLatestImage()?.close() // never let the analysis stream back-pressure the HAL
                }
            }
            spec to surface
        }

        Log.d("StreamConfigurator", "combo surfaces: ${combo.toSpecString()} notes=$notes")
        cameraEngine.startSession(combo, surfaces)
        return ComboSurfaces(surfaces, notes)
    }
```

Add imports to `StreamConfigurator.kt`:

```kotlin
import android.graphics.SurfaceTexture
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.StreamRole
import com.mingjw.camera.core.combo.StreamSpec
import com.mingjw.camera.core.combo.toSize
```

- [ ] **Step 2: Replace the metadata dashboard with a HUD in `activity_main.xml`**

Replace lines 62–79 (the `<!-- Metadata Dashboard -->` LinearLayout) with:

```xml
        <!-- HUD: tap txt_resolution_info in the top bar to collapse/expand -->
        <LinearLayout
            android:id="@+id/hud_panel"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_gravity="top"
            android:orientation="vertical"
            android:padding="8dp"
            android:background="#66000000">

            <TextView
                android:id="@+id/txt_hud_combo"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="legacy pipeline"
                android:textColor="#FFCC00"
                android:textSize="11sp"
                android:fontFamily="monospace" />

            <TextView
                android:id="@+id/txt_hud_fps"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="target -- · measured -- fps"
                android:textColor="#FFFFFF"
                android:textSize="11sp"
                android:fontFamily="monospace" />

            <TextView
                android:id="@+id/txt_hal_metadata"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="HAL Metadata: ISO --, Shutter --"
                android:textColor="#00FF00"
                android:textSize="10sp"
                android:fontFamily="monospace" />

            <TextView
                android:id="@+id/txt_hud_status"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text=""
                android:textColor="#FF3333"
                android:textSize="11sp"
                android:textStyle="bold"
                android:fontFamily="monospace"
                android:visibility="gone" />
        </LinearLayout>
```

- [ ] **Step 3: Wire the HUD and the combo branch in `MainActivity`**

3a. Add fields next to the other UI components (after line 40):

```kotlin
    private lateinit var hudPanel: android.view.View
    private lateinit var txtHudCombo: TextView
    private lateinit var txtHudFps: TextView
    private lateinit var txtHudStatus: TextView
```

3b. In `initViews()` add after `txtHalMetadata = findViewById(R.id.txt_hal_metadata)`:

```kotlin
        hudPanel = findViewById(R.id.hud_panel)
        txtHudCombo = findViewById(R.id.txt_hud_combo)
        txtHudFps = findViewById(R.id.txt_hud_fps)
        txtHudStatus = findViewById(R.id.txt_hud_status)
```

3c. In `setupListeners()` add at the start:

```kotlin
        txtResInfo.setOnClickListener {
            hudPanel.visibility = if (hudPanel.visibility == android.view.View.VISIBLE) android.view.View.GONE else android.view.View.VISIBLE
        }
```

3d. Replace the metadata listener body (the block written in Task 4 Step 6) with:

```kotlin
        cameraEngine.metadataProcessor.setListener(object : MetadataProcessor.MetadataListener {
            override fun onMetadataAvailable(result: TotalCaptureResult, fps: Double?) {
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val shutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val activeId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: "-"
                val combo = launchManager.featureCombo
                val fpsText = if (fps == null) "--" else String.format("%.2f", fps)
                val targetText = combo?.fpsRange?.toString() ?: "--"
                // ITS _FPS_ATOL_METADATA = 1.1
                val outOfRange = combo != null && fps != null &&
                    (fps < combo.fpsRange.lower - 1.1 || fps > combo.fpsRange.upper + 1.1)
                runOnUiThread {
                    txtHalMetadata.text = "ISO $iso, Shutter ${shutter?.div(1000000)}ms, ID: $activeId"
                    txtHudFps.text = "target $targetText · measured $fpsText fps"
                    txtHudFps.setTextColor(if (outOfRange) 0xFFFF3333.toInt() else 0xFFFFFFFF.toInt())
                }
            }
        })
```

3e. In `onCameraOpened`, insert between the VTS intercept (`// 0.`) and the bypass intercept (`// 1.`):

```kotlin
        // 0.5 Feature-combination path (combo_spec intent extra / new selector)
        launchManager.featureCombo?.let { combo ->
            val texture = textureView.surfaceTexture ?: return
            val previewSpec = combo.streams.firstOrNull { it.role == StreamRole.PREVIEW } ?: combo.streams.first()
            runOnUiThread {
                txtResInfo.text = combo.toItsString()
                txtHudCombo.text = "${combo.toItsString()}\n${describeFeatures(combo)}"
                txtHudStatus.visibility = android.view.View.GONE
                val isLandscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                if (isLandscape) textureView.setAspectRatio(previewSpec.size.width, previewSpec.size.height)
                else textureView.setAspectRatio(previewSpec.size.height, previewSpec.size.width)
            }
            val result = streamConfigurator.configureFromCombo(combo, texture, recorderController)
            if (result.notes.isNotEmpty()) {
                runOnUiThread {
                    txtHudStatus.text = result.notes.joinToString(" · ")
                    txtHudStatus.visibility = android.view.View.VISIBLE
                }
            }
            return
        }
```

3f. Add a helper next to `updateShutterButton`:

```kotlin
    private fun describeFeatures(combo: FeatureCombo): String {
        val hdr = if (combo.dynamicRangeProfile == android.hardware.camera2.params.DynamicRangeProfiles.STANDARD) "SDR" else "HLG10/HDR(${combo.dynamicRangeProfile})"
        val eis = when (combo.stabilizationMode) {
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> "EIS ON"
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> "EIS PREVIEW"
            else -> "EIS OFF"
        }
        return "$hdr · $eis"
    }
```

3g. Replace the `onSessionConfigureFailed` stub from Task 9 with:

```kotlin
    override fun onSessionConfigureFailed(combo: FeatureCombo) {
        runOnUiThread {
            txtHudStatus.text = "SESSION CONFIGURE FAILED"
            txtHudStatus.visibility = android.view.View.VISIBLE
            Toast.makeText(this, "SESSION CONFIGURE FAILED: ${combo.toItsString()}", Toast.LENGTH_LONG).show()
        }
    }
```

3h. `takePicture()` — use the STILL reader when a combo is active. Replace the method with:

```kotlin
    private fun takePicture() {
        val combo = launchManager.featureCombo
        if (combo != null) {
            val stillSpec = combo.streams.firstOrNull { it.role == StreamRole.STILL }
            if (stillSpec == null) {
                Toast.makeText(this, "This combination has no STILL stream", Toast.LENGTH_SHORT).show()
                return
            }
            // Reuse the reader the session was configured with; replacing it would invalidate the session.
            val surface = cameraEngine.streamManager.getRoleSurface(StreamRole.STILL)
            if (surface == null) {
                Toast.makeText(this, "STILL reader not configured", Toast.LENGTH_SHORT).show()
                return
            }
            cameraEngine.streamManager.setRoleImageListener(StreamRole.STILL, backgroundHandler!!) { reader ->
                val image = reader.acquireLatestImage() ?: return@setRoleImageListener
                val bytes = ImageUtils.imageToByteArray(image)
                image.close()
                mediaRepo.saveImage(bytes) { bitmap -> runOnUiThread { imgThumbnail.setImageBitmap(bitmap) } }
            }
            cameraEngine.takePicture(surface)
            return
        }
        val captureSurface = cameraEngine.streamManager.setupImageReader(backgroundHandler!!) { reader ->
            val image = reader.acquireLatestImage() ?: return@setupImageReader
            val bytes = ImageUtils.imageToByteArray(image)
            image.close()
            
            mediaRepo.saveImage(bytes) { bitmap ->
                runOnUiThread { imgThumbnail.setImageBitmap(bitmap) }
            }
        }
        cameraEngine.takePicture(captureSurface)
    }
```

(`stillSpec` is still needed for the "no STILL stream" check above; `setRoleImageListener` was added in Task 8.)

3i. `switchMode()` and the `btnShutter` click: in combo mode, VIDEO toggles the recorder only if `combo.hasVideoStream()`; otherwise Toast `"This combination has no VIDEO stream"`. Replace the shutter listener:

```kotlin
        btnShutter.setOnClickListener {
            if (currentMode == CameraMode.PHOTO) {
                takePicture()
            } else {
                val combo = launchManager.featureCombo
                if (combo != null && !combo.hasVideoStream()) {
                    Toast.makeText(this, "This combination has no VIDEO stream", Toast.LENGTH_SHORT).show()
                } else {
                    recorderController.toggleRecording()
                }
            }
        }
```

In `switchMode`, guard the recorder prepare so combo mode does not re-prepare (the combo path prepared it at the combo's size/fps already):

```kotlin
        if (mode == CameraMode.VIDEO && launchManager.featureCombo == null) {
            recorderController.prepareMediaRecorder(cameraEngine.streamManager.getVideoSize())
        }
```

Add imports to `MainActivity.kt`: `import com.mingjw.camera.core.combo.StreamRole`, `import com.mingjw.camera.core.combo.toSize`.

- [ ] **Step 4: Compile and run unit tests**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --offline -q`
Expected: exit 0.

- [ ] **Step 5: Smoke-test the adb path on a device**

Install and launch a single-PRIV combo (no selector UI yet):

```bash
export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:installDebug --offline -q
adb shell am start -n com.mingjw.camera/.MainActivity --es camera_id 0 --es combo_spec "priv:1920x1080" --ei fps_min 30 --ei fps_max 30
adb logcat -s CameraEngine StreamConfigurator LaunchOverrideManager | head -20
```

Expected: logcat shows `readFromIntent: combo=priv:1920x1080`, `combo session configured`, and the HUD reads `target [30, 30] · measured ~30 fps` in white.

Then a legacy launch must still work:

```bash
adb shell am start -n com.mingjw.camera/.MainActivity --es camera_id 0 --ei stream_combo 1
```

Expected: HUD combo line says `legacy pipeline`, preview runs.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/com/mingjw/camera/core/StreamConfigurator.kt app/src/main/java/com/mingjw/camera/core/StreamManager.kt app/src/main/java/com/mingjw/camera/MainActivity.kt app/src/main/res/layout/activity_main.xml
git commit -m "feat: run a FeatureCombo end-to-end with a live fps HUD"
```

---

### Task 11: Keep the current selector as `LegacySelectorActivity`

**Files:**
- Rename: `app/src/main/java/com/mingjw/camera/SelectorActivity.kt` → `app/src/main/java/com/mingjw/camera/LegacySelectorActivity.kt`
- Rename: `app/src/main/res/layout/activity_selector.xml` → `app/src/main/res/layout/activity_legacy_selector.xml`
- Modify: `app/src/main/AndroidManifest.xml`

**Interfaces:**
- Produces: `LegacySelectorActivity` reachable via explicit intent; the `SelectorActivity` name is freed for Task 12. Until Task 12 lands, the launcher points at `LegacySelectorActivity` so the app stays runnable.

- [ ] **Step 1: Rename with git so history follows**

```bash
git mv app/src/main/java/com/mingjw/camera/SelectorActivity.kt app/src/main/java/com/mingjw/camera/LegacySelectorActivity.kt
git mv app/src/main/res/layout/activity_selector.xml app/src/main/res/layout/activity_legacy_selector.xml
```

- [ ] **Step 2: Update the class and layout reference**

In `LegacySelectorActivity.kt`:
- `class SelectorActivity : AppCompatActivity()` → `class LegacySelectorActivity : AppCompatActivity()`
- `setContentView(R.layout.activity_selector)` → `setContentView(R.layout.activity_legacy_selector)`
- In `activity_legacy_selector.xml` change the title text `"My Camera\nCapabilities &amp; Setup"` → `"My Camera\nLegacy Setup"`.

- [ ] **Step 3: Manifest — temporarily make the legacy screen the launcher**

Replace the `SelectorActivity` `<activity>` block with:

```xml
        <activity
            android:name=".LegacySelectorActivity"
            android:exported="true"
            android:label="Legacy Setup">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
```

- [ ] **Step 4: Compile**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin --offline -q`
Expected: exit 0.

- [ ] **Step 5: Commit**

```bash
git add -A app/src/main/java/com/mingjw/camera/SelectorActivity.kt app/src/main/java/com/mingjw/camera/LegacySelectorActivity.kt app/src/main/res/layout/activity_selector.xml app/src/main/res/layout/activity_legacy_selector.xml app/src/main/AndroidManifest.xml
git commit -m "refactor: rename current selector to LegacySelectorActivity"
```

---

### Task 12: New catalog-driven `SelectorActivity`

**Files:**
- Create: `app/src/main/res/layout/activity_selector.xml`
- Create: `app/src/main/res/layout/item_stream_row.xml`
- Create: `app/src/main/java/com/mingjw/camera/SelectorActivity.kt`
- Modify: `app/src/main/AndroidManifest.xml` (launcher back to `SelectorActivity`; keep `LegacySelectorActivity` exported without launcher filter)

**Interfaces:**
- Consumes: `ComboCatalog.query`, `Catalog`, `toSize` (Task 5); `ComboShape`, `ShapeStream` (Task 2); `StreamRoleAssigner.assignDefaults`, `Defaults` (Task 3); `FeatureCombo`, `StreamSpec`, `ConsumerType`, `Formats`, `FpsRange`, `Dim` (Task 1); `SessionSupportQuery`, `SupportResult` (Task 6); intent extras from Task 7.
- Produces: the launcher activity. Launches `MainActivity` with `camera_id`, `combo_spec`, `fps_min`, `fps_max`, `eis_mode`, `hdr_profile`.

Behaviour (spec §UI):
- Camera spinner → `ComboCatalog.query` on a background thread → fills shape / fps / hdr / eis spinners.
- Shape spinner → rebuilds one `item_stream_row` per stream with size / consumer / use-case spinners and an HLG10 checkbox (enabled only if `is10BitCapable` and HDR ≠ STANDARD).
- "Stabilized" switch → default stabilization from `StreamRoleAssigner`, then the EIS spinner may override.
- Any change → rebuild `FeatureCombo` → result bar shows ITS string → 250 ms debounce → `SessionSupportQuery.check` on a background thread → result bar colour/text.
- Open button: enabled always; label `OPEN CAMERA` when supported/unknown, `OPEN ANYWAY` when NOT_SUPPORTED. Long-press copies the ITS string to the clipboard.
- Overflow (`⋮` ImageButton top-right) → `LegacySelectorActivity`.

- [ ] **Step 1: `item_stream_row.xml`**

```xml
<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    android:orientation="vertical"
    android:paddingVertical="6dp">

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="horizontal"
        android:gravity="center_vertical">

        <TextView
            android:id="@+id/txt_stream_label"
            android:layout_width="72dp"
            android:layout_height="wrap_content"
            android:text="#0 PRIV"
            android:textColor="#FFCC00"
            android:textStyle="bold"
            android:textSize="13sp"
            android:fontFamily="monospace" />

        <Spinner
            android:id="@+id/spinner_size"
            android:layout_width="0dp"
            android:layout_weight="1"
            android:layout_height="44dp"
            android:backgroundTint="#FFFFFF" />

        <CheckBox
            android:id="@+id/chk_hlg10"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="HLG10"
            android:textColor="#FFFFFF"
            android:textSize="12sp"
            android:buttonTint="#FFCC00" />
    </LinearLayout>

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="horizontal"
        android:paddingStart="72dp">

        <Spinner
            android:id="@+id/spinner_consumer"
            android:layout_width="0dp"
            android:layout_weight="1"
            android:layout_height="44dp"
            android:backgroundTint="#FFFFFF" />

        <Spinner
            android:id="@+id/spinner_use_case"
            android:layout_width="0dp"
            android:layout_weight="1"
            android:layout_height="44dp"
            android:backgroundTint="#FFFFFF" />
    </LinearLayout>
</LinearLayout>
```

- [ ] **Step 2: `activity_selector.xml`**

```xml
<?xml version="1.0" encoding="utf-8"?>
<androidx.constraintlayout.widget.ConstraintLayout xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:app="http://schemas.android.com/apk/res-auto"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:background="#121212">

    <ScrollView
        android:id="@+id/scroll"
        android:layout_width="match_parent"
        android:layout_height="0dp"
        android:fillViewport="true"
        app:layout_constraintTop_toTopOf="parent"
        app:layout_constraintBottom_toTopOf="@id/result_bar">

        <LinearLayout
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:orientation="vertical"
            android:padding="20dp">

            <LinearLayout
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:orientation="horizontal"
                android:gravity="center_vertical"
                android:layout_marginTop="12dp">

                <TextView
                    android:layout_width="0dp"
                    android:layout_weight="1"
                    android:layout_height="wrap_content"
                    android:text="Feature Combination"
                    android:textColor="#FFFFFF"
                    android:textSize="24sp"
                    android:textStyle="bold" />

                <ImageButton
                    android:id="@+id/btn_legacy"
                    android:layout_width="44dp"
                    android:layout_height="44dp"
                    android:background="?attr/selectableItemBackgroundBorderless"
                    android:src="@android:drawable/ic_menu_more"
                    android:contentDescription="Legacy setup"
                    app:tint="#FFFFFF" />
            </LinearLayout>

            <!-- Camera -->
            <TextView style="@style/ComboSectionLabel" android:text="Camera" />
            <Spinner android:id="@+id/spinner_camera_id" style="@style/ComboSpinner" />
            <TextView
                android:id="@+id/txt_device_setup"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="CameraDeviceSetup: —"
                android:textColor="#AAAAAA"
                android:textSize="11sp"
                android:fontFamily="monospace" />

            <!-- Stream combination -->
            <TextView style="@style/ComboSectionLabel" android:text="Stream combination (HAL mandatory tables)" />
            <Spinner android:id="@+id/spinner_shape" style="@style/ComboSpinner" />

            <!-- Streams -->
            <TextView style="@style/ComboSectionLabel" android:text="Streams" />
            <LinearLayout
                android:id="@+id/stream_rows"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:orientation="vertical" />

            <!-- FPS -->
            <TextView style="@style/ComboSectionLabel" android:text="AE target FPS range" />
            <Spinner android:id="@+id/spinner_fps" style="@style/ComboSpinner" />

            <!-- HDR -->
            <TextView style="@style/ComboSectionLabel" android:text="Dynamic range profile" />
            <Spinner android:id="@+id/spinner_dynamic_range" style="@style/ComboSpinner" />

            <!-- Stabilization -->
            <TextView style="@style/ComboSectionLabel" android:text="Stabilization" />
            <Switch
                android:id="@+id/switch_stabilized"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:text="Stabilized (ITS default mode)"
                android:textColor="#FFFFFF" />
            <Spinner android:id="@+id/spinner_stabilization" style="@style/ComboSpinner" />
        </LinearLayout>
    </ScrollView>

    <!-- Pinned result bar -->
    <LinearLayout
        android:id="@+id/result_bar"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="vertical"
        android:background="#1E1E1E"
        android:padding="16dp"
        app:layout_constraintBottom_toBottomOf="parent">

        <TextView
            android:id="@+id/txt_combo_string"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:text="—"
            android:textColor="#FFFFFF"
            android:textSize="12sp"
            android:fontFamily="monospace" />

        <TextView
            android:id="@+id/txt_support"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="4dp"
            android:text="HAL claims support: —"
            android:textColor="#AAAAAA"
            android:textSize="13sp"
            android:textStyle="bold"
            android:fontFamily="monospace" />

        <Button
            android:id="@+id/btn_open_camera"
            android:layout_width="match_parent"
            android:layout_height="52dp"
            android:layout_marginTop="10dp"
            android:text="OPEN CAMERA"
            android:textColor="#000000"
            android:backgroundTint="#FFCC00"
            android:textStyle="bold" />
    </LinearLayout>
</androidx.constraintlayout.widget.ConstraintLayout>
```

Add the two styles to `app/src/main/res/values/themes.xml` inside `<resources>`:

```xml
    <style name="ComboSectionLabel">
        <item name="android:layout_width">wrap_content</item>
        <item name="android:layout_height">wrap_content</item>
        <item name="android:layout_marginTop">18dp</item>
        <item name="android:textColor">#FFCC00</item>
        <item name="android:textSize">13sp</item>
        <item name="android:textStyle">bold</item>
    </style>
    <style name="ComboSpinner">
        <item name="android:layout_width">match_parent</item>
        <item name="android:layout_height">46dp</item>
        <item name="android:layout_marginTop">6dp</item>
        <item name="android:backgroundTint">#FFFFFF</item>
    </style>
```

- [ ] **Step 3: `SelectorActivity.kt`**

```kotlin
package com.mingjw.camera

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mingjw.camera.core.combo.Catalog
import com.mingjw.camera.core.combo.ComboCatalog
import com.mingjw.camera.core.combo.ComboShape
import com.mingjw.camera.core.combo.ConsumerType
import com.mingjw.camera.core.combo.FeatureCombo
import com.mingjw.camera.core.combo.Formats
import com.mingjw.camera.core.combo.SessionSupportQuery
import com.mingjw.camera.core.combo.StreamRoleAssigner
import com.mingjw.camera.core.combo.StreamSpec
import com.mingjw.camera.core.combo.SupportResult
import java.util.concurrent.Executors

/**
 * Compliance-mode selector: every option is read from the HAL via ComboCatalog, and the chosen
 * FeatureCombo is checked with CameraDeviceSetup before MainActivity runs it.
 */
class SelectorActivity : AppCompatActivity() {

    private lateinit var cameraManager: CameraManager
    private lateinit var supportQuery: SessionSupportQuery
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var spinnerCameraId: Spinner
    private lateinit var txtDeviceSetup: TextView
    private lateinit var spinnerShape: Spinner
    private lateinit var streamRows: LinearLayout
    private lateinit var spinnerFps: Spinner
    private lateinit var spinnerDynamicRange: Spinner
    private lateinit var switchStabilized: Switch
    private lateinit var spinnerStabilization: Spinner
    private lateinit var txtComboString: TextView
    private lateinit var txtSupport: TextView
    private lateinit var btnOpen: Button

    private var cameraIds: List<String> = emptyList()
    private var catalog: Catalog? = null
    private var rows: List<StreamRow> = emptyList()
    private var currentCombo: FeatureCombo? = null
    private var lastResult: SupportResult? = null
    private var querySeq = 0
    private val queryRunnable = Runnable { runSupportQuery() }

    private class StreamRow(val view: View, val format: Int, val is10BitCapable: Boolean) {
        val size: Spinner = view.findViewById(R.id.spinner_size)
        val consumer: Spinner = view.findViewById(R.id.spinner_consumer)
        val useCase: Spinner = view.findViewById(R.id.spinner_use_case)
        val hlg10: CheckBox = view.findViewById(R.id.chk_hlg10)
        var sizes: List<com.mingjw.camera.core.combo.Dim> = emptyList()
        var consumers: List<ConsumerType> = emptyList()
        var useCases: List<Long> = emptyList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_selector)
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        supportQuery = SessionSupportQuery(cameraManager)

        spinnerCameraId = findViewById(R.id.spinner_camera_id)
        txtDeviceSetup = findViewById(R.id.txt_device_setup)
        spinnerShape = findViewById(R.id.spinner_shape)
        streamRows = findViewById(R.id.stream_rows)
        spinnerFps = findViewById(R.id.spinner_fps)
        spinnerDynamicRange = findViewById(R.id.spinner_dynamic_range)
        switchStabilized = findViewById(R.id.switch_stabilized)
        spinnerStabilization = findViewById(R.id.spinner_stabilization)
        txtComboString = findViewById(R.id.txt_combo_string)
        txtSupport = findViewById(R.id.txt_support)
        btnOpen = findViewById(R.id.btn_open_camera)

        findViewById<ImageButton>(R.id.btn_legacy).setOnClickListener {
            startActivity(Intent(this, LegacySelectorActivity::class.java))
        }
        btnOpen.setOnClickListener { openCamera() }
        btnOpen.setOnLongClickListener {
            currentCombo?.let {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("combo", it.toItsString()))
                Toast.makeText(this, "Copied: ${it.toItsString()}", Toast.LENGTH_SHORT).show()
            }
            true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            loadCameras()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 200)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 200 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) loadCameras()
        else Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
        ui.removeCallbacks(queryRunnable)
        io.shutdownNow()
        super.onDestroy()
    }

    // ---------- Camera list ----------

    private fun loadCameras() {
        cameraIds = cameraManager.cameraIdList.toList()
        val labels = cameraIds.map { id ->
            val c = cameraManager.getCameraCharacteristics(id)
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN"
            }
            val level = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                else -> "UNKNOWN"
            }
            "ID: $id ($facing, $level)"
        }
        spinnerCameraId.adapter = adapterOf(labels)
        spinnerCameraId.onItemSelectedListener = onSelected { loadCatalog(cameraIds[it]) }
    }

    private fun loadCatalog(cameraId: String) {
        txtSupport.text = "loading catalog…"
        io.execute {
            val cat = try { ComboCatalog.query(cameraManager, cameraId) } catch (e: Exception) { null }
            ui.post {
                if (cat == null) {
                    Toast.makeText(this, "Failed to read catalog for camera $cameraId", Toast.LENGTH_LONG).show()
                    return@post
                }
                bindCatalog(cat)
            }
        }
    }

    // ---------- Catalog → spinners ----------

    private fun bindCatalog(cat: Catalog) {
        catalog = cat
        txtDeviceSetup.text = "CameraDeviceSetup: ${if (cat.deviceSetupSupported) "available" else "UNAVAILABLE"}"

        if (cat.shapes.isEmpty()) {
            Toast.makeText(this, "HAL reports no mandatory combinations — use Legacy setup", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, LegacySelectorActivity::class.java))
            return
        }

        spinnerShape.adapter = adapterOf(cat.shapes.map { it.label() })
        spinnerShape.onItemSelectedListener = onSelected { buildRows(cat.shapes[it]) }

        spinnerFps.adapter = adapterOf(cat.fpsRanges.map { it.toString() })
        spinnerFps.onItemSelectedListener = onSelected { onAnyChange() }

        spinnerDynamicRange.adapter = adapterOf(cat.dynamicRangeProfiles.map { profileLabel(it) })
        spinnerDynamicRange.onItemSelectedListener = onSelected { refreshHlgEnabled(); onAnyChange() }

        spinnerStabilization.adapter = adapterOf(cat.stabilizationModes.map { stabLabel(it) })
        spinnerStabilization.onItemSelectedListener = onSelected { onAnyChange() }

        switchStabilized.isEnabled = cat.stabilizationModes.size > 1
        switchStabilized.setOnCheckedChangeListener { _, _ -> applyDefaultStabilization(); onAnyChange() }

        buildRows(cat.shapes[0])
    }

    private fun buildRows(shape: ComboShape) {
        val cat = catalog ?: return
        streamRows.removeAllViews()
        val defaults = StreamRoleAssigner.assignDefaults(shape, hlg10 = wantHlg10(), wantStabilization = switchStabilized.isChecked)
        val inflater = LayoutInflater.from(this)
        rows = shape.streams.mapIndexed { i, s ->
            val v = inflater.inflate(R.layout.item_stream_row, streamRows, false)
            val row = StreamRow(v, s.format, s.is10BitCapable)
            v.findViewById<TextView>(R.id.txt_stream_label).text = "#$i ${Formats.token(s.format).uppercase()}"

            row.sizes = s.sizes
            row.size.adapter = adapterOf(s.sizes.map { it.toString() })
            row.size.onItemSelectedListener = onSelected { onAnyChange() }

            row.consumers = consumersFor(s.format)
            row.consumer.adapter = adapterOf(row.consumers.map { it.token })
            row.consumer.setSelection(row.consumers.indexOf(defaults.streams[i].consumer).coerceAtLeast(0))
            row.consumer.onItemSelectedListener = onSelected { onAnyChange() }

            row.useCases = cat.streamUseCases
            row.useCase.adapter = adapterOf(cat.streamUseCases.map { "uc ${useCaseLabel(it)}" })
            row.useCase.onItemSelectedListener = onSelected { onAnyChange() }

            row.hlg10.isChecked = defaults.streams[i].hlg10
            row.hlg10.setOnCheckedChangeListener { _, _ -> onAnyChange() }

            streamRows.addView(v)
            row
        }
        refreshHlgEnabled()
        applyDefaultStabilization()
        onAnyChange()
    }

    private fun consumersFor(format: Int): List<ConsumerType> =
        if (format == ImageFormat.PRIVATE) listOf(ConsumerType.SURFACE_TEXTURE, ConsumerType.SURFACE_VIEW, ConsumerType.MEDIA_RECORDER, ConsumerType.MEDIA_CODEC)
        else listOf(ConsumerType.IMAGE_READER)

    private fun wantHlg10(): Boolean = selectedProfile() != DynamicRangeProfiles.STANDARD

    private fun refreshHlgEnabled() {
        val hdr = wantHlg10()
        rows.forEach { r ->
            val enabled = hdr && r.format == ImageFormat.PRIVATE && r.is10BitCapable
            r.hlg10.isEnabled = enabled
            if (!enabled) r.hlg10.isChecked = false
        }
    }

    private fun applyDefaultStabilization() {
        val cat = catalog ?: return
        val shape = cat.shapes.getOrNull(spinnerShape.selectedItemPosition) ?: return
        val d = StreamRoleAssigner.assignDefaults(shape, wantHlg10(), switchStabilized.isChecked)
        val idx = cat.stabilizationModes.indexOf(d.stabilizationMode)
        spinnerStabilization.setSelection(if (idx >= 0) idx else 0)
    }

    // ---------- Combo assembly + support query ----------

    private fun selectedProfile(): Long =
        catalog?.dynamicRangeProfiles?.getOrNull(spinnerDynamicRange.selectedItemPosition) ?: DynamicRangeProfiles.STANDARD

    private fun assembleCombo(): FeatureCombo? {
        val cat = catalog ?: return null
        if (rows.isEmpty()) return null
        val fps = cat.fpsRanges.getOrNull(spinnerFps.selectedItemPosition) ?: return null
        val stab = cat.stabilizationModes.getOrNull(spinnerStabilization.selectedItemPosition)
            ?: CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        val streams = rows.map { r ->
            val consumer = r.consumers.getOrNull(r.consumer.selectedItemPosition) ?: r.consumers[0]
            StreamSpec(
                format = r.format,
                size = r.sizes.getOrNull(r.size.selectedItemPosition) ?: r.sizes[0],
                role = Formats.roleFor(r.format, consumer),
                consumer = consumer,
                streamUseCase = r.useCases.getOrNull(r.useCase.selectedItemPosition) ?: Formats.STREAM_USE_CASE_DEFAULT,
                hlg10 = r.hlg10.isChecked
            )
        }
        return FeatureCombo(cameraIds[spinnerCameraId.selectedItemPosition], streams, fps, stab, selectedProfile())
    }

    private fun onAnyChange() {
        val combo = assembleCombo() ?: return
        currentCombo = combo
        txtComboString.text = "${combo.toItsString()} · ${combo.fpsRange} · ${profileLabel(combo.dynamicRangeProfile)} · ${stabLabel(combo.stabilizationMode)}"
        txtSupport.text = "HAL claims support: checking…"
        txtSupport.setTextColor(0xFFAAAAAA.toInt())
        ui.removeCallbacks(queryRunnable)
        ui.postDelayed(queryRunnable, 250)   // debounce: isSessionConfigurationSupported costs ms per call
    }

    private fun runSupportQuery() {
        val combo = currentCombo ?: return
        val seq = ++querySeq
        io.execute {
            val result = supportQuery.check(combo)
            ui.post { if (seq == querySeq) showResult(result) }
        }
    }

    private fun showResult(result: SupportResult) {
        lastResult = result
        when (result) {
            SupportResult.Supported -> {
                txtSupport.text = "HAL claims support: ✅ SUPPORTED  (isSessionConfigurationSupported)"
                txtSupport.setTextColor(0xFF4CAF50.toInt()); btnOpen.text = "OPEN CAMERA"
            }
            SupportResult.NotSupported -> {
                txtSupport.text = "HAL claims support: ❌ NOT SUPPORTED"
                txtSupport.setTextColor(0xFFFF5252.toInt()); btnOpen.text = "OPEN ANYWAY"
            }
            is SupportResult.Unavailable -> {
                txtSupport.text = "HAL claims support: UNKNOWN — ${result.reason}"
                txtSupport.setTextColor(0xFFAAAAAA.toInt()); btnOpen.text = "OPEN CAMERA"
            }
        }
    }

    private fun openCamera() {
        val combo = currentCombo ?: return
        startActivity(Intent(this, MainActivity::class.java).apply {
            putExtra("camera_id", combo.cameraId)
            putExtra("combo_spec", combo.toSpecString())
            putExtra("fps_min", combo.fpsRange.lower)
            putExtra("fps_max", combo.fpsRange.upper)
            putExtra("eis_mode", combo.stabilizationMode)
            putExtra("hdr_profile", combo.dynamicRangeProfile)
        })
    }

    // ---------- helpers ----------

    private fun adapterOf(items: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun onSelected(block: (Int) -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = block(position)
        override fun onNothingSelected(parent: AdapterView<*>?) {}
    }

    private fun profileLabel(p: Long) = when (p) {
        DynamicRangeProfiles.STANDARD -> "SDR"
        DynamicRangeProfiles.HLG10 -> "HLG10"
        DynamicRangeProfiles.HDR10 -> "HDR10"
        DynamicRangeProfiles.HDR10_PLUS -> "HDR10+"
        DynamicRangeProfiles.DOLBY_VISION_10B_HDR_OEM -> "DV OEM"
        DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF -> "DV REF"
        else -> "profile $p"
    }

    private fun stabLabel(m: Int) = when (m) {
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> "EIS ON"
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> "EIS PREVIEW"
        else -> "EIS OFF"
    }

    private fun useCaseLabel(u: Long) = when (u) {
        0L -> "DEFAULT"; 1L -> "PREVIEW"; 2L -> "STILL"; 3L -> "VIDEO"; 4L -> "PREVIEW_VIDEO_STILL"; 5L -> "VIDEO_CALL"; 6L -> "CROPPED_RAW"
        else -> u.toString()
    }
}
```

- [ ] **Step 4: Manifest — launcher back to `SelectorActivity`**

Replace the `LegacySelectorActivity` block from Task 11 with both activities:

```xml
        <activity
            android:name=".SelectorActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <activity
            android:name=".LegacySelectorActivity"
            android:exported="true"
            android:label="Legacy Setup" />
```

- [ ] **Step 5: Compile, install, verify on device**

```bash
export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --offline -q && ./gradlew :app:installDebug --offline -q
adb shell am start -n com.mingjw.camera/.SelectorActivity
adb logcat -s ComboCatalog SessionSupportQuery
```

Expected on camera 0:
- `ComboCatalog` logs the shape list; compare against `Queryable stream combinations` in `D:\DownLoad\CameraITS_sbuya_feature\CameraITS_5dd5a68h\test_log.DEBUG` line 72 — every ITS entry's format signature (`priv`, `priv+jpeg`, `priv+priv`, `priv+yuv+priv`) appears.
- Selecting `priv+jpeg`, `[30, 30]`, SDR, unstabilized → `SessionSupportQuery` logs `→ true`, bar turns green.
- Selecting HLG10 + `[60, 60]` on a shape the HAL does not support → bar turns red, button reads `OPEN ANYWAY`.
- Open → MainActivity HUD shows the ITS string and ~30 fps.
- `⋮` → legacy screen opens and still launches the camera with legacy extras.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/res/layout/activity_selector.xml app/src/main/res/layout/item_stream_row.xml app/src/main/res/values/themes.xml app/src/main/java/com/mingjw/camera/SelectorActivity.kt app/src/main/AndroidManifest.xml
git commit -m "feat: catalog-driven feature combination selector with HAL support check"
```

---

### Task 13: adb example script and end-to-end verification

**Files:**
- Create: `run_feature_combo.sh`
- Test: manual on-device checklist below; all JVM tests

**Interfaces:**
- Consumes: intent extras from Task 7.

- [ ] **Step 1: Write `run_feature_combo.sh`**

```bash
#!/usr/bin/env bash
# Launch MainActivity on one HAL feature combination, ITS-style.
# Usage: ./run_feature_combo.sh [camera_id] [combo_spec] [fps_min] [fps_max] [eis_mode] [hdr_profile]
#   combo_spec grammar: <fmt>:<w>x<h>[@consumer][#uc=N][!hlg10] joined by '+'
#   fmt: priv|jpeg|jpeg_r|yuv|raw|p010   consumer: texture|view|recorder|codec|reader
#   eis_mode: 0=OFF 1=ON 2=PREVIEW_STABILIZATION   hdr_profile: 1=STANDARD 2=HLG10
CAM="${1:-0}"
SPEC="${2:-priv:1920x1080@texture+priv:3840x2160@recorder+jpeg:4096x3072@reader}"
FPS_MIN="${3:-30}"
FPS_MAX="${4:-30}"
EIS="${5:-0}"
HDR="${6:-1}"

adb shell am start -n com.mingjw.camera/.MainActivity \
  --es camera_id "${CAM}" \
  --es combo_spec "${SPEC}" \
  --ei fps_min "${FPS_MIN}" --ei fps_max "${FPS_MAX}" \
  --ei eis_mode "${EIS}" --el hdr_profile "${HDR}"

echo "Launched camera ${CAM}: ${SPEC} fps=[${FPS_MIN},${FPS_MAX}] eis=${EIS} hdr=${HDR}"
echo "Watch: adb logcat -s LaunchOverrideManager CameraEngine StreamConfigurator SessionSupportQuery"
```

Run `chmod +x run_feature_combo.sh` (Git Bash honours the bit for `git add`; on Windows it is informational).

- [ ] **Step 2: Full JVM test run**

Run: `export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:testDebugUnitTest --offline`
Expected: `BUILD SUCCESSFUL`; test classes `FeatureComboTest`, `ComboCatalogMergeTest`, `StreamRoleAssignerTest`, `FpsMeterTest`, `VideoRecorderControllerTest`, `StreamManagerTest`, `ExampleUnitTest` all pass.

- [ ] **Step 3: On-device checklist (record results in the commit message)**

```bash
export JAVA_HOME="D:/Tools/android_studio/jbr" && ./gradlew :app:installDebug --offline -q
```

1. **Catalog parity** — open the selector on camera 0, run `adb logcat -d -s ComboCatalog | grep shapes`. Every signature that appears in `test_log.DEBUG` line 72 (`priv`, `priv+jpeg`, `priv+priv`, `priv+yuv+priv`) is present.
2. **30 fps single PRIV** — `./run_feature_combo.sh 0 "priv:1920x1080" 30 30`. HUD: `target [30, 30] · measured 29.x–30.x fps`, white.
3. **60 fps** (if `[60, 60]` is in the fps spinner) — `./run_feature_combo.sh 0 "priv:1920x1080" 60 60`. HUD ≈ 60 fps; if the HAL only delivers 30, the value turns red (ITS would fail this combination too).
4. **Recording** — `./run_feature_combo.sh 0 "priv:1920x1080@texture+priv:3840x2160@recorder" 30 30`, switch to VIDEO, tap shutter twice. A new `VID_*.mp4` appears in `Movies/MyCamera` (`adb shell ls /sdcard/Movies/MyCamera`). Optional: `ffprobe` shows ~30 fps.
5. **HLG10** — in the selector pick `priv+priv`, HLG10 profile, tick HLG10 on both rows, open. No `SESSION CONFIGURE FAILED`; if the recorder lacks Main10 the HUD shows `video: no encoder` but preview still runs.
6. **Still capture** — `priv+jpeg`, PHOTO mode, shutter → thumbnail updates, `IMG_*.jpg` in `DCIM/MyCamera`.
7. **Not supported path** — pick a combination the bar marks ❌, press `OPEN ANYWAY`. Either the session configures (HAL was conservative) or the HUD shows the red `SESSION CONFIGURE FAILED` banner; the app must not crash.
8. **Legacy regression** — `./stress_test_single_stream.sh` (or `.bat`) runs its loop exactly as before; `adb shell am start -n com.mingjw.camera/.MainActivity --es camera_id 0 --ez run_vts_stress true` still prints `[vts_res]` lines.
9. **Hot switch** — with MainActivity open, run `run_feature_combo.sh` with a different spec; `onNewIntent` reconfigures and the HUD string changes.

- [ ] **Step 4: Commit**

```bash
git add run_feature_combo.sh
git commit -m "docs: add run_feature_combo.sh adb launcher; verified feature-combination runner on device"
```

---

## Self-review notes

- Spec §Non-goals: no free-text inputs (all spinners), no sweep (single debounced query), no report page, no reprocess (`hasInput` dropped) — honoured.
- Spec §Backward compatibility: legacy extras parsed unchanged in Task 7; legacy screen kept in Task 11; regression check in Task 13 step 8.
- Spec §Error handling table: rows map to Task 6 (`Unavailable`), Task 12 (`bindCatalog` empty → legacy), Task 9/10 (`onSessionConfigureFailed` banner), Task 10 (`video: no encoder` note), Task 7 (unparsable spec → null).
- Deviation recorded in Global Constraints: `Dim`/`FpsRange` instead of `Size`/`Range` in the pure model; `!hlg10` token added to the spec-string grammar so HLG10 per stream survives the intent round trip.
