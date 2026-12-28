# RAW16 Format Compatibility — Final Report

## Completed

Tasks 1–4 are complete. Added DNG/RAW format selection, preference persistence, ADB `raw_format` overrides, HAL RAW buffer output, Quick Settings control, and capture-format-specific success feedback.

HAL buffers are streamed in bounded 64 KiB chunks. The writer validates image data, pads only unmapped trailing row padding to the declared stride size, and reports failure for incomplete pixel data. MediaStore publication and cleanup failures are handled without reporting a false success.

## Storage path deviation

The requested `MediaStore.Files` + `application/octet-stream` + `DCIM/MyCamera` combination is rejected by AOSP scoped-storage path validation: generic Files entries are allowed under `Download/` or `Documents/`, not `DCIM/`. HAL RAW files therefore use `Documents/MyCamera/`; DNG/JPEG remain in `DCIM/MyCamera/`. This platform constraint and the tradeoff are recorded in the plan.

## Verification

- `.\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.RawMediaSpecTest"` — passed.
- `.\gradlew.bat testDebugUnitTest` after Task 2 — passed.
- `.\gradlew.bat compileDebugSources` after Task 3 — passed.
- Focused review-fix tests (`RawBufferWriterTest`, `RawSavePolicyTest`, `RawMediaSpecTest`) — passed.
- Final `.\gradlew.bat testDebugUnitTest` — `BUILD SUCCESSFUL`.

No on-device RAW capture was performed. The active checkout contained unrelated pre-existing uncommitted changes, which were left untouched; this plan did not specify commits.

## Final review

The independent review's Critical storage-path and Important buffer-memory, short-buffer, publication, and cleanup findings were addressed. Unknown/vendor-specific CFA values still use the plan's `BAYER` fallback; RGB and MONO are labeled explicitly.
