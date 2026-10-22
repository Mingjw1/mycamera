# MyCamera

[English](README.en.md)

#### 介绍

基于 Camera2 API 的自用相机 App，定位是 **Camera HAL / Framework / Vendor 的调试验证工具**，不依赖系统相机。
可以按 ITS/VTS 的方式组合任意输出流（格式、分辨率、consumer、stream use case、10-bit HDR），
配合 FPS、防抖、动态范围等参数打开 session，用来验证 HAL 对各种 feature combination 的支持情况，
同时具备拍照、录像、变焦、多摄切换等完整相机链路。

主要功能：

- **Feature combo 选择器**（启动页 `SelectorActivity`）：按相机枚举可用组合，查询 session 支持结论，记住每个相机上次的选择
- **多流 session**：PRIVATE / JPEG / JPEG_R / YUV / RAW / P010，consumer 可选 TextureView / SurfaceView / MediaRecorder / MediaCodec / ImageReader
- **HDR 录像**：HLG10 / HDR10 / Dolby Vision 动态范围，录像编码器跟随相机流的 profile 自动选择（HEVC Main10 / Dolby Vision 等），HDR 预览时窗口切到 HDR color mode
- **变焦**：基于 `CONTROL_ZOOM_RATIO_RANGE`，打开相机默认 1x
- **拍照 / 录像**：按传感器方向写入 JPEG 方向和录像 orientation hint；图库按钮显示真实缩略图
- **旧版流程**（`LegacySelectorActivity`）：预设的 stream combo 及压力测试入口

#### 软件架构

```
app/src/main/java/com/mingjw/camera/
├── SelectorActivity.kt          # 启动页：feature combo 选择器
├── LegacySelectorActivity.kt    # 旧版预设流程
├── MainActivity.kt              # 预览 / 拍照 / 录像界面
├── algo/AlgorithmAdapter.kt     # 三方算法接入点
└── core/
    ├── CameraEngine.kt          # CameraDevice / CaptureSession 管理
    ├── StreamConfigurator.kt    # 按 combo 创建 surface 并开 session
    ├── VideoRecorderController.kt
    ├── ZoomController.kt / MetadataProcessor.kt / MediaRepository.kt ...
    └── combo/                   # combo 解析、支持性查询、OutputConfiguration、编码器策略等
```

其他目录与脚本：

| 路径 | 说明 |
| --- | --- |
| `MyCamera_PRD.md` | 设计文档 |
| `run_feature_combo.sh` | 通过 adb intent 直接以某个 combo 启动 |
| `stress_test_*.sh/.bat`、`test_camera_switch.*`、`vts_rapid_session_stress.*` | 开关相机 / 切换 session 压力测试 |
| `vts_stream_tester.py` | 读取设备 stream configuration，批量跑流组合 |
| `tools/gen_dv_preview_cube.py` | 根据设备 `dolby_vision.cfg` 生成 HLG→PQ 预览 3D LUT |

#### 安装教程

环境要求：Android Studio、JDK 21（已配置的 Gradle daemon JVM）、Android SDK Platform 36 和 SDK Build Tools 35.0.0。使用项目自带的 Gradle 8.11.1 wrapper 和 Android Gradle Plugin 8.10.1。`compileSdk` / `minSdk` / `targetSdk` 均为 **36**（Android 16 及以上设备），Java/Kotlin 字节码目标保持为 JVM 11。

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```


#### 使用说明

1. 从桌面打开 MyCamera，在选择器里选择相机、流组合、FPS、防抖和 HDR profile，点击应用进入预览
2. 也可以用 adb 直接按 combo 启动（ITS 风格）：

   ```bash
   # ./run_feature_combo.sh [camera_id] [combo_spec] [fps_min] [fps_max] [eis_mode] [hdr_profile]
   ./run_feature_combo.sh 0 "priv:1920x1080@texture+priv:1920x1080@recorder+jpeg:4096x3072@reader" 30 30 0 1
   ```

   `combo_spec` 语法：`<fmt>:<w>x<h>[@consumer][#uc=N][!hlg10]`，多个流用 `+` 连接。
   - fmt：`priv | jpeg | jpeg_r | yuv | raw | p010`
   - consumer：`texture | view | recorder | codec | reader`
   - eis_mode：`0=OFF 1=ON 2=PREVIEW_STABILIZATION`；hdr_profile：`1=STANDARD 2=HLG10`（其余取 `DynamicRangeProfiles` 常量值）

3. 查看日志：

   ```bash
   adb logcat -s LaunchOverrideManager CameraEngine StreamConfigurator SessionSupportQuery
   ```

4. 运行单元测试：`./gradlew testDebugUnitTest`

#### 许可证

[GPL-2.0](LICENSE)
