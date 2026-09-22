# Feature Combination Runner — Design

Date: 2026-09-21

## Goal

Let the app run a single, HAL-declared camera feature combination the same way
CameraITS `feature_combination/test_feature_combination.py` does, driven from
an on-device UI instead of a Python harness. Every choice shown in the UI
(stream combination shape, per-stream size, FPS range, HDR profile,
stabilization mode) comes from querying the HAL — nothing is hard-coded. After
the camera opens, a HUD shows the measured frame rate computed the same way
ITS validates it (`SENSOR_TIMESTAMP` deltas).

Reference material:

- ITS test: `D:\Tools\android-cts-verifier-17_r2-linux_x86-arm\android-cts-verifier\CameraITS\tests\feature_combination\test_feature_combination.py`
- Sample ITS run log: `D:\DownLoad\CameraITS_sbuya_feature\CameraITS_5dd5a68h\test_log.DEBUG`
  (queryable combinations look like `35+priv:1920x1080+jpeg:4096x2304`)

## Non-goals

- No "free mode" text entry of arbitrary sizes / FPS. Compliance mode only.
- No automatic sweep of every combination × fps × hlg10 × stabilization.
- No results/report page. One combination at a time, live readout only.
- No reprocess (input-stream) combinations.
- Existing adb stress scripts and `VtsSessionStressTester` keep working
  unchanged (see *Backward compatibility*).

## Key facts from SDK 36 sources that shape the design

1. `CameraManager.getCameraDeviceSetup(id)` throws unless
   `isCameraDeviceSetupSupported(id)` is true. Check first.
2. `CameraDeviceSetup.isSessionConfigurationSupported()` costs milliseconds per
   call and the docs explicitly say **not** to use it to explore the whole
   combination space. The UI therefore only queries the currently selected
   combination, debounced.
3. `OutputConfiguration(Size, Class)` and `OutputConfiguration(format, Size)`
   build surface-less configs that are valid for
   `isSessionConfigurationSupported`. Support can be evaluated on the selector
   screen before the camera is opened.
4. `MandatoryStreamInformation` exposes only `format / availableSizes /
   isMaximumSize / is10BitCapable / get10BitFormat / isInput / streamUseCase`.
   It carries **no preview-vs-video identity**. The distinction is created by
   the app when it picks the consumer class (`SurfaceTexture` vs
   `MediaRecorder`) for each PRIVATE stream. `OutputConfiguration(Size, Class)`
   maps the class to an internal surface type that reaches the HAL.
5. ITS convention: the **last** PRIVATE stream is the video stream
   (`video_stream_index`); stabilization uses `PREVIEW_STABILIZATION` when the
   video stream is index 0 and `ON` otherwise; HLG10 is applied only to
   PRIVATE streams. ITS leaves stream use case at `DEFAULT`.

## Architecture

```
SelectorActivity
  ├─ ComboCatalog.query(characteristics)        HAL → catalog of shapes, sizes, fps, hdr, eis
  ├─ user picks                                 → FeatureCombo (defaults from StreamRoleAssigner)
  ├─ SessionSupportQuery.check(combo) (debounced) → SUPPORTED / NOT_SUPPORTED / UNAVAILABLE
  └─ Intent extras (combo_spec, fps_min/max, hdr_profile, eis_mode, camera_id)
        ↓
MainActivity
  ├─ LaunchOverrideManager.readFromIntent()     → FeatureCombo?  (null → legacy path)
  ├─ StreamConfigurator.configureFromCombo()    → real Surfaces per stream role
  ├─ CameraEngine.startSession(combo, surfaces) → SessionConfiguration + session params
  └─ MetadataProcessor.FpsMeter                 → HUD live fps
```

### New package `com.mingjw.camera.core.combo`

All files below except `ComboCatalog` and `SessionSupportQuery` are free of
Android framework calls beyond `android.util.Size` / `android.util.Range`, so
they run under JVM unit tests.

#### `StreamSpec.kt`

```kotlin
enum class StreamRole { PREVIEW, VIDEO, STILL, ANALYSIS }
enum class ConsumerType { SURFACE_TEXTURE, SURFACE_VIEW, MEDIA_RECORDER, MEDIA_CODEC, IMAGE_READER }

data class StreamSpec(
    val format: Int,             // ImageFormat.PRIVATE / JPEG / YUV_420_888 / ...
    val size: Size,
    val role: StreamRole,
    val consumer: ConsumerType,  // decides OutputConfiguration surface type
    val streamUseCase: Long,     // SCALER_AVAILABLE_STREAM_USE_CASES_*; default DEFAULT
    val hlg10: Boolean           // only meaningful for PRIVATE streams
)

data class FeatureCombo(
    val cameraId: String,
    val streams: List<StreamSpec>,
    val fpsRange: Range<Int>,
    val stabilizationMode: Int,  // CONTROL_VIDEO_STABILIZATION_MODE_*
    val dynamicRangeProfile: Long // DynamicRangeProfiles.STANDARD / HLG10 / ...
)
```

String forms (both in `FeatureCombo`):

- `toItsString()` → `priv:1920x1080+priv:3840x2160+jpeg:4096x3072`. Format
  tokens: `priv`, `jpeg`, `yuv`, `jpeg_r`, `raw`, `p010`; unknown formats emit
  `fmt<hex>`. This string is what the UI shows and what is compared against
  `test_log.DEBUG`.
- `toSpecString()` → `priv:1920x1080@texture+priv:3840x2160@recorder+jpeg:4096x3072@reader`
  plus optional `#usecase=<n>` per stream. Consumer tokens: `texture`,
  `view`, `recorder`, `codec`, `reader`. Round-trips through
  `FeatureCombo.parseSpec(cameraId, spec, fpsRange, eis, hdr)`.
  `view` and `codec` are query-only until SurfaceView / MediaCodec producers
  exist: the selector offers only `texture` / `recorder` for PRIVATE streams,
  and a spec arriving via adb with `view` or `codec` is executed on the
  TextureView / MediaRecorder with a HUD note
  (`consumer view not implemented, using texture`).

#### `ComboCatalog.kt`

Input: `CameraCharacteristics`. Output:

```kotlin
data class ComboShape(
    val signature: String,                  // "priv+priv+jpeg"
    val streams: List<ShapeStream>,         // per-position format + candidate sizes + is10BitCapable
    val sources: Set<CatalogSource>         // MANDATORY / TEN_BIT / PREVIEW_STABILIZATION
)
data class ShapeStream(val format: Int, val sizes: List<Size>, val is10BitCapable: Boolean)

data class Catalog(
    val shapes: List<ComboShape>,
    val fpsRanges: List<Range<Int>>,        // CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
    val dynamicRangeProfiles: List<Long>,   // STANDARD first, then REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES
    val stabilizationModes: List<Int>,      // CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES (OFF always present)
    val streamUseCases: List<Long>,         // SCALER_AVAILABLE_STREAM_USE_CASES or [DEFAULT]
    val deviceSetupSupported: Boolean       // CameraManager.isCameraDeviceSetupSupported
)
```

Rules:

- Merge `SCALER_MANDATORY_STREAM_COMBINATIONS`,
  `SCALER_MANDATORY_TEN_BIT_OUTPUT_STREAM_COMBINATIONS`,
  `SCALER_MANDATORY_PREVIEW_STABILIZATION_OUTPUT_STREAM_COMBINATIONS`.
  Missing keys are treated as empty.
- Drop any combination where `isReprocessable()` or any stream `isInput()`.
- Drop combinations whose first stream is not `PRIVATE` (ITS asserts this).
- Group by signature (ordered format list). Within a group, per-position size
  candidates are the union of `getAvailableSizes()`, sorted descending by
  area; `is10BitCapable` is OR-ed.
- Order shapes: fewer streams first, then by signature string.
- The pure merge/dedupe step is a separate function that takes plain
  `List<List<ShapeStream>>` so it is unit-testable without a real
  `MandatoryStreamCombination`.

#### `StreamRoleAssigner.kt`

Pure function `assignDefaults(shape: ComboShape, hlg10: Boolean, wantStabilization: Boolean): Pair<List<StreamSpec>, Int>`.

- PRIVATE streams: the last PRIVATE is `VIDEO`/`MEDIA_RECORDER`; all other
  PRIVATE are `PREVIEW`/`SURFACE_TEXTURE`. A lone PRIVATE is
  `PREVIEW`/`SURFACE_TEXTURE` (it doubles as the recording target: preview and
  video size are necessarily the same in that case).
- `JPEG` / `JPEG_R` → `STILL`/`IMAGE_READER`.
- `YUV_420_888` / `RAW_SENSOR` / `YCBCR_P010` → `ANALYSIS`/`IMAGE_READER`.
- Default size per stream = largest candidate.
- `hlg10` flag set only on PRIVATE streams whose `ShapeStream.is10BitCapable`.
- `streamUseCase` = `DEFAULT`.
- Returned stabilization mode: `OFF` if `!wantStabilization`;
  `PREVIEW_STABILIZATION` if the video stream index is 0 (single PRIVATE);
  otherwise `ON`. Caller clamps to `Catalog.stabilizationModes`.

The UI may override role/consumer/use case/size per stream afterwards.

#### `SessionSupportQuery.kt`

```kotlin
sealed class SupportResult {
    object Supported : SupportResult()
    object NotSupported : SupportResult()
    data class Unavailable(val reason: String) : SupportResult()
}

class SessionSupportQuery(private val cameraManager: CameraManager) {
    fun check(combo: FeatureCombo): SupportResult
    fun buildSurfacelessConfiguration(combo: FeatureCombo, setup: CameraDeviceSetup): SessionConfiguration
}
```

- `Unavailable` when `isCameraDeviceSetupSupported` is false or any exception
  other than a clean `false` occurs (`IllegalArgumentException` → the reason
  string carries the message; this matches ITS `SUPPORT_UNKNOWN`).
- Surface-less `OutputConfiguration` per stream:
  - `SURFACE_TEXTURE` → `OutputConfiguration(size, SurfaceTexture::class.java)`
  - `SURFACE_VIEW` → `OutputConfiguration(size, SurfaceHolder::class.java)`
  - `MEDIA_RECORDER` → `OutputConfiguration(size, MediaRecorder::class.java)`
  - `MEDIA_CODEC` → `OutputConfiguration(size, MediaCodec::class.java)`
  - `IMAGE_READER` → `OutputConfiguration(format, size)`
- `setDynamicRangeProfile(combo.dynamicRangeProfile)` on streams with
  `hlg10 = true`, `STANDARD` elsewhere; `setStreamUseCase` when ≠ DEFAULT.
- Session parameters: `setup.createCaptureRequest(template)` with
  `CONTROL_AE_TARGET_FPS_RANGE = combo.fpsRange` and
  `CONTROL_VIDEO_STABILIZATION_MODE = combo.stabilizationMode`. Template is
  `TEMPLATE_RECORD` if any stream has role `VIDEO`, else `TEMPLATE_PREVIEW`.
- The same builder function is reused by `CameraEngine` with real surfaces so
  query and execution cannot drift apart.

### Changes to existing classes

#### `LaunchOverrideManager`

- New nullable `featureCombo: FeatureCombo?`. Populated when the intent
  carries `combo_spec`; otherwise `null` and every existing field behaves as
  today. `clearOverrides()` also nulls it.
- New extras: `combo_spec` (string, see `toSpecString`), `fps_min`, `fps_max`
  (ints). `hdr_profile`, `eis_mode`, `camera_id`, `sync_switch`,
  `run_vts_stress` are reused unchanged.

#### `StreamConfigurator`

- New `configureFromCombo(combo, previewSurfaceTexture, recorderSurface)`
  returning `List<Pair<StreamSpec, Surface>>`. Surface sources by role:
  - `PREVIEW` → the `TextureView` `SurfaceTexture` after
    `setDefaultBufferSize(size)`. Only the first PREVIEW stream may use the
    on-screen texture; additional PREVIEW streams get an off-screen
    `SurfaceTexture` owned by `StreamManager`.
  - `VIDEO` → `VideoRecorderController.mediaRecorder.surface` (prepared at the
    stream's size, `fpsRange.upper`, and HEVC Main10 when `hlg10`).
  - `STILL` → `StreamManager.setupImageReader(JPEG or JPEG_R, size)`.
  - `ANALYSIS` → `StreamManager.setupImageReader(format, size)` with a listener
    that immediately closes acquired images.
- Existing `dispatchConfiguration` / `configureStandardCombos` are untouched.
  `MainActivity.onCameraOpened` checks `launchManager.featureCombo != null`
  before the legacy dispatch.

#### `StreamManager`

- `setupImageReader` gains an explicit `size` parameter (current callers pass
  `captureSize`). Supports more than one reader keyed by role so `STILL` and
  `ANALYSIS` can coexist; `release()` closes all.
- Owns any off-screen `SurfaceTexture` created for secondary PREVIEW streams.

#### `CameraEngine`

- New `startSession(combo: FeatureCombo, surfaces: List<Pair<StreamSpec, Surface>>)`:
  - Builds `OutputConfiguration(surface)` per stream and applies the same
    dynamic range / use case rules as `SessionSupportQuery`.
  - `SessionConfiguration(SESSION_REGULAR, configs, executor, callback)` with
    `setSessionParameters(builder)` carrying fps range + stabilization.
  - Repeating request = the same builder with all non-`STILL` surfaces added
    as targets, plus zoom, plus the existing OIS co-op rule.
  - On `onConfigureFailed` reports through a new
    `EngineListener.onSessionConfigureFailed(combo)` so the HUD can show it.
- `startPreview` (legacy) is untouched.

#### `VideoRecorderController`

- `prepareMediaRecorder(size, fps: Int, hlg10: Boolean)`. Frame rate replaces
  the hard-coded 30; bit rate scales with `width*height*fps*0.1` clamped to
  [4 Mbps, 100 Mbps]; `hlg10` selects `VideoEncoder.HEVC` and
  `setVideoEncodingProfileLevel(HEVCProfileMain10, HEVCMainTierLevel51)`.
- Legacy callers pass `fps = 30, hlg10 = false`.

#### `MetadataProcessor`

- Adds `FpsMeter` (pure Kotlin, unit-tested): ring buffer of the last 30
  `SENSOR_TIMESTAMP` values; `fps = (n-1) * 1e9 / (t_last - t_first)`;
  returns `null` until ≥ 2 samples. Reset on session start.
- `MetadataListener.onMetadataAvailable(result, fps: Double?)`.

### Backward compatibility (hard constraint)

`stress_test_*.bat/.sh`, `vts_rapid_session_stress.*`, `vts_stream_tester.py`
and `VtsSessionStressTester` depend on the extras `camera_id`,
`preview_width/height`, `capture_width/height`, `stream_combo` (1–7),
`sync_switch`, `run_vts_stress`. None of these change meaning. The combo path
activates only when `combo_spec` is present, e.g.

```
adb shell am start -n com.mingjw.camera/.MainActivity \
  --es camera_id 0 \
  --es combo_spec "priv:1920x1080@texture+priv:3840x2160@recorder+jpeg:4096x3072@reader" \
  --ei fps_min 30 --ei fps_max 30 \
  --el hdr_profile 2 --ei eis_mode 1
```

`onNewIntent` re-reads everything so hot switching between combos via adb works
the same as today.

## UI

### `SelectorActivity` (rebuilt)

Material card layout, top to bottom:

1. **Camera** — spinner, same labels as today (`ID: 0 (BACK, LEVEL_3)`).
   Shows `CameraDeviceSetup: available / unavailable` under it.
2. **Stream combination** — spinner over `Catalog.shapes` labelled by
   signature and source tags, e.g. `priv+priv+jpeg  [10-bit] [EIS]`.
3. **Streams** — one row per stream in the chosen shape:
   `#0 PRIV  [size ▼]  [consumer ▼]  [use case ▼]  HLG10 ☐`.
   Size candidates come from `ShapeStream.sizes`; consumer and use case
   default from `StreamRoleAssigner`; HLG10 checkbox enabled only when
   `is10BitCapable` and the HDR profile ≠ STANDARD.
4. **FPS range** — spinner over `Catalog.fpsRanges`, shown as `[30, 30]`.
   Ranges whose upper bound is 30 or 60 are listed first (ITS `_FPS_30_60`).
5. **Dynamic range** — spinner, same content as today.
6. **Stabilization** — spinner, same content as today; default from
   `StreamRoleAssigner` when the user toggles "stabilized".
7. **Result bar** (pinned at bottom):
   ```
   priv:1920x1080+priv:3840x2160+jpeg:4096x3072 · [30,30] · HLG10 · EIS ON
   HAL claims support: ✅ SUPPORTED   (isSessionConfigurationSupported)
   ```
   Re-evaluated 250 ms after the last change. States: `SUPPORTED` (green),
   `NOT_SUPPORTED` (red, "Open anyway" secondary button), `UNAVAILABLE`
   (grey, reason text), `checking…`.
8. **Open camera** button. Copies the ITS string to the clipboard on long
   press.

A "Legacy mode" overflow item keeps the current 5-spinner screen reachable for
the old stress-test extras.

### `MainActivity` HUD

A collapsible overlay (tap the resolution text to toggle) that does not move
any existing control:

```
priv:1920x1080+priv:3840x2160+jpeg:4096x3072
target [30,30]  measured 29.97 fps
HLG10 · EIS ON · ISO 400 · 8.3 ms · phys 0
```

Measured fps turns red when outside `[min − 1.1, max + 1.1]` (ITS
`_FPS_ATOL_METADATA`). If session configuration fails, the HUD shows
`SESSION CONFIGURE FAILED` in red and a Toast fires. Shutter behaviour is
unchanged: photo mode captures to the `STILL` reader if present; video mode
toggles the recorder if a `VIDEO` stream exists, otherwise shows a Toast.

## Error handling

| Situation | Behaviour |
|---|---|
| `isCameraDeviceSetupSupported` false | Result bar shows `UNAVAILABLE: CameraDeviceSetup not supported`; Open still allowed. |
| Query throws `IllegalArgumentException` | `UNAVAILABLE: <message>`; Open still allowed. |
| Mandatory keys all null | Shapes list empty; UI shows "HAL reports no mandatory combinations" and falls back to legacy screen. |
| `onConfigureFailed` at runtime | HUD red banner + Toast; camera stays open, no auto-retry. |
| Recorder prepare fails (e.g. Main10 unsupported) | Toast, VIDEO stream falls back to an off-screen `SurfaceTexture` so the session shape is preserved; HUD notes "video: no encoder". |
| Combo spec unparsable from adb | Log + Toast, `featureCombo = null`, legacy path runs. |

## Testing

JVM unit tests (existing `unitTests.isReturnDefaultValues = true`):

- `FeatureComboTest`: `toItsString`, `toSpecString`, `parseSpec` round-trip,
  unknown format token, missing consumer token defaults.
- `StreamRoleAssignerTest`: single PRIV; PRIV+JPEG; PRIV+PRIV; PRIV+YUV+PRIV;
  hlg10 gating by `is10BitCapable`; stabilization mode selection.
- `ComboCatalogMergeTest`: dedupe by signature, size union and ordering,
  reprocessable/input drop, non-PRIV-first drop.
- `FpsMeterTest`: < 2 samples → null; exact 30 fps; ring-buffer wraparound.
- Existing `StreamManagerTest` keeps passing.

On-device verification (manual, documented in the plan):

- Selector shows the same shapes as `test_log.DEBUG` "Queryable stream
  combinations" for camera 0.
- `priv:1920x1080` at `[30,30]` → HUD measures ~30 fps.
- `priv:1920x1080+priv:3840x2160` with recorder → mp4 lands via
  `MediaRepository`.
- Legacy script `stress_test_single_stream.sh` still runs.
