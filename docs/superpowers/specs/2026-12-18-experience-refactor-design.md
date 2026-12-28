# Camera Frontend-Backend Experience & Architecture Design Spec

## 1. Context & Motivation

The `my-camera` application was originally conceived as a low-level camera validation and debug tool for Camera HAL / Framework engineers. Over time, extensive capabilities (Feature Combos, RAW sensor capture, multi-camera inspection, stress suites) were added.

However, the current user experience between the UI frontend and camera engine backend has become disjointed:
1. **Destructive Navigation**: Clicking "Settings" inside `MainActivity` executes `startActivity(SelectorActivity); finish()`, destroying the camera device and activity lifecycle just to inspect or change an option.
2. **Camera Switching State-Loss**: Clicking `btnSwitch` hardcodes camera `"0"` and `"1"` and invokes `launchManager.clearOverrides()`, which immediately strips away user-configured Feature Combos (e.g. 60 FPS, HLG10 HDR), silently falling back to the legacy pipeline.
3. **Viewfinder Clutter & Gesture Conflicts**: A redundant `manual_3a_bar` covers the lower portion of the viewfinder while `ev_seekbar` collides with vertical drag-to-expose gestures in `previewGestureDetector`.
4. **Watchdog Deficit in RAW & Still Capture**: `RawCaptureCoordinator` lacks a timeout watchdog. If the camera HAL drops an image buffer or metadata frame, `btnShutter` remains disabled indefinitely until application restart.
5. **Session Open/Close Race Condition**: Switching cameras calls `closeCamera()` and immediately `openCamera()` without waiting for HAL `onClosed`, risking `ERROR_CAMERA_IN_USE`.

## 2. Goals & Non-Goals

### Goals
- **Non-Destructive In-App Settings**: Allow adjusting camera parameters (Camera ID, Dynamic Range, EIS, FPS) via a non-destructive `QuickSettingsBottomSheet` within `MainActivity` without finishing the activity.
- **Intelligent Camera Switching**: Provide dynamic camera discovery (supporting arbitrary rear/front/external IDs) and preserve or adapt user configuration (Feature Combo/FPS/HDR) when switching lenses.
- **Capture Watchdog Resiliency**: Implement a timeout watchdog in `RawCaptureCoordinator` and still capture flows so the UI shutter button can never become permanently locked.
- **Ergonomic Viewfinder & Touch 3A**: Remove the clunky, screen-obstructing `manual_3a_bar`. Centralize AF/AE indicator, 3A lock, and EV feedback into `FocusOverlayView` with intuitive gestures (tap = focus, long-press = lock, double-tap = reset to auto).
- **Graceful Error Feedback**: Replace silent log warnings and transient toasts with clear, actionable status indications.

### Non-Goals
- Replacing the entire UI framework with Jetpack Compose (keep standard Android Views and Material Components).
- Rewriting the specialized stress testing activities (`VtsSessionStressTester`, `PhysicalMultiCameraActivity`) at this stage.

## 3. Architecture & Components

```
                   +-----------------------------+
                   |       MainActivity          |
                   +--------------+--------------+
                                  |
         +------------------------+------------------------+
         |                        |                        |
         v                        v                        v
+------------------+    +-------------------+    +--------------------+
| QuickSettings    |    | CameraSwitchPolicy|    | FocusOverlayView   |
| BottomSheet      |    | & SelectionPrefs  |    | (Ring, Lock, EV)   |
+------------------+    +-------------------+    +--------------------+
                                  |
                                  v
                        +-------------------+
                        |   CameraEngine    |
                        +---------+---------+
                                  |
                   +--------------+--------------+
                   |                             |
                   v                             v
         +-------------------+         +--------------------+
         |   StreamManager   |         | RawCapture         |
         | & Configurator    |         | Coordinator        |
         +-------------------+         | (with Watchdog)    |
                                       +--------------------+
```

### 3.1 CameraSwitchPolicy
- Evaluates `CameraCharacteristics.LENS_FACING` across all camera IDs from `CameraManager`.
- Chooses the next complementary camera (back -> front, front -> back, or cycles multi-camera IDs).
- Consults `SelectionPrefs`: if destination camera has stored preferences, loads them; otherwise retains user's HDR / EIS / FPS preferences and adapts the stream size to the new camera's supported resolutions.
- Enforces synchronized switching: closes current camera, waits for `onCameraClosed()`, then opens target camera.

### 3.2 Capture Watchdog in RawCaptureCoordinator
- Adds a configurable timeout watchdog (default 4000ms).
- When a capture request is submitted, the watchdog is armed.
- If either the `Image` buffer or `TotalCaptureResult` fails to arrive within the timeout window, the coordinator cancels the in-flight state, discards any orphan buffer, notifies `onTimeout`, and restores stream readiness.

### 3.3 QuickSettingsBottomSheet
- Hosted by `MainActivity` as a `BottomSheetDialogFragment`.
- Exposes:
  - Camera Selector (dropdown of all available IDs with facing & hardware level).
  - Feature Combo / Stream profile presets (e.g., Preview+Still, Preview+Video, 60fps, 4K).
  - Dynamic Range (SDR / HLG10 HDR).
  - Stabilization (EIS Off / On / Preview).
  - Link to "Full HAL Diagnostic Suite" (`SelectorActivity`) without finishing `MainActivity`.
- On apply, informs `MainActivity` to update `LaunchOverrideManager` and reconfigure the camera session.

### 3.4 Viewfinder & 3A Refinement
- Removes `manual_3a_bar` and `ev_seekbar` from `activity_main.xml`.
- Replaces gesture heuristics:
  - Tap: AF/AE at coordinates, shows focus ring + EV scale indicator.
  - Drag vertical: adjusts EV smoothly and updates `FocusOverlayView` EV scale.
  - Long press: Locks AE/AF and shows "AE/AF LOCK" badge.
  - Double tap: Resets 3A to Auto and clears overlay.
  - Overlay auto-fades after 3 seconds of inactivity.
