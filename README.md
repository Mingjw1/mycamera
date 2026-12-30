# MyCamera

[English](README.en.md)

#### 介绍

基于 Camera2 API 的专业相机调试与验证工具 App，定位是 **Camera HAL / Framework / Vendor 链路的深入分析与验证工具**，不依赖系统相机。
可以按 ITS/VTS 规范组合任意输出流（格式、分辨率、Consumer、Stream Use Case、10-bit HDR），配合 FPS、防抖、动态范围等参数打开 Capture Session，用于快速验证 HAL 与底层驱动对各类 feature combination 的支持度。

同时具备日常拍照、HDR 录像、变焦、物理多摄探测与双摄并发等完整链路。

#### 主要功能

- **Feature Combo 选择器**（`SelectorActivity`）：按相机枚举底层可用流组合，实时查询 Camera2 Session 支持状态，自动记忆每个摄像头的配置。
- **Camera Studio 专业工作台**（`CameraStudioActivity`）：支持手动 3A（AE/AF/AWB）、RAW 格式捕获协调、高帧率视频流与实时测光。
- **双摄并发模式**（`DualCameraActivity`）：
  - 支持多路摄像头同时打开并实时预览（分屏 Split 与画中画 PiP 模式）。
  - 支持双摄视口零重启无缝切换（Exchange Viewport）。
  - 支持一键拍摄双摄画中画/分屏合成照片。
- **物理多摄像头检测器**（`PhysicalMultiCameraActivity`）：枚举所有逻辑与底层隐藏物理镜头（Logical & Physical Cameras），集成辅助摄像头（AUX）白名单管理与权限检测。
- **稳定性与压力实验室**（`StressLabActivity`）：内置 Session 快速切换压测、Flush In-flight 压测，支持在设备端直接执行并生成离线 HTML 诊断报告。
- **多流 Session 组合**：支持 PRIVATE / JPEG / JPEG_R (Ultra HDR) / YUV / RAW / P010，Consumer 支持 TextureView / SurfaceView / MediaRecorder / MediaCodec / ImageReader。
- **HDR 录像与色彩管理**：支持 HLG10 / HDR10 / Dolby Vision，录像编码器根据流配置动态匹配（HEVC Main10 等），预览自动开启 HDR Color Mode。

#### 软件架构

```
app/src/main/java/com/mingjw/camera/
├── SelectorActivity.kt              # 启动页：Feature Combo 选择器
├── CameraStudioActivity.kt          # 专业调试工作台：手动 3A、RAW 捕获
├── DualCameraActivity.kt            # 双摄并发：画中画、分屏、视口切换
├── PhysicalMultiCameraActivity.kt   # 物理多摄检测器与 AUX 白名单
├── StressLabActivity.kt             # 稳定性与压力测试实验室
├── MainActivity.kt                  # 基础预览 / 拍照 / 录像界面
├── algo/AlgorithmAdapter.kt         # 算法扩展接入点
└── core/
    ├── CameraEngine.kt              # CameraDevice / CaptureSession 核心管线
    ├── StreamConfigurator.kt        # 动态 Surface 创建与 Session 构建
    ├── concurrent/                  # 双摄并发控制器与图像合成器
    ├── physical/                    # 物理摄像头发现与 AUX 管理
    ├── stress/                      # 压力测试执行器与测试报告生成器
    └── combo/                       # Combo 解析、支持性查询、编码策略
```

#### 构建与安装

环境要求：
- JDK 21（项目内置 Gradle Daemon JVM）
- Android SDK Platform 35，Build Tools 35.0.0
- `minSdk = 26`（Android 8.0 及以上设备），`targetSdk = 35`，`compileSdk = 35`

**1. 本地编译 Debug 包**：
```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

**2. 本地编译 Release 签名包**：
```bash
# 设置签名环境变量后构建
export KEYSTORE_PATH="/path/to/your/release.jks"
export KEYSTORE_PASSWORD="your_password"
export KEY_ALIAS="your_alias"
export KEY_PASSWORD="your_password"

./gradlew assembleRelease
```

**3. Gitee Go 自动化 CI 构建**：
本项目已集成 Gitee Go 持续集成（`.workflow/`），代码推送到 `master` 分支时将自动执行单元测试并打出 Release 安装包，可在 Gitee 的「流水线」制品中直接下载。

#### 单元测试

```bash
./gradlew testReleaseUnitTest
```

#### 许可证

[GPL-2.0](LICENSE)
