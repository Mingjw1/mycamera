# 【工程实现任务】前后双开 Dual Camera 并发多摄模式实现

## ⚠️ 执行指令（给 主力工程实现者）
- **目标仓库**：当前 Android 项目 `D:\mingjw1\my-camera`。
- **任务性质**：**立即执行的工程实现任务**。
- **详细设计文档**：请参考同目录下的设计规范：`docs/superpowers/specs/2026-12-29-dual-camera-concurrent-mode.md`。

---

## 一、 任务目标与需求分解

### Task 1: 并发相机发现与组合探测 (`DualCameraDiscovery.kt`)
- [ ] 在 `app/src/main/java/com/mingjw/camera/core/concurrent/DualCameraDiscovery.kt` 中实现：
  - `data class DualCameraPair(val primaryId: String, val secondaryId: String, val isOfficialConcurrent: Boolean)`；
  - `getRecommendedPairs(cameraManager: CameraManager): List<DualCameraPair>`：
    - 在 Android 11 (API 30)+ 上，读取 `cameraManager.concurrentCameraIds`；
    - 针对包含前摄（`LENS_FACING_FRONT`）与后摄（`LENS_FACING_BACK`）的组合，标记 `isOfficialConcurrent = true` 优先排列；
    - 若系统未返回并发集合，提供回退配对（挑选首个后摄与首个前摄），标记 `isOfficialConcurrent = false`；
  - 编写相关单元测试 `DualCameraDiscoveryTest.kt`。

### Task 2: 双路相机管道控制器 (`DualCameraController.kt`)
- [ ] 在 `app/src/main/java/com/mingjw/camera/core/concurrent/DualCameraController.kt` 中：
  - 封装两个独立的镜头管道 `PrimaryPipeline` 和 `SecondaryPipeline`；
  - 分别接收对应的 `TextureView`、`SurfaceTextureListener` 与后台 Handler；
  - 选取合适的平衡预览尺寸（优先 1080P 或 720P，默认 16:9 比例）；
  - 异步安全启动两个相机：
    - `cameraManager.openCamera(primaryId, ...)`
    - `cameraManager.openCamera(secondaryId, ...)`
  - 构建各自的 CaptureSession，启动 RepeatingRequest 预览；
  - 支持 `takeDualSnapshot()`：同时触发两路静态拍照，两路分别通过 `ImageReader` 接收 JPEG 图片并回调，保存到外部存储；
  - 安全生命周期管理：页面退出时按顺序销毁 Session、关闭 Device、释放 Surface 与 HandlerThread。

### Task 3: 独立前后双摄界面 (`DualCameraActivity.kt` & `activity_dual_camera.xml`)
- [ ] 创建 `app/src/main/java/com/mingjw/camera/DualCameraActivity.kt` 与布局 `app/src/main/res/layout/activity_dual_camera.xml`：
  - **界面控制栏**：
    - 模式切换按钮：`[📱 分屏] <-> [🖼️ 画中画]`；
    - 镜头对调按钮：`[🔄 互换前后视角]`；
    - 相机选择器：Primary 下拉框（默认后摄 0）与 Secondary 下拉框（默认前摄 1）；
  - **双视口渲染区**：
    - 分屏模式：上下 1:1 垂直平分双画面；
    - 画中画模式：主画面全屏铺满，副画面作为圆角悬浮窗口浮在右上角；
  - **底部拍照栏**：
    - 居中放置双摄抓拍快门按钮；
    - 拍照后显示双缩略图与 Toast 提示；
  - 捕获 `ERROR_MAX_CAMERAS_IN_USE` 等硬件并发超限异常，给出友好提示。

### Task 4: 首页导航 Hub 集成 (`SelectorActivity.kt` & `activity_selector.xml`)
- [ ] 在 `activity_selector.xml` 中增加卡片：
  - **Card 05 · Dual Camera (前后双摄)**
  - 标题：`Dual Camera (前后双摄)`
  - 描述：`Concurrent streaming of front & back cameras simultaneously. Split-screen & PiP layout, camera swapping, and synchronized dual capture.`
  - 按钮：`[👥 OPEN DUAL CAMERA]` -> 跳转 `DualCameraActivity`。
- [ ] 在 `AndroidManifest.xml` 中注册 `DualCameraActivity`。

### Task 5: 验证
- [ ] 运行 `.\gradlew.bat testDebugUnitTest` 确保 100% 通过；
- [ ] 运行 `.\gradlew.bat assembleDebug` 确保成功构建 Debug APK。
