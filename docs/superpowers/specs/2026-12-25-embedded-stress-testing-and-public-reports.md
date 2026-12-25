# 内嵌式相机稳定性测试套件与公共目录测试报告设计规范

## 1. 需求背景与核心目标

当前 `MyCamera` 拥有大量的 PC 端自动化测试脚本（如 `test_camera_switch.sh`、`stress_test_camera.sh`、`flush_stress_test.sh`、`test_all_cameras_capture.py` 等）。这些脚本严重依赖电脑端 ADB 环境，测试人员无法在脱机环境（如工厂产线、路测外场、日常巡检）中便捷使用。

**核心目标**：
1. **脱机便携化**：将外部测试脚本能力原生内嵌到 APK 中，在 `StressLabActivity`（压力测试实验室）内提供可视化、参数可调的独立测试项卡片。
2. **测试报告公共目录落盘**：测试执行完成后，自动在手机公共目录（`/sdcard/Documents/MyCamera_Reports/`）中持久化生成结构化与可视化的测试报告产物（`report.json`、`report.html`、`summary.txt` 以及失败时的 logcat 摘录）。
3. **即时查看与分享**：手机自带的“文件管理”App 可直接查看；测试结束后支持一键调用系统分享（Share Sheet）导出报告包。
4. **运行稳定性保障**：压测过程中启用 `WakeLock` 与常驻状态提示，防止手机休眠导致测试中断。

---

## 2. 存储选型与报告产物规范

### 2.1 存储目录规范
* **根目录**：`Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)/MyCamera_Reports/`
  对应绝对路径通常为：`/sdcard/Documents/MyCamera_Reports/`。
* **目录结构**：每轮测试执行生成一个带时间戳与用例名的专属子目录：
  ```
  /sdcard/Documents/MyCamera_Reports/
  └── 20261225_173000_SwitchStress/
      ├── report.json         # 结构化数据（机型、配置、每轮耗时、统计指标）
      ├── report.html         # 响应式可视化报告（支持离线在手机浏览器中打开）
      ├── summary.txt         # 纯文本摘要
      └── failure_logcat.txt  # 失败轮次自动捕获的上下文 logcat
  ```

### 2.2 报告格式规范
* **`report.json` 结构**：
  ```json
  {
    "testName": "CameraSwitchStress",
    "timestamp": "2026-12-25 17:30:00",
    "deviceModel": "Lenovo ThinkPhone",
    "osVersion": "Android 15 (API 35)",
    "config": {
      "cameraA": "5",
      "cameraB": "6",
      "cycles": 100,
      "delayMs": 500,
      "syncSwitch": true
    },
    "summary": {
      "totalCycles": 100,
      "passed": 98,
      "failed": 2,
      "successRate": "98.0%",
      "avgOpenElapsedMs": 234.5,
      "maxOpenElapsedMs": 412
    },
    "failures": [
      {
        "cycle": 42,
        "cameraId": "6",
        "error": "CameraDevice.StateCallback.onError: ERROR_CAMERA_DEVICE (4)"
      }
    ]
  }
  ```

* **`report.html` 特性**：
  - 单文件自包含（Vanilla CSS + 内联 SVG 图标），无需联网；
  - 顶部指标看板（总轮次、成功率、平均耗时、红绿状态 Badge）；
  - 失败异常卡片展示与折叠展开；
  - 耗时趋势柱状图或时间线。

---

## 3. 架构模块设计

```
┌─────────────────────────────────────────────────────────────┐
│                 StressLabActivity (压测仪表盘)              │
│  ├── 卡片 1: 🔄 Camera Switch Stress (切摄压测)             │
│  ├── 卡片 2: ⚡ VTS Rapid Session Stress (会话重构压测)      │
│  ├── 卡片 3: 🌊 HAL Flush & In-flight Stress (冲刷压测)      │
│  └── 卡片 4: 📸 All-Cameras Capture Sweep (全摄巡检)        │
└──────────────┬───────────────────────────────┬──────────────┘
               │ 启动测试 / 监听进度             │ 产物持久化
               ▼                               ▼
┌──────────────────────────────┐ ┌────────────────────────────┐
│      StressRunners           │ │    StressReportManager     │
│ - CameraSwitchStressTester   │ │ - 建立测试报告子目录       │
│ - VtsSessionStressRunner     │ │ - 收集指标生成 JSON / HTML │
│ - FlushStressRunner          │ │ - 导出 Logcat 诊断信息     │
│ - AllCamerasSweepRunner      │ │ - 触发系统分享 Intent      │
└──────────────────────────────┘ └────────────────────────────┘
```

### 3.1 核心组件职责

#### 1. `StressReportManager.kt`
- **初始化与会话管理**：
  - `startReport(testName: String, configSummary: Map<String, Any>): ReportSession`
- **过程指标收集**：
  - `recordCycle(cycle: Int, cameraId: String, elapsedMs: Long, isSuccess: Boolean, errorMsg: String? = null)`
- **报告终结与落盘**：
  - `finishReport(session: ReportSession): ReportResult`
  - 自动输出 `report.json`、`report.html`、`summary.txt`；
  - 如有失败，通过 `Runtime.getRuntime().exec("logcat -d -t 1500")` 自动截取当前进程与 HAL 相关的 logcat 写入 `failure_logcat.txt`；
- **系统分享与展示**：
  - `shareReport(context: Context, result: ReportResult)`：调用系统 Share Intent，将报告目录打包或分享 HTML 文件。

#### 2. `StressLabActivity.kt` 交互增强
- **WakeLock 保活**：测试开始时申请 `PowerManager.PARTIAL_WAKE_LOCK`，防止休眠断流，测试结束或页面退出自动释放；
- **进度实时上屏**：ProgressBar + 实时轮次、耗时、成功率文本刷新；
- **测试完成动作条**：
  - 成功或失败后，动态弹出「📄 浏览报告」与「📤 一键分享报告」按钮；
  - Toast 明确提示生成的完整文件路径。

#### 3. 四大压测条目内嵌规范
1. **Camera Switch Stress**：
   - 对应原 `test_camera_switch.sh` 与 `stress_test_camera.sh`；
   - 支持单摄反复开关，或双摄交替切换（支持 Camera A & B 选择）；
   - 参数：切换延迟（200ms ~ 2000ms）、总轮数、同步/异步切摄。
2. **VTS Rapid Session Stress**：
   - 对应原 `vts_rapid_session_stress.sh`；
   - 在同一个 CameraDevice 实例上高频创建/销毁 Session，覆盖各种流格式（Priv, JPEG, YUV, RAW）；
   - 参数：重构轮数、格式 override。
3. **HAL Flush & In-flight Stress**：
   - 对应原 `flush_stress_test.sh`；
   - 界面提供 TC1（Abort+Repeating）、TC2（EV 序列+慢速冲刷）、TC3（EV 序列+快速 Abort）、TC4（在途抓拍 Abort）预设模板；
   - 直接驱动 `FlushStressRunner`。
4. **All-Cameras & Multi-Format Capture Sweep**：
   - 对应原 `test_all_cameras_capture.py`；
   - 自动枚举当前设备所有可用的物理/逻辑 Camera ID；
   - 针对每个 Camera，遍历 JPEG、RAW_SENSOR、UltraHDR (JPEG_R) 格式，触发拍照并验证文件落地与基础完整性（非 0 字节、头校验）；
   - 输出完整的全摄兼容性矩阵报告。
