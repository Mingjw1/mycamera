# 架构设计方案：双摄双景严格 Open-Open-Config-Config 两阶段并发流水线

## 1. 目标与背景
在 Android Camera2 架构与主流移动端芯片平台（高通 Spectra ISP、联发科 Imagiq ISP）中，多摄硬件资源（物理 ISP 处理引擎、MIPI 数据通道、硬件时钟与内存带宽）是共享有限资源。
为保证双景录像/双摄并发（Concurrent Camera Streaming）能够正确走进芯片平台的底层兼容模式（触发 HAL 的双摄分流 Profile），应用层必须严格遵循 **Open-Open -> Config-Config** 两阶段状态门限协议：
1. **Open-Open 阶段**：必须先同时发出 `openCamera(Primary)` 与 `openCamera(Secondary)`，等待两路底层硬件均返回 `onOpened`；
2. **Config-Config 阶段**：在两路 CameraDevice 均处于打开状态的前提下，才允许向底层 HAL 提交各自的流配置 `createCaptureSession`。
绝对禁止单路走完 `open -> config` 后再去打开第二路（否则第一路会独占全部 ISP 资源导致第二路触发 `ERROR_MAX_CAMERAS_IN_USE` 或 HAL SIGSEGV 崩溃）。

---

## 2. 现状问题诊断
当前 `DualCameraController.kt` 存在以下隐患：
1. **Open 与 Surface 强耦合**：`openCameraInternal` 被放置在 `bindSurfaceAndOpen` 内部，只有当对应的 `TextureView` 触发 `onSurfaceTextureAvailable` 时才去 `openCamera`。由于两个 View 的布局与渲染回调存在异步时间差，可能导致一路先发起 open，甚至时序不同步。
2. **两阶段门限不够纯粹**：应当将生命周期明确划分为解耦的阶段：
   - 阶段 A（Surface 准备）：各自分配 `previewSurface` 与 `stillReader`；
   - 阶段 B（并发 Open）：控制器统一并发发起两路 `openCamera`；
   - 阶段 C（并发 Open 屏障 Barrier）：收集两路 `onOpened`；
   - 阶段 D（并发 Config）：两路均 Open 且 Surface 均就绪后，同时向 HAL 提交 `createCaptureSession`。

---

## 3. 详细设计与重构规范

### 3.1 状态机设计
定义内部生命周期状态：
```kotlin
enum class ConcurrentState {
    IDLE,
    OPENING_BOTH,         // 已经向系统发出双路 openCamera
    BOTH_DEVICES_OPENED,  // 两路均已回调 onOpened
    CONFIGURING_SESSIONS, // 两路均已提交 createCaptureSession
    PREVIEWING,           // 至少一路或两路正在 setRepeatingRequest
    CLOSED
}
```

### 3.2 管道职责分离与时序重构

#### (1) `CameraStreamPipeline`（单路管道）
- 职责：
  - 管理单个相机的参数探测（`CameraCharacteristics`）、分辨率选择（`choosePreviewSize`, `chooseStillSize`）；
  - 创建并持有 `stillReader`（JPEG ImageReader）；
  - 绑定 `SurfaceTexture` 并创建 `previewSurface`；
  - 提供 `openCamera(cameraManager: CameraManager)`：由控制器在统一时机调用；
  - 提供 `configureSession()`：由控制器在双路 Open 屏障解除且 Surface 就绪后调用；
  - 提供 `startPreview(session: CameraCaptureSession)`：配置成功后启动 `setRepeatingRequest`。

#### (2) `DualCameraController`（并发时序协调器）
- 协调流程：
  1. `start()` 时：
     - 分别调用 `primaryPipeline.attach()` 与 `secondaryPipeline.attach()`；
     - 同时并发调用 `primaryPipeline.openCamera()` 与 `secondaryPipeline.openCamera()`；
  2. `onDeviceOpened(pipeline: CameraStreamPipeline)`：
     - 在 `synchronized(this)` 临界区内记录 `openedRoles.add(pipeline.role)`；
     - **状态门限判定**：
       ```kotlin
       if (openedRoles.size >= 2) {
           Log.i(TAG, "Barrier passed: Both cameras are OPEN. Entering Config-Config phase.")
           checkAndTriggerSessions()
       }
       ```
  3. `checkAndTriggerSessions()`：
     - 检查 `openedRoles.size == 2` 且两路 Surface 均已就绪（`primaryPipeline.isSurfaceReady && secondaryPipeline.isSurfaceReady`）；
     - 若满足，向两路 Handler 同时分发 `configureSession()`；
     - 若某一路 Surface 尚未 ready（通常极少发生），则在 `onSurfaceAvailable` 时再次调用 `checkAndTriggerSessions()`，确保决不提前单边发起 Session 配置。

---

## 4. 异常处理与资源回收
1. **单路 Open 失败（`onError` / `MAX_CAMERAS_IN_USE`）**：
   - 立即记录失败角色；
   - 放弃进入 Config 阶段；
   - 及时通过 Handler 安全关闭已打开的另一路设备，避免产生孤儿句柄；
   - 向 UI 层回调 `onPipelineError`，并支持指数退避重试（Backoff Retry）。
2. **零黑屏视角切换兼容**：
   - 视角切换继续保持纯 UI 视口约束互换，绝对不触碰底层的 Open/Config 状态。

---

## 5. 验证标准
1. 全量单元测试 `.\gradlew.bat testDebugUnitTest` 保持 100% 通过（213+ tests）；
2. 构建 Debug APK `.\gradlew.bat assembleDebug` 成功；
3. 真机日志过滤 `DualCameraController`，必须清晰呈现：
   ```
   openCamera(Primary) & openCamera(Secondary)
   -> onDeviceOpened(Primary) (1/2)
   -> onDeviceOpened(Secondary) (2/2)
   -> Barrier passed: Both cameras are OPEN. Entering Config-Config phase.
   -> createCaptureSession(Primary) & createCaptureSession(Secondary)
   -> onConfigured(Primary) & onConfigured(Secondary)
   -> setRepeatingRequest(Primary) & setRepeatingRequest(Secondary)
   ```
