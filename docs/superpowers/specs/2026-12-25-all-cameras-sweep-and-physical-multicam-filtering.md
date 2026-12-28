# 全摄全格式抓拍巡检内嵌与物理多摄白名单过滤设计规范

## 1. 需求背景与目标

本期重构包含两项紧密相关的相机能力加固：
1. **脱机全摄全格式巡检内嵌**：
   原本的 `tools/test_all_cameras_capture.py` 必须依赖 PC 端 Python 与 ADB 环境。现需将其原生用 Kotlin 实现为 `AllCamerasSweepRunner` 并嵌入 `StressLabActivity`（作为 **05 · All-Cameras & Formats Capture Sweep** 独立卡片），能够脱机遍历当前设备所有摄像头及其支持的拍照流格式（JPEG、RAW_SENSOR、JPEG_R、HEIC），自动抓拍并进行端侧轻量质检，生成全摄全格式兼容性矩阵报告落盘至公共目录。
2. **物理多摄页面 (`PhysicalMultiCameraActivity`) 能力白名单与指定物理摄拍照**：
   - 当前页面直接将 `cameraManager.cameraIdList` 全部塞入 Spinner，导致单摄（如前摄 ID 1）也被列入，用户选了之后无法正常测试物理多摄；
   - 需直接读取 HAL 底层上报能力 `CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES`，只有具备 `REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA` 且 `physicalCameraIds.isNotEmpty()` 的合法逻辑多摄 ID 才允许出现在选择器中；若整机无多摄，则显示明确空态提示；
   - 用户在页面中选择特定物理子摄（如超广角或主摄），在 `OutputConfiguration` 显式设置 `setPhysicalCameraId(targetId)` 并在 `CaptureRequest` 下发针对该物理摄的拍照请求，拍摄完成后回读 `TotalCaptureResult.physicalCameraResults[targetId]` 检验底层物理元数据。

---

## 2. 详细技术方案

### 2.1 模块一：全摄全格式巡检执行器 (`AllCamerasSweepRunner.kt`)
- **功能职责**：
  - 自动枚举当前设备所有合法的 `Camera ID`；
  - 针对每个 Camera，通过 `StreamConfigurationMap` 检测支持的拍照格式：
    - `ImageFormat.JPEG` (0x100)
    - `ImageFormat.RAW_SENSOR` (0x20)
    - `ImageFormat.JPEG_R` (0x1005，Android 14+ Ultra HDR)
    - `ImageFormat.HEIC` (0x48454946，若系统支持)
  - 对每个支持的格式，选取最大可用分辨率（或支持全分辨率遍历抽样）；
  - 逐个执行自动化抓拍会话：
    - 开摄 -> 创建含该格式 ImageReader 的 CaptureSession -> 等待预览稳定（可选 3~5 帧）-> 下发 STILL_CAPTURE -> 收集图片数据 -> 释放并关闭；
  - **端侧轻量质检**：
    - 文件非 0 字节且大于基础阈值；
    - 对 JPEG/JPEG_R/HEIC：尝试 `BitmapFactory.decodeByteArray` 验证是否能成功解码，采样中间及四角像素确保非纯黑（均值 > 2.0）及非全绿/粉屏花图；
    - 对 RAW_SENSOR：校验 DNG TIFF 头部（`II` 或 `MM` 标识）或 Bayer 原始数据长度是否吻合 `width * height * 2`；
    - 记录耗时与状态。
  - **回调与报告接入**：
    - 实时通过 Listener 回传当前执行项、总组合数、实时状态；
    - 结束后通过 `StressReportManager` 产出包含完整兼容性矩阵（HTML 表格与 JSON）的公共报告。

### 2.2 模块二：`StressLabActivity` 界面集成
- 在 `activity_stress_lab.xml` 中增加卡片：
  - **05 · All-Cameras & Formats Capture Sweep**
  - 参数配置：
    - 格式范围选择（全部格式 / 仅 RAW / 仅 Ultra HDR / 仅 JPEG）；
    - 分辨率策略（最大分辨率 / 常用多分辨率）；
    - 帧率与稳定等待时间；
  - 操作按钮：【▶ 开始全摄巡检】与【■ 停止】；
  - 进度展示：进度条 + 动态日志面板，测试完成弹出报告横幅。

### 2.3 模块三：`PhysicalMultiCameraActivity` 白名单过滤与物理抓拍加固
- **白名单过滤**：
  - 使用 `cameraManager.cameraIdList.filter { id -> val chars = cameraManager.getCameraCharacteristics(id); val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf(); caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) && chars.physicalCameraIds.isNotEmpty() }`；
  - 下拉列表仅显示合法的逻辑多摄，并显示物理摄 ID 列表（如 `Camera 0 (Logical Multi-Cam: Physicals 2, 3)`）；
  - 若列表为空，显示友好 Empty State 提示（`当前设备 HAL 未声明 LOGICAL_MULTI_CAMERA 能力`），禁止配置与开摄。
- **指定物理摄拍照下发与校验**：
  - 提供单选：逻辑融合拍、锁定各个物理子摄拍照、全物理摄并发拍；
  - 锁定具体物理摄时，创建 `ImageReader` 并设置 `OutputConfiguration(reader.surface).apply { setPhysicalCameraId(targetId) }`；
  - 在 `CaptureRequest.Builder` 中添加物理 Surface，并调用 `setPhysicalCameraKey` 设置专有控制键；
  - 拍照完成监听 `onCaptureCompleted`，回读 `result.physicalCameraResults[targetId]`，显示物理焦距、物理曝光时间、物理感光度等真实元数据。
