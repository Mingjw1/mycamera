# Camera HAL 输出分辨率枚举

## 完成内容

- `ComboCatalog` 枚举所选 Camera2 设备 `StreamConfigurationMap` 中 HAL 报告的全部输出格式及其尺寸。
- Android 12（API 31）及以上同时枚举 `SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION`，与普通 stream map 分组展示。
- 附加查询 `SurfaceTexture`、`MediaRecorder`、`MediaCodec` 类目标可用尺寸；合并重复项并按像素面积降序排列，保留竖屏方向尺寸。
- 选择器新增“SHOW ALL HAL OUTPUT SIZES”明细窗，可复制包含 Camera ID、格式/目标、map 来源和尺寸的清单。
- Legacy 选择器在普通 map 缺失但最大分辨率 map 存在时仍可读取预览/JPEG 尺寸。
- 增加尺寸归并及清单格式化的单元测试。
- 补齐 `CameraEngine.startFlushStress` / `stopFlushStress`，让 `MainActivity` 的 flush-stress 广播可以启动或停止当前会话任务；相机断开、报错、关闭时也会终止任务，结束后恢复原 repeating request。

此功能读取 Android Camera2 暴露的 HAL stream-configuration metadata；不通过 `dumpsys media.camera` 解析设备 shell 文本。

## 验证

- `git diff --check`（本次主要变更文件）：通过。
- `.\gradlew.bat testDebugUnitTest --no-daemon`：通过，Kotlin 编译和全部单元测试成功。
- 未连接 Android 设备，尚未进行运行时 HAL 枚举验证。
