# 前后双摄并发 (Dual Camera / Concurrent Streaming) 模式设计规范

## 1. 需求背景与核心价值

当前 `MyCamera` 已具备普通单摄（Photo/Video）、多摄底层物理探针（Physical Multi-Camera）以及全摄巡检测试能力。但在现代智能手机（如 Vlog 记录、双重视角直播、驾驶记录、前后同录/同拍）中，**前后双摄并发开启（Dual Camera / Concurrent Streaming）** 是一项极具视觉冲击力与工程价值的核心功能。

**核心目标**：
1. **真·前后双开**：同时打开后置主摄（Camera 0）与前置自拍镜头（Camera 1），在同一屏幕内实时无缝渲染双路取景画面；
2. **多形态视图呈现**：
   - **分屏模式 (Split Screen)**：上下等分展示前后摄，视野均衡；
   - **画中画模式 (Picture-in-Picture / PiP)**：全屏主画面 + 浮动圆角小窗，支持自由拖动；
   - **视角互换 (Swap)**：一键对调前后摄的窗口位置；
3. **双路同步抓拍 (Dual Still Capture)**：
   - 点击一次快门，同时触发后摄与前摄硬件抓拍，保存两张高画质照片，并在媒体库中建立关联；
4. **Android 11+ 标准并发与底层硬件兼容**：
   - 优先通过 `cameraManager.concurrentCameraIds` 查询系统官方声明的并发组合；
   - 针对未声明 GMS 并发特性但硬件 ISP 支持双摄的设备，提供 Fallback 自由配对机制；
   - 具备清晰的 ISP 资源超限熔断提示（如提示降低分辨率）。

---

## 2. 页面流转与架构拓扑

```
SelectorActivity (Test Hub 首页)
       │
       ▼ [点击卡片 5: 👥 Dual Camera]
DualCameraActivity (前后双摄并发中心)
       │
       ├── 控制面板: [📱 分屏 / 🖼️ 画中画 切换] · [🔄 前后视角互换] · [📷 镜头选择]
       │
       ├── 双路渲染视口:
       │     ├─ Viewport A (主镜头: 默认后摄 0)
       │     └─ Viewport B (副镜头: 默认前摄 1)
       │
       ├── 双摄控制器 (DualCameraController):
       │     ├─ Pipeline Primary: CameraDevice A -> CaptureSession A -> PreviewSurface A / StillReader A
       │     └─ Pipeline Secondary: CameraDevice B -> CaptureSession B -> PreviewSurface B / StillReader B
       │
       └── 动作条: [🔘 双摄同步拍照] -> 保存 Primary.jpg & Secondary.jpg -> 底部双缩略图
```

---

## 3. 详细设计要点

### 3.1 并发相机探测与配对 (`DualCameraDiscovery.kt`)
* **优先检测官方并发组合**：
  在 Android 11 (API 30)+ 上，调用 `cameraManager.concurrentCameraIds`（返回 `Set<Set<String>>`）。若包含后摄与前摄的组合（如 `{"0", "1"}`），自动标记为官方认证支持。
* **通用回退匹配 (Fallback Matcher)**：
  若系统未返回任何 concurrentId，自动从 `cameraManager.cameraIdList` 中挑选第一个 `LENS_FACING_BACK`（后摄）和第一个 `LENS_FACING_FRONT`（前摄）组成默认并发候选对，允许用户强制启动并发开摄探测。

### 3.2 双路独立相机管道 (`DualCameraPipeline`)
每个镜头封装为一个独立的管道实体：
```kotlin
class CameraStreamPipeline(
    val role: Role, // PRIMARY / SECONDARY
    val cameraId: String,
    val textureView: AutoFitTextureView,
    val isFacingFront: Boolean
) {
    var cameraDevice: CameraDevice? = null
    var captureSession: CameraCaptureSession? = null
    var stillReader: ImageReader? = null
    var previewSize: Size = Size(1920, 1080)
    // 独立的生命周期管理与帧回调
}
```
* **开流尺寸自适应**：
  为了避免双摄同时开启导致 GPU / ISP 显存带宽溢出，默认选取两者均支持的 16:9 或 4:3 稳定分辨率（优先 1080P 或 720P）；
* **开摄时序保护**：
  使用独立的后台 HandlerThread 异步串行或并行打开两个镜头，避免主线程卡顿，且单个镜头失败时给出明确的“硬件并发冲突”原因。

### 3.3 分屏与画中画 UI 架构 (`activity_dual_camera.xml`)
* **根布局**：采用 `ConstraintLayout` 或自适应 `FrameLayout`；
* **分屏模式 (Split Mode)**：
  - 两个视口使用 `LinearLayout` 垂直平分（`layout_weight="1"`），中间带有精致的分割线；
* **画中画模式 (PiP Mode)**：
  - 主视口铺满屏幕（`match_parent`）；
  - 副视口作为顶层 `CardView`（140dp × 200dp，带圆角和白色半透明描边），默认贴在右上角，点击小窗可触发前后视角对调（Swap）。

### 3.4 双摄同步拍照与相册保存
* 快门点击时，两个 Pipeline 同时构建 `TEMPLATE_STILL_CAPTURE` 并下发 `capture()`；
* 两个 `ImageReader` 分别收取图像后，通过 `MediaRepository` 存入相册：
  - `IMG_DUAL_PRIMARY_<timestamp>.jpg`
  - `IMG_DUAL_SECONDARY_<timestamp>.jpg`
* 界面展示双拍成功动画及双图片缩略图。
