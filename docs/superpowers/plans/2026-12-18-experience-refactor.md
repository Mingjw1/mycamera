# Camera Frontend-Backend Experience & Architecture Refactor Plan

> **For agentic workers (Copilot / Assistant):**
> Follow this plan task-by-task strictly using Test-Driven Development (TDD).
> Check off tasks using `[x]` as you complete them.
> Do NOT skip steps or combine commits.
> Every task must be verified with `./gradlew testDebugUnitTest` and compile cleanly before committing.
> Once all tasks are executed, notify Gemini CLI for full acceptance review and verification.

**Goal:** Eliminate camera switching state-loss, prevent capture deadlock with watchdogs, provide non-destructive in-app quick settings, and declutter the viewfinder interaction.

**Architecture:**
1. Introduce `CameraSwitchPolicy` to handle multi-camera discovery, safe sequential switching, and preference adaptation without clearing combo settings.
2. Upgrade `RawCaptureCoordinator` with an automated watchdog timeout that cleans up orphan buffers and restores shutter responsiveness if HAL stalls.
3. Clean up `activity_main.xml` by eliminating the redundant bottom `manual_3a_bar`, making `FocusOverlayView` the unified interactive feedback surface for AF, AE, Lock, and EV.
4. Add `QuickSettingsBottomSheet` in `MainActivity` allowing live adjustment of Camera ID, Combo, HDR, and EIS without destroying `MainActivity`.

**Tech Stack:** Kotlin, Android Camera2, Material Components (`BottomSheetDialogFragment`), JUnit4.

**Spec Reference:** `docs/superpowers/specs/2026-12-18-experience-refactor-design.md`

---

### Task 1: CameraSwitchPolicy & Preference Adaptation

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/CameraSwitchPolicy.kt`
- Test: `app/src/test/java/com/mingjw/camera/core/CameraSwitchPolicyTest.kt`
- Modify: `app/src/main/java/com/mingjw/camera/core/LaunchOverrideManager.kt`

**Interfaces:**
- `CameraSwitchPolicy.findNextCameraId(currentId: String, allCameraIds: List<String>, facingMap: Map<String, Int>): String`
  - When facing is front, switches to the first available back camera.
  - When facing is back, switches to the first available front camera.
  - If no opposite facing exists, cycles to the next camera ID in `allCameraIds`.
- `CameraSwitchPolicy.resolveConfigForSwitch(targetId: String, currentPrefs: SelectionPrefs.Saved?, targetSavedPrefs: SelectionPrefs.Saved?): SelectionPrefs.Saved?`
  - If `targetSavedPrefs` exists, uses it.
  - If `targetSavedPrefs` is null but `currentPrefs` exists, creates an adapted `SelectionPrefs.Saved` for `targetId` retaining the same FPS range, EIS mode, and HDR profile.
- `LaunchOverrideManager.applySaved(saved: SelectionPrefs.Saved)`:
  - Updates `cameraId`, `featureCombo`, `eisMode`, `hdrProfile`, and `videoSize` from `SelectionPrefs.Saved`.

- [x] **Step 1: Write failing unit tests for `CameraSwitchPolicy`**

In `app/src/test/java/com/mingjw/camera/core/CameraSwitchPolicyTest.kt`:
- Test switching from back (`0`) to front (`1`).
- Test switching from front (`1`) to back (`0`).
- Test fallback cycling when multiple cameras exist (e.g. `["0", "1", "2", "3"]`).
- Test preference reuse when `targetSavedPrefs` is available.
- Test preference adaptation (retaining FPS, EIS, HDR) when `targetSavedPrefs` is null.

- [x] **Step 2: Run the test and verify it fails**

```powershell
.\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.CameraSwitchPolicyTest"
```
Expected: Compilation failure because `CameraSwitchPolicy` does not exist yet.

- [x] **Step 3: Implement `CameraSwitchPolicy` and update `LaunchOverrideManager`**

- Create `app/src/main/java/com/mingjw/camera/core/CameraSwitchPolicy.kt` with pure functions.
- Add `applySaved(saved: SelectionPrefs.Saved)` to `LaunchOverrideManager.kt`.

- [x] **Step 4: Run the test and verify it passes**

```powershell
.\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.CameraSwitchPolicyTest"
```
Expected: All tests in `CameraSwitchPolicyTest` PASS.

- [x] **Step 5: Commit**

```powershell
git add app/src/main/java/com/mingjw/camera/core/CameraSwitchPolicy.kt app/src/test/java/com/mingjw/camera/core/CameraSwitchPolicyTest.kt app/src/main/java/com/mingjw/camera/core/LaunchOverrideManager.kt
git commit -m "feat: add CameraSwitchPolicy and selection adaptation"
```

---

### Task 2: Capture Watchdog Timeout in RawCaptureCoordinator

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/RawCaptureCoordinator.kt`
- Test: `app/src/test/java/com/mingjw/camera/core/RawCaptureCoordinatorTest.kt`
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt`

**Interfaces:**
- `RawCaptureCoordinator` receives an optional `onTimeout: () -> Unit = {}` callback.
- `RawCaptureCoordinator.triggerTimeout()` or watchdog timer cancels in-flight capture, invokes `onDiscardImage` on any buffered image, marks `active = false`, and invokes `onTimeout()`.
- `MainActivity.takeRawPicture()` arms a timeout (e.g. 4000ms) on `mainHandler`. If the watchdog triggers:
  - Invokes `coordinator.triggerTimeout()`.
  - Re-enables `btnShutter`.
  - Restores stream listener.
  - Shows Toast: `"RAW capture timed out - restored"`.

- [x] **Step 1: Write failing unit tests for `RawCaptureCoordinator` timeout**

In `app/src/test/java/com/mingjw/camera/core/RawCaptureCoordinatorTest.kt`:
- Test timeout when image arrived but result never arrived: coordinator becomes inactive, buffered image is discarded, `onTimeout` is called, and late result is ignored.
- Test timeout when result arrived but image never arrived: coordinator becomes inactive, `onTimeout` is called, and late image is discarded.
- Test that timeout does not fire if completed successfully.

- [x] **Step 2: Run unit test and verify it fails**

```powershell
.\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.RawCaptureCoordinatorTest"
```
Expected: Failure due to missing timeout API.

- [x] **Step 3: Implement timeout in `RawCaptureCoordinator.kt` and wire into `MainActivity.kt`**

- Update `RawCaptureCoordinator.kt` to support `triggerTimeout()` and `onTimeout`.
- In `MainActivity.takeRawPicture()`, post a delayed `rawCaptureTimeout` runnable (4000ms); remove callback on normal completion/failure.

- [x] **Step 4: Run focused unit test and verify it passes**

```powershell
.\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.RawCaptureCoordinatorTest"
```
Expected: PASS.

- [x] **Step 5: Commit**

```powershell
git add app/src/main/java/com/mingjw/camera/core/RawCaptureCoordinator.kt app/src/test/java/com/mingjw/camera/core/RawCaptureCoordinatorTest.kt app/src/main/java/com/mingjw/camera/MainActivity.kt
git commit -m "fix(capture): add watchdog timeout to RawCaptureCoordinator"
```

---

### Task 3: Declutter Viewfinder & Integrate Focus/EV Gestures

**Files:**
- Modify: `app/src/main/res/layout/activity_main.xml`
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt`

**Objectives:**
- Remove the intrusive `manual_3a_bar` layout from `activity_main.xml` (remove `ev_seekbar`, `txt_ev_value`, `btn_3a_lock`, `btn_3a_auto`).
- In `MainActivity.kt`:
  - Remove all references to `evSeekBar`, `txtEvValue`, `btn3aLock`, `btn3aAuto`.
  - Maintain 3A lock status and EV adjustments using `FocusOverlayView`'s built-in drawing.
  - Double-tap on preview resets 3A to AUTO (`cameraEngine.manual3A.reset()`, `focusOverlay.clear()`).
  - Long-press locks 3A and marks `focusOverlay.locked = true`.
  - Single tap focuses at coordinates and displays focus ring + EV scale.

- [x] **Step 1: Update `activity_main.xml`**

Remove the `LinearLayout` with `android:id="@+id/manual_3a_bar"` completely. Verify layout constraints remain valid and clean.

- [x] **Step 2: Update `MainActivity.kt` gesture handling and 3A sync**

- Remove binding and click listeners for `manual_3a_bar` elements.
- Add double-tap detection in `previewGestureDetector` to call `cameraEngine.manual3A.reset()` and `focusOverlay.clear()`.
- Ensure EV drag cleanly calls `cameraEngine.manual3A.setExposureCompensation(index)` and `focusOverlay.showEv(...)`.

- [x] **Step 3: Compile and run test suite**

```powershell
.\gradlew.bat testDebugUnitTest
```
Expected: PASS with 0 layout/compilation errors.

- [x] **Step 4: Commit**

```powershell
git add app/src/main/res/layout/activity_main.xml app/src/main/java/com/mingjw/camera/MainActivity.kt
git commit -m "refactor(ui): remove redundant 3a bar and unify touch ev gestures"
```

---

### Task 4: In-App Non-Destructive QuickSettingsBottomSheet

**Files:**
- Create: `app/src/main/res/layout/sheet_quick_settings.xml`
- Create: `app/src/main/java/com/mingjw/camera/QuickSettingsBottomSheet.kt`
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt`

**Objectives:**
- Create `QuickSettingsBottomSheet` extending `com.google.android.material.bottomsheet.BottomSheetDialogFragment`.
- Provide:
  - Camera ID selector (showing all cameras with Facing: BACK / FRONT and ID).
  - Mode toggle: PHOTO / VIDEO.
  - Dynamic Range selector: SDR / HLG10 HDR.
  - Video Stabilization selector: OFF / ON / PREVIEW.
  - Button "Advanced Diagnostics & Suites" (opens `SelectorActivity` WITHOUT calling `activity.finish()`).
  - Button "Apply" (reconfigures camera session in `MainActivity`).
- In `MainActivity.kt`:
  - When `btnSettings` is tapped, show `QuickSettingsBottomSheet` instead of `finish()`.
  - When `QuickSettingsBottomSheet` applies changes:
    - Update `launchManager` with chosen camera ID, HDR profile, and EIS mode.
    - Save to `SelectionPrefs`.
    - Call `closeAndReopen()` smoothly.

- [x] **Step 1: Create layout `sheet_quick_settings.xml`**

Design clean Material layout with dark theme (#1E1E1E background, clear text labels, spinners/buttons styled cleanly).

- [x] **Step 2: Implement `QuickSettingsBottomSheet.kt`**

- Initialize spinners with camera characteristics from `CameraManager`.
- Expose listener callback: `onApply: (cameraId: String, hdrProfile: Long, eisMode: Int) -> Unit`.
- Add click listener for "Advanced Diagnostics" opening `SelectorActivity` without killing the host.

- [x] **Step 3: Wire `QuickSettingsBottomSheet` in `MainActivity.kt`**

- Replace `btnSettings.setOnClickListener` to display `QuickSettingsBottomSheet`.
- Implement listener to apply settings via `closeAndReopen()`.
- Update `btnSwitch` to use `CameraSwitchPolicy` and `SelectionPrefs` so user intent is preserved.

- [x] **Step 4: Verify build and unit tests**

```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
```
Expected: All tests pass, debug APK builds cleanly.

- [x] **Step 5: Commit**

```powershell
git add app/src/main/res/layout/sheet_quick_settings.xml app/src/main/java/com/mingjw/camera/QuickSettingsBottomSheet.kt app/src/main/java/com/mingjw/camera/MainActivity.kt
git commit -m "feat(ui): add non-destructive QuickSettingsBottomSheet and dynamic camera switch"
```

---

### Task 5: Final End-to-End Verification & Acceptance Protocol

**Responsibility:** Gemini CLI

- [ ] **Step 1: Full Test Suite Execution**

Run:
```powershell
.\gradlew.bat testDebugUnitTest --continue
```
Confirm 100% test pass rate with zero regression.

- [ ] **Step 2: Static Code & Lint Inspection**

Review:
- `git diff HEAD~4`
- Verify no memory leaks (e.g. unclosed ImageReaders, persistent Handler callbacks).
- Verify edge-to-edge window insets compatibility on Android 15 (targetSdk 35).
- Verify camera switch avoids `ERROR_CAMERA_IN_USE` by leveraging `syncSwitch` and `onCameraClosed`.

- [ ] **Step 3: APK Assembly Verification**

Run:
```powershell
.\gradlew.bat assembleDebug
```
Confirm successful build of `app-debug.apk`.
