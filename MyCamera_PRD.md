# Android 自研 Camera App 设计文档

## 1. 项目背景

- 使用独立 APK 作为 Camera HAL / Framework / Vendor 的调试验证工具
- 不依赖系统相机
- 面向 Camera HAL 开发工程师使用
- 本地具备 vendor 与 framework 源码

## 2. 项目目标

- 基于 Camera2 API，实现完整相机功能链路
- 支持多摄（Wide / Ultra / Tele / Logical Camera）
- 支持变焦（数字 + 多摄光学）
- 支持分辨率选择（HD / FHD / UHD / 动态）
- 支持自研三方算法集成（预览 / 拍照 / 录像）
- 方便验证 vendor tag、request、metadata 行为
``
## 3. 整体架构

UI Layer
- Preview 显示
- Shutter / Zoom / Resolution UI

Camera App Framework
- CameraManager
- CameraDevice / CameraCaptureSession
- CaptureRequest Builder

Algorithm Adapter 层
- Preview Algorithm
- Capture Algorithm
- Video Algorithm
- JNI / NDK 接口

Camera Interface
- Camera2 API
- ImageReader / Surface
- MediaCodec

底层
- Camera Framework
- Camera HAL
- ISP / Sensor
``
## 4. 多摄与变焦设计

### 4.1 Camera 枚举
- 通过 CameraManager 获取所有 cameraId
- 区分：
  - Physical Camera
  - Logical Multi Camera
- 使用 CameraCharacteristics 判断能力

### 4.2 数字变焦
- 使用 SCALER_CROP_REGION
- 基于 SENSOR_INFO_ACTIVE_ARRAY_SIZE 计算裁剪区域

### 4.3 多摄 / 光学变焦
- 使用 Logical Camera 打开 session
- 设置 physical camera request
- 通过 vendor tag 控制 ISP / HAL 切换
## 5. 分辨率与 Stream 设计

### 5.1 分辨率档位
- HD: 1280x720
- FHD: 1920x1080
- UHD: 3840x2160
- Custom: 从 HAL 动态查询

### 5.2 Stream Output
- Preview: SurfaceView / TextureView
- Capture: ImageReader (JPEG / YUV)
- Video: MediaRecorder / MediaCodec Surface
``
## 6. 自研算法接入设计

### 6.1 接入位置
- Preview Pipeline
- Still Capture Pipeline
- Video Pipeline

### 6.2 数据流
Camera HAL
 → ImageReader (YUV)
 → JNI / NDK Adapter
 → Algorithm Processing
 → Surface / Encoder / JPEG

### 6.3 技术建议
- 使用 AImage / AHardwareBuffer
- 避免多余 memcpy
- buffer 生命周期由 App 控制
``
## 7. 拍照流程

1. UI Shutter
2. AF / AE / AWB Lock
3. Algorithm Pre-process
4. CaptureRequest (Still)
5. ImageReader Callback
6. Algorithm Post-process
7. 保存 JPEG

## 8. 录像流程

- MediaCodec H264 / H265
- 1080p / 4K
- 算法插入 Encoder 前或 Raw Stream 后

## 9. Debug 与验证

- adb logcat (CameraService / HAL)
- dumpsys media.camera
- atrace camera gfx
- vendor tag 设置与回读
- 验证 request / result metadata