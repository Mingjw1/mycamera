# Camera preview aspect ratio

## Conclusion

Yes. The camera preview should preserve the stream's aspect ratio instead of stretching its
pixels to the fixed preview container. For a full-bleed camera UI, center-crop is appropriate:
it fills the container without distortion and crops only the excess edges. An aspect-fit
alternative would show the whole frame but leave empty bars.

## Repository findings

`MainActivity.applyPreviewTransform()` already applies `PreviewTransform.centerCrop()` to the
`TextureView`; `SurfaceView` uses `PreviewTransform.coverSize()` and relies on the parent
container to clip the excess. The current uncommitted `PreviewTransform` update also treats
buffers with `width < height` as upright portrait content rather than swapping their sides.

Added a regression test for a `1080x1920` stream rendered into a `1080x1440` canvas. It verifies
that the preview covers the canvas by cropping vertically and that the cover dimensions remain
`1080x1920`.

## Verification

Passed:

```text
.\gradlew.bat :app:testDebugUnitTest --tests com.mingjw.camera.core.combo.PreviewTransformTest
```

No live camera/device visual check was available, so if stretching remains on-device despite
this transform, capture the device's preview buffer size, display rotation, and
`previewTransform` log line to narrow down the remaining runtime mismatch.
