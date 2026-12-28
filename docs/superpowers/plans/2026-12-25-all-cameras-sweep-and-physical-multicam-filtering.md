# 【工程实现任务】内嵌全摄全格式巡检压测与物理多摄白名单过滤及指定物理摄拍照

## ⚠️ 执行指令（给 主力工程实现者）
- **目标仓库**：当前 Android 项目 `D:\mingjw1\my-camera`。
- **任务性质**：**立即执行的工程实现任务**。不要等待、不要确认历史旧项目的其它消息，请立即在当前工作区进行代码编写、重构与测试验证。
- **详细设计文档**：请参考同目录下的设计规范：`docs/superpowers/specs/2026-12-25-all-cameras-sweep-and-physical-multicam-filtering.md`。

---

## 一、 任务目标与需求分解

### Task 1: 物理多摄页面 (`PhysicalMultiCameraActivity.kt`) 白名单过滤与指定物理摄拍照加固
- [ ] 检查并修改 `PhysicalCameraDiscovery.kt` 或 `PhysicalMultiCameraActivity.kt`：
  - 修改 `loadCameraList(initialId: String)`：
    - 读取 `cameraManager.cameraIdList`，逐个获取 `CameraCharacteristics`；
    - 检查 `caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)` 且 `chars.physicalCameraIds.isNotEmpty()`；
    - 过滤出仅支持物理多摄的逻辑 Camera ID，填充至 `spinnerBaseCamera`（显示名称例如 `Camera 0 (Logical Multi-Cam: 2 Physicals: [2, 3])`）；
    - 若设备没有任何 Camera ID 支持多摄，显示显眼的空态警告横幅，禁用拍照与 Session 配置按钮，避免向单摄下发物理流引发 Crash。
  - 检查并确保指定物理摄拍照时：
    - 正确调用 `outputConfig.setPhysicalCameraId(targetPhysicalId)`；
    - 在下发 `STILL_CAPTURE` 时，将该物理流 Surface 添加为 target；
    - 拍照结果的 `TotalCaptureResult` 中通过 `result.physicalCameraResults[targetPhysicalId]` 解析物理元数据（曝光时间、焦距、感光度）并展示。

### Task 2: 实现全摄全格式巡检执行器 (`AllCamerasSweepRunner.kt`)
- [ ] 新建 `app/src/main/java/com/mingjw/camera/core/stress/AllCamerasSweepRunner.kt`：
  - 纯 Kotlin 原生实现（替代外部 `tools/test_all_cameras_capture.py`）；
  - 枚举所有可用摄像头（逻辑摄 + 物理摄）；
  - 检查每个摄像头支持的静态拍照格式：
    - JPEG
    - RAW_SENSOR (DNG)
    - JPEG_R (Ultra HDR, API 34+)
    - HEIC (若支持)
  - 针对每个格式使用最大输出分辨率（来自 `StreamConfigurationMap.getOutputSizes(format)`）；
  - 顺序自动化执行：
    1. 打开相机；
    2. 创建单流或预览+抓拍流 CaptureSession；
    3. 下发单帧拍照请求；
    4. ImageReader 接收到图像后存盘至公共测试报告目录（或临时目录）；
    5. 执行端侧轻量质检：
       - 文件大小 > 0 字节且高于最小安全阈值（如 JPEG > 50KB，RAW16 > 2MB）；
       - JPEG/JPEG_R/HEIC：调用 `BitmapFactory.decodeByteArray` 校验能成功解码，采样中心及边缘像素确保非全黑（均值 > 2.0）且非全绿/粉屏花图；
       - RAW_SENSOR：检查 DNG/TIFF Header 是否合法；
    6. 记录耗时与状态（PASS / FAIL / UNSUPPORTED），关闭会话并切换到下一个格式/相机；
  - 提供回调接口：`onProgress(current: Int, total: Int, item: SweepItemResult)`，`onComplete(summary: SweepSummaryResult)`；
  - 接入 `StressReportManager`，输出包含全摄兼容性矩阵的 `report.json`、`report.html` 与 `summary.txt`。

### Task 3: 在 `StressLabActivity` 中增加全摄巡检卡片
- [ ] 在 `app/src/main/res/layout/activity_stress_lab.xml` 中增加卡片：
  - **05 · All-Cameras & Formats Capture Sweep**
  - 提供格式范围下拉（全部格式 / 仅 RAW / 仅 Ultra HDR / 仅 JPEG）；
  - 启动/停止巡检按钮；
  - 实时进度条与状态文本（如 `[8/18] Cam 0 RAW_SENSOR 4000x3000 -> PASS (23.4MB)`）；
  - 巡检完成后展示报告路径并提供「一键查看」与「分享报告」按钮。
- [ ] 在 `app/src/main/java/com/mingjw/camera/StressLabActivity.kt` 中绑定该卡片的交互逻辑与生命周期（结合 WakeLock 保活）。

### Task 4: 单元测试与构建验证
- [ ] 编写 `AllCamerasSweepRunnerTest.kt`，验证多摄能力过滤与格式探测逻辑；
- [ ] 运行 `.\gradlew.bat testDebugUnitTest` 确保 100% 通过；
- [ ] 运行 `.\gradlew.bat assembleDebug` 确保成功构建 Debug APK。
