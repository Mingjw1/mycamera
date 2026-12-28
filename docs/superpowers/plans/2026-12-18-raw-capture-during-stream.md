# RAW Capture During Stream Requests Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the shutter capture a valid DNG while a single `RAW_SENSOR` stream is active, then resume the stream.

**Architecture:** Keep the existing camera session and RAW `ImageReader`. Add a small result/image coordinator, propagate the still `TotalCaptureResult`, write the paired image with `DngCreator`, and restore the continuous RAW listener after completion. JPEG/YUV capture remains on the existing path.

**Tech Stack:** Kotlin, Android Camera2, `ImageReader`, `DngCreator`, MediaStore, JUnit.

**Spec:** `docs/superpowers/specs/2026-12-18-raw-capture-design.md`

## Global Constraints

- Reuse the existing RAW reader and camera session; do not rebuild the session for each shot.
- Pair the RAW `Image` with its `TotalCaptureResult` before writing the DNG.
- Keep the existing JPEG path untouched.
- Surface RAW capture/save failures explicitly through the existing log/toast patterns.

## Review Focus

- Image callback arrives before the capture result: coordinator must wait, not close or save incomplete data.
- Capture result arrives before the image callback: coordinator must still complete exactly once.
- Capture failure or missing session: restore the stream listener and leave no pending capture.
- DNG write failure: close the image and report the failure without disabling the shutter permanently.
- A second shutter tap while a RAW shot is pending: do not submit a second capture.

---

### Task 1: Add testable RAW image/result coordination

**Files:**
- Create: `app/src/main/java/com/mingjw/camera/core/RawCaptureCoordinator.kt`
- Test: `app/src/test/java/com/mingjw/camera/core/RawCaptureCoordinatorTest.kt`

**Interfaces:**
- Produces `RawCaptureCoordinator.submitImage(image: Image)` and `submitResult(result: TotalCaptureResult)`.
- Produces `RawCaptureCoordinator.cancel()`, `isPending`, and a single completion callback containing both values.

- [ ] **Step 1: Write failing unit tests**

Add tests for image-first, result-first, exactly-once completion, cancellation, and duplicate image/result inputs. Use nullable test doubles or a narrowly scoped adapter so the coordinator remains independent of Camera2 framework construction.

- [ ] **Step 2: Run the focused unit test and verify it fails**

Run:

```powershell
.\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.RawCaptureCoordinatorTest"
```

Expected: compilation/test failure because the coordinator does not exist.

- [ ] **Step 3: Implement the coordinator**

Store at most one image and one result, complete only when both exist, clear state before invoking the callback, and close an image received after cancellation or completion.

- [ ] **Step 4: Run the focused unit test and verify it passes**

Run the same Gradle command and expect all coordinator tests to pass.

- [ ] **Step 5: Commit**

```powershell
git add app/src/main/java/com/mingjw/camera/core/RawCaptureCoordinator.kt app/src/test/java/com/mingjw/camera/core/RawCaptureCoordinatorTest.kt
git commit -m "test: coordinate raw image and capture result"
```

### Task 2: Propagate the still capture result and add DNG persistence

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/CameraEngine.kt`
- Modify: `app/src/main/java/com/mingjw/camera/core/MediaRepository.kt`
- Test: `app/src/test/java/com/mingjw/camera/core/MediaRepositoryTest.kt` if the existing test setup supports MediaStore; otherwise cover the repository call contract with the coordinator integration test.

**Interfaces:**
- Extends `CameraEngine.takePicture(..., onCaptureCompleted: ((TotalCaptureResult) -> Unit)? = null, onCaptureFailed: (() -> Unit)? = null)` without breaking existing callers.
- Produces `MediaRepository.saveDng(image: Image, characteristics: CameraCharacteristics, result: TotalCaptureResult, callback: (Boolean) -> Unit)`.

- [ ] **Step 1: Add a failing test for the DNG persistence contract where feasible**

Assert that a successful save uses `image/x-adobe-dng` and a `.dng` filename; assert failure invokes the callback with `false` and closes the image.

- [ ] **Step 2: Run the focused test and verify it fails**

Run the smallest applicable `testDebugUnitTest` selector and expect the new API/behavior to be absent.

- [ ] **Step 3: Add optional capture callbacks to `CameraEngine.takePicture`**

Invoke `onCaptureCompleted` with the `TotalCaptureResult`, invoke `onCaptureFailed` on `onCaptureFailed` and buffer loss, and invoke failure when request submission cannot proceed. Preserve the existing preview restart behavior.

- [ ] **Step 4: Implement `MediaRepository.saveDng`**

Insert a pending MediaStore item with `image/x-adobe-dng`, write `DngCreator(characteristics, result).writeImage(...)`, finalize `IS_PENDING`, and report errors explicitly. Always close the supplied image in the repository method.

- [ ] **Step 5: Run focused tests**

Run the repository/coordinator selectors and expect PASS.

- [ ] **Step 6: Commit**

```powershell
git add app/src/main/java/com/mingjw/camera/core/CameraEngine.kt app/src/main/java/com/mingjw/camera/core/MediaRepository.kt app/src/test
git commit -m "feat: persist raw captures as dng"
```

### Task 3: Integrate RAW shutter capture and stream restoration

**Files:**
- Modify: `app/src/main/java/com/mingjw/camera/core/StreamManager.kt`
- Modify: `app/src/main/java/com/mingjw/camera/core/StreamConfigurator.kt`
- Modify: `app/src/main/java/com/mingjw/camera/MainActivity.kt`

**Interfaces:**
- Produces `StreamManager.setImageReaderListener(handler, listener)` for the existing reader surface.
- Produces `StreamConfigurator.setSingleStreamListener(listener)` and `restoreSingleStreamListener()`.

- [ ] **Step 1: Add the listener-switching test or extend the stream manager test**

Verify that replacing the listener does not replace the reader surface and that the original listener can be restored.

- [ ] **Step 2: Implement listener switching**

Track the single-stream format and original listener in `StreamConfigurator`; use the existing `StreamManager` reader and surface. Do not create or close a second reader during a shot.

- [ ] **Step 3: Add RAW mode handling in `MainActivity.takePicture`**

When the active single-stream format is `ImageFormat.RAW_SENSOR`, reject a second pending shot, install a one-shot listener, submit the still request with the new callbacks, pass image/result pairs to `RawCaptureCoordinator`, call `saveDng`, restore the continuous listener, and update the shutter state/toast. Keep the existing combo STILL/JPEG and legacy JPEG branches unchanged.

- [ ] **Step 4: Handle failure and lifecycle cleanup**

On capture failure, save failure, activity pause, or camera close, cancel the coordinator, restore the stream listener, close any pending image, and re-enable the shutter.

- [ ] **Step 5: Build and run unit tests**

Run:

```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
```

Expected: all unit tests pass and the debug APK assembles successfully.

- [ ] **Step 6: Commit**

```powershell
git add app/src/main/java/com/mingjw/camera/core/StreamManager.kt app/src/main/java/com/mingjw/camera/core/StreamConfigurator.kt app/src/main/java/com/mingjw/camera/MainActivity.kt
git commit -m "feat: capture dng while raw stream is active"
```

### Task 4: Verify on-device RAW flow

**Files:**
- No source changes expected.

- [ ] **Step 1: Install the debug APK on a connected device**

Use the repository's existing ADB/install workflow.

- [ ] **Step 2: Launch the RAW single-stream mode**

Use the existing RAW stream launch option (`stream_combo=5`) and confirm the RAW frame log continues before the shot.

- [ ] **Step 3: Tap the shutter during the active RAW request**

Confirm the shutter is clickable, one `.dng` item appears in MediaStore, and the RAW frame log resumes after the capture.

- [ ] **Step 4: Capture twice with a delay and once with rapid double-tap**

Confirm two delayed shots succeed and rapid input produces only one DNG.

- [ ] **Step 5: Collect logs and verify no unhandled failures**

Check `CaptureTest`, `MediaRepository`, and `StreamConfigurator` logs for a completed capture and restored listener.
