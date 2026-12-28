# RAW 拍照支持报告

## 完成内容

- 支持 `FeatureCombo` 中 `RAW_SENSOR` analysis stream 作为拍照目标。
- 支持“预览 + RAW”且没有 JPEG `STILL` stream 的组合直接拍摄 DNG。
- 复用已配置的 RAW `ImageReader` 和 session surface，不重建 camera session。
- 拍照期间临时替换 RAW reader listener，使用 `RawCaptureCoordinator` 配对 `Image` 与 `TotalCaptureResult`，完成后恢复原 analysis listener。
- 单流 RAW 路径改为复用同一套拍照协调逻辑。

## 验证

- `.\gradlew.bat testDebugUnitTest`：通过。
- `.\gradlew.bat assembleDebug`：通过。
- 已安装 Debug APK 到设备 `N4SM120718`。
- 设备日志确认“预览 + RAW”组合成功创建并配置 `1920x1440 PRIVATE + 4096x3072 RAW` session；随后设备系统在 shell 启动场景回收相机访问并报告 `CAMERA_ERROR(3)`，因此该场景未完成最终 DNG 落盘验证。

## 产物

- APK：`D:\mingjw1\my-camera\app\build\outputs\apk\debug\app-debug.apk`
- 本报告：`D:\mingjw1\my-camera\reports\raw-capture-combo.md`
