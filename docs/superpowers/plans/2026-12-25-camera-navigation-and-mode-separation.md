# 【工程实现任务】相机首页导航 Hub 化与 Photo/Video 独立配置重构

## ⚠️ 执行指令（给 主力工程实现者）
- **目标仓库**：当前 Android 项目 `D:\mingjw1\my-camera`。
- **任务性质**：**立即执行的工程重构任务**。不要等待、不要确认历史旧项目的其它消息，请立即在当前工作区进行代码编写、重构与测试验证。
- **详细设计文档**：请参考同目录下的设计规范：`docs/superpowers/specs/2026-12-25-camera-navigation-and-mode-separation-design.md`。

---

## 一、 核心要解决的两个痛点

1. **Size 配置混乱且与相机模式割裂**：
   - 现状：在原 `SelectorActivity` 中把 Photo 尺寸（流中的 JPEG）和 `VIDEO mode recording size` 混在一个面板配置，但点击打开相机后却强制停留在 Photo 模式；想录像必须在相机内再点一次 Video，导致底层完全关闭相机并重新打开（黑屏重新建 Session）。
   - 目标：将 Photo 和 Video 配置彻底解耦，在独立配置页（`CameraStudioActivity`）提供独立的拍照面板和录像面板。点击「启动拍照」或「启动录像」时，通过 Intent 携带 `target_mode`（`PHOTO` 或 `VIDEO`），`MainActivity` 直接以目标模式初始化并构建流，消除进相机后的黑屏重连。
2. **首页平铺 6 大测试卡片导致视觉过载**：
   - 现状：`SelectorActivity` 纵向平铺了 6 个大 Card（基础流、物理多摄、VTS 压测、切摄压测、连拍测试、Sweep 遍历），页面长达 530 行 XML + 939 行代码。
   - 目标：将 `SelectorActivity` 精简为轻量 Test Hub 导航中心，保留 4 大高辨识度导航卡片（Camera Studio、HAL Combo Explorer、Physical Multi-Camera、Stress Lab）。

---

## 二、 具体实现任务分解与 Checklist

### Task 1: 运行时模式直达协议扩展 (`LaunchOverrideManager` & `MainActivity`)
- [ ] 修改 `app/src/main/java/com/mingjw/camera/core/LaunchOverrideManager.kt`：
  - 增加属性 `var targetMode: CameraMode = CameraMode.PHOTO`（或对应的模式字段）；
  - 在 `readFromIntent(intent: Intent)` 中解析 `target_mode` 或 `mode` extra（例如 `"video"` 或 `1` 为 `CameraMode.VIDEO`，默认 `CameraMode.PHOTO`）。
- [ ] 修改 `app/src/main/java/com/mingjw/camera/MainActivity.kt`：
  - 在 `onCreate` / `initEngine` 阶段，将 `currentMode` 初始化为 `launchManager.targetMode`；
  - 根据初始模式更新 UI（若为 Video 模式，快门按钮显示红色录制内圈，模式指示高亮 Video）；
  - 确保直接以 Video 模式冷启动时，构建包含录像流的 Session，结合已有的 `RepeatingStreamPolicy` 保证空闲预览不向录像流发帧，点击录像即开始发帧，绝不触发二次黑屏重连。

### Task 2: 独立创建 CameraStudio 页面 (`CameraStudioActivity`)
- [ ] 新建 `app/src/main/java/com/mingjw/camera/CameraStudioActivity.kt` 与布局 `app/src/main/res/layout/activity_camera_studio.xml`：
  - 顶部提供清晰的「📷 拍照模式 (Photo)」与「🎥 录像模式 (Video)」分栏切换（例如 Tab 切换或分段按钮）；
  - **Photo 模式面板**：
    - Camera ID 选择；
    - 预览分辨率选择（标明 4:3 或 16:9 比例，避免拉伸）；
    - 拍照格式选择（JPEG / RAW_SENSOR / Ultra HDR）；
    - 照片输出分辨率选择；
    - 闪光灯开关；
    - 「📷 启动拍照」按钮 -> 启动 `MainActivity`，携带 `target_mode = PHOTO` 及拍照相关尺寸参数。
  - **Video 模式面板**：
    - Camera ID 选择；
    - 录像分辨率选择（通过 `EncoderSupport` 过滤出编码器支持的常用分辨率：4K 3840×2160、1080P 1920×1080、720P 1280×720 等）；
    - 录制帧率（30 / 60 fps）；
    - 视频防抖模式（关闭 / EIS / 预览防抖）；
    - HDR 规格（SDR / HLG10）；
    - 「🎥 启动录像」按钮 -> 启动 `MainActivity`，携带 `target_mode = VIDEO` 与对应 `video_width`、`video_height` 等参数。

### Task 3: 独立创建压力测试实验室页面 (`StressLabActivity`)
- [ ] 新建 `app/src/main/java/com/mingjw/camera/StressLabActivity.kt` 与布局 `app/src/main/res/layout/activity_stress_lab.xml`：
  - 将原 Card 3（VTS 压测）、Card 4（切摄压测）、Card 5（连拍测试）的相关 UI 和控制逻辑迁移到 `StressLabActivity` 中；
  - 保持原有的压测控制逻辑、进度条展示与跑分统计，具有独立的生命周期，避免在首页滑动时误触。

### Task 4: 首页 Test Hub 导航化 (`SelectorActivity`)
- [ ] 精简 `app/src/main/res/layout/activity_selector.xml` 与 `app/src/main/java/com/mingjw/camera/SelectorActivity.kt`：
  - 移除平铺的压测卡片（已迁移到 `StressLabActivity`）；
  - 首页呈现 4 大核心导航卡片（每个卡片有标题、简短描述、高亮图标/彩色卡片背景与进入按钮）：
    1. **📷 Camera Studio** -> 点击启动 `CameraStudioActivity`；
    2. **🔬 HAL Combo Explorer** -> 专家多流组合拼装与 Mandatory Sweep（保留现有的高级组合功能与扫表功能）；
    3. **🔭 Physical Multi-Camera** -> 点击启动现有的 `PhysicalMultiCameraActivity`；
    4. **⚡ Reliability & Stress Lab** -> 点击启动 `StressLabActivity`。
- [ ] 在 `app/src/main/AndroidManifest.xml` 中注册 `CameraStudioActivity` 和 `StressLabActivity`。

### Task 5: 验证与交付标准
- [ ] 运行单元测试：`.\gradlew.bat testDebugUnitTest` 必须 100% 通过（`BUILD SUCCESSFUL`）。
- [ ] 运行编译打包：`.\gradlew.bat assembleDebug` 必须成功构建 Debug APK。
- [ ] 检查向下兼容性：确保原先的脚本（如 `run_feature_combo.sh`、`test_all_cameras_capture.bat` 等）调用 `MainActivity` 的 Intent 协议不受破坏。
