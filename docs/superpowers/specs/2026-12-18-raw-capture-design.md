# RAW capture during RAW stream requests

## Intent

Allow the shutter button to capture a usable RAW photo while the app is running
the single-stream `RAW_SENSOR` request. The continuous RAW stream must resume
after the shot and normal JPEG/YUV capture behavior must remain unchanged.

## Goals

- Reuse the existing RAW `ImageReader` and camera session; do not rebuild the
  session for each shot.
- Capture one RAW frame without losing the stream's listener permanently.
- Pair the RAW `Image` with its `TotalCaptureResult` and save a valid DNG.
- Keep the shutter action available in RAW stream mode and report capture/save
  failures explicitly.

## Non-goals

- Adding a concurrent JPEG output to RAW-only sessions.
- Changing feature-combination session selection or camera HAL capability
  discovery.
- Converting RAW data to a JPEG preview.

## Constraints

- Camera2 `DngCreator` requires the camera characteristics and the still
  capture result.
- The existing RAW reader is the only configured RAW output in the single
  stream path, so its listener must be temporarily replaced and restored.
- Image delivery and capture-result callbacks may arrive in either order.

## Approaches

1. Reconfigure a RAW/JPEG dual-output session per shot: broad output support,
   but interrupts the stream and risks device-specific session failures.
2. Reuse the current RAW reader, coordinate the image and capture result, write
   DNG, then restore the stream listener: preserves the session and is the
   selected approach.
3. Save the RAW plane as opaque bytes: smallest change, but it is not a
   portable RAW photo and cannot reliably be opened by standard tools.

## Design

- Extend the camera capture callback with an optional still-result callback.
- Add a repository method that writes a DNG through `DngCreator` and completes
  on the background thread.
- Track whether the active single stream is RAW. For a RAW shutter action,
  install a one-shot listener on the existing reader, coordinate the image and
  result, save the DNG, and restore the continuous listener.
- Keep the existing JPEG path untouched.
- Add focused unit coverage for RAW capture coordination and format selection
  where the Android test environment permits it.

## Builder decisions

- The RAW stream remains paused only for the in-flight still request; it is
  resumed after the capture callback and after the image has been handed to the
  DNG writer.
- RAW files use the existing MediaStore image collection with MIME
  `image/x-adobe-dng`; no synthetic thumbnail is generated when Android cannot
  decode the DNG.
