# Camera Navigation Hub & Mode Separation Design Specification

## 1. 背景与现状痛点

当前 `MyCamera` 应用在经过多次功能迭代后，逐步演变成涵盖了普通相机体验、ITS 多流组合、物理多摄巡检、VTS 会话重构压测、快速切摄压测、连拍压测等多维度特性的复杂相机工程套件。然而，随着功能不断堆砌，出现了两项严重的体验与架构缺陷：

### 痛点 1：Size 配置逻辑将 Photo/Video 混杂，且与相机运行时模式割裂
1. **配置态与运行态脱节**：在 `SelectorActivity` 中，用户既配置了拍照尺寸（通过流中的 JPEG 尺寸），又配置了 `VIDEO mode recording size`（录像尺寸），但点击「OPEN CAMERA」进入 `MainActivity` 后，系统始终强制以 `PHOTO` 模式冷启动。
2. **二次黑屏重连（Unnecessary Session Reconnect）**：用户进入相机后，如果想录像，必须手动点击底部的 `VIDEO` Tab，而此时 `MainActivity` 才会动态追加录像流并调用 `closeAndReopen()`，导致底层完全关闭相机并重新打开、重新建 Session，带来明显的黑屏卡顿。
3. **心智模型割裂**：拍照主要关注预览长宽比（4:3 / 16:9）、静态成像格式（JPEG / RAW / Ultra HDR）和分辨率；而录像主要关注视频分辨率（1080P / 4K）、帧率（30 / 60fps）、视频防抖（EIS / OIS）及 HDR 格式（HLG10）。将二者揉在一起不仅参数混杂，而且让测试人员难以明确当前生效的流配置。

### 痛点 2：测试项全部平铺在首页，形成 6 大卡片的“大杂烩”
1. **页面冗长与视觉信息过载**：`SelectorActivity` 采用一个巨大的 ScrollView，直接纵向垂直堆叠了 6 个大卡片（01 基础预览/组合、02 物理多摄、03 VTS 压测、04 切摄压测、05 连拍测试、06 组合遍历）。首屏充斥着密密麻麻的 Spinner、Switch、进度条和实时调试文字。
2. **生命周期与状态管理脆弱**：切摄压测直接在首页后台运行，用户滑动时极易误触；测试状态和预览配置参数混在一个 1000 行的单一 Activity 中，高内聚低耦合原则严重受损。

---

## 2. 总体设计目标

1. **首页转型为 Test Hub（测试仪表盘与导航大厅）**：
   - 首页精简为模块化卡片导航，每个卡片对应一个清晰的测试领域，点击直接进入独立子页面。
   - 首页无冗余调试参数堆叠，清爽直观、秒开无负担。
2. **Photo（拍照）与 Video（录像）配置彻底独立与直达**：
   - 拆分为独立的「拍照配置」与「录像配置」（通过子页面或明确的 Tab 隔离）。
   - 在配置页明确用户的启动意图（拍照或录像），并在 Intent 中携带目标模式（`target_mode`）。
   - 进入 `MainActivity` 时**直接以目标模式启动**，直接构建对应的流与 Session，消除进相机后再切模式的黑屏和 Session 重建。
3. **保留专家级多流（Feature Combo / ITS）与测试工具链兼容性**：
   - 现有的命令行启动脚本（如 `run_feature_combo.sh`、`vts_rapid_session_stress.sh`）完全保持兼容。

---

## 3. 详细架构设计

### 3.1 页面流转与架构拓扑

```
[ App 启动 ]
     │
     ▼
┌─────────────────────────────────────────────────────────────┐
│                   SelectorActivity (Test Hub 首页)           │
│  - 设备相机与硬件级别概览（ID: 0/1/2... · Back/Front · Level 3）│
│  ─────────────────────────────────────────────────────────  │
│  [ 卡片 1 ] 📷 Camera Studio (标准相机模式与直达)              │
│  [ 卡片 2 ] 🔬 HAL Combo Explorer (多流规范与 ITS 组合验证)    │
│  [ 卡片 3 ] 🔭 Physical Multi-Camera (物理多摄与独立 EXIF)      │
│  [ 卡片 4 ] ⚡ Stress Lab (稳定性实验室: 切摄/VTS/连拍压测)     │
└──────┬─────────────────┬─────────────────┬──────────────────┘
       │                 │                 │
       ▼                 ▼                 ▼
┌──────────────┐  ┌──────────────┐  ┌─────────────────────────┐
│CameraStudio  │  │ComboExplorer │  │StressLabActivity        │
│(Photo/Video) │  │Activity      │  │(切摄/VTS/连拍集成控制台) │
└──────┬───────┘  └──────┬───────┘  └─────────────┬───────────┘
       │                 │                        │
       └─────────────────┼────────────────────────┘
                         ▼
        ┌───────────────────────────────────┐
        │     MainActivity (相机运行时渲染引擎) │
        │  - 支持直接进入 PHOTO 模式          │
        │  - 支持直接进入 VIDEO 模式          │
        │  - 支持运行 ITS Combo 多流验证      │
        │  - 纯粹负责相机预览、渲染与交互      │
        └───────────────────────────────────┘
```

---

### 3.2 模块详细设计

#### 模块一：Test Hub 首页重构 (`SelectorActivity`)
- **定位**：轻量级导航中心。
- **UI 布局**：
  - **顶部**：设备型号、Camera2 硬件支持级别概况、当前选中的默认摄像头指示器。
  - **导航网格/卡片列表**：
    1. **📷 Camera Studio（基础相机）**：包含拍照（Photo）与录像（Video）的独立配置，支持一键直达取景器。
    2. **🔬 HAL Combo Explorer（专家多流）**：深入 HAL Mandatory 组合、自定义流尺寸/消费者/使用场景配置及 Combo Sweep 扫描。
    3. **🔭 Physical Multi-Camera（物理多摄）**：直接启动现有的 `PhysicalMultiCameraActivity`，查看子传感器物理取景与 EXIF。
    4. **⚡ Reliability & Stress Lab（压力实验室）**：集中管理切摄压测、VTS 会话重构压测及连拍自动化测试。

#### 模块二：Camera Studio（拍照与录像配置分离）
将标准相机配置从底层多流逻辑中解耦，为普通测试员提供符合直觉的相机参数面板：
- **Tab 1: 拍照模式（Photo Studio）**：
  - **相机选择**：Camera ID（前摄/后摄）。
  - **预览流配置**：支持按画幅比例选择预览尺寸（4:3 比如 1920×1440、16:9 比如 1920×1080）。
  - **拍照格式**：JPEG / RAW_SENSOR / JPEG_R (Ultra HDR)。
  - **抓拍分辨率**：传感器支持的最高分辨率列表。
  - **闪光灯**：开关（自动/常开/关闭）。
  - **启动动作**：点击「启动拍照」，携带 `target_mode = PHOTO`，进入相机直接呈现拍照界面。
- **Tab 2: 录像模式（Video Studio）**：
  - **录制分辨率**：严格结合 `EncoderSupport` 过滤出的编码器支持尺寸（4K UHD 3840×2160、1080P FHD 1920×1080、720P HD 1280×720）。
  - **录制帧率**：30 fps / 60 fps（与相机支持的 Target FPS 联动校验）。
  - **防抖配置**：关闭 / 标准 EIS / 预览防抖（Preview Stabilization）。
  - **HDR 规格**：SDR / 10-bit HLG / HDR10 / 杜比视界。
  - **录像快照流（Video Snapshot）**：可选是否在录制时开启静态快照支持。
  - **启动动作**：点击「启动录像」，携带 `target_mode = VIDEO`，进入相机直接以录像就绪状态启动，无需二次点击切换！

#### 模块三：运行时协议与启动直达支持 (`LaunchOverrideManager` & `MainActivity`)
- **Intent 参数扩充**：
  - 新增 `target_mode`（int: `0 = PHOTO`, `1 = VIDEO`）。
  - 当 `target_mode == 1` 时：
    - `MainActivity` 在 `onCreate` / `initEngine` 时直接将 `currentMode` 初始化为 `CameraMode.VIDEO`；
    - 初始化快门按钮为录像样式（红色内圈）；
    - 若配置了录像尺寸，直接构建含录像流的 Session；
    - 结合我们此前完成的 `RepeatingStreamPolicy`，进入预览时只向预览流请求帧，点击快门瞬间开始录像并请求录像流，完全无黑屏切换。

#### 模块四：压力测试实验室 (`StressLabActivity`)
- 将原有的 Card 3（VTS 压测）、Card 4（切摄压测）、Card 5（连拍测试）从首页剥离，放入统一的 `StressLabActivity`。
- 测试运行状态拥有独立的生命周期控制，后台运行、暂停、恢复、日志导出互不干扰，彻底避免首页误触。

---

## 4. 落地实施路线图（分步计划）

### 阶段 1：数据模型与启动协议支持
1. 在 `LaunchOverrideManager` 中增加 `targetMode: CameraMode` 解析（支持 intent 传递 `target_mode` 或 `mode`）。
2. 在 `MainActivity` 中支持以指定的 `targetMode` 启动，在初次打开相机时即以目标模式构建对应界面与流配置，避免启动后再次触发 `switchMode`。

### 阶段 2：创建独立 CameraStudio 模式配置界面
1. 设计 `CameraStudioActivity`（或在 Studio 中提供清晰的 Photo / Video 独立面板）。
2. 拍照配置：只暴露预览比例、抓拍格式与静态照片尺寸。
3. 录像配置：只暴露编码器校验过的视频尺寸、录制帧率、防抖模式与 HDR 选项。
4. 点击各自的启动按钮，以对应 `targetMode` 启动 `MainActivity`。

### 阶段 3：压力测试与专家工具解耦
1. 将切摄压测、VTS 压测、连拍测试逻辑整合到 `StressLabActivity`。
2. 保留原 Card 6 为 `ComboSweepActivity` 或并入专家多流工具。

### 阶段 4：首页 Test Hub 导航化
1. 彻底精简 `SelectorActivity` 布局，重构为 4 大核心入口导航卡片：
   - 📷 Camera Studio
   - 🔬 HAL Combo Explorer
   - 🔭 Physical Multi-Cam
   - ⚡ Stress Lab
2. 验证所有入口跳转与历史选择记忆功能（`SelectionPrefs`）。

### 阶段 5：验证与回归
1. 运行所有现有单元测试（`testDebugUnitTest`），确保无回归。
2. 编译调试 APK（`assembleDebug`）。
3. 校验 `run_feature_combo.sh` 等现有外部自动化脚本仍然完全兼容。
