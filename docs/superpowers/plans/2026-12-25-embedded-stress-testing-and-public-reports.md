# 【工程实现任务】将压测脚本内嵌到 APK 中并在手机公共目录生成测试报告

## ⚠️ 执行指令（给 主力工程实现者）
- **目标仓库**：当前 Android 项目 `D:\mingjw1\my-camera`。
- **任务性质**：**立即执行的工程重构与特性实现任务**。不要等待、不要确认历史旧项目的其它消息，请立即在当前工作区进行代码编写、重构与测试验证。
- **详细设计文档**：请参考同目录下的设计规范：`docs/superpowers/specs/2026-12-25-embedded-stress-testing-and-public-reports.md`。

---

## 一、 任务目标与需求分解

将原本散落在 PC 端的 shell/bat/python 脚本（切摄压测、VTS 压测、Flush 冲刷压测、全摄巡检）原生内嵌到 `StressLabActivity` 中，提供独立的压测卡片，并在测试完成后将结果持久化输出到手机公共目录（`/sdcard/Documents/MyCamera_Reports/`）。

### Checklist

### Task 1: 实现公共目录报告落盘管理模块 (`StressReportManager.kt`)
- [ ] 创建 `app/src/main/java/com/mingjw/camera/core/stress/StressReportManager.kt`：
  - **存储路径**：写入公共文档目录 `Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)/MyCamera_Reports/<timestamp>_<testName>/`（若不可写或低版本兼容，回退至 `context.getExternalFilesDir("reports")`）；
  - **产物 1：`report.json`**：包含设备型号、Android 版本、测试用例名称、配置参数、总轮数、成功轮数、失败轮数、成功率、开摄/执行平均耗时与最大耗时、失败轮次详细错误；
  - **产物 2：`report.html`**：独立响应式 HTML 报告（无外网依赖，内联样式），具备红绿状态看板、关键指标卡片、轮次执行时间表与失败堆栈；
  - **产物 3：`summary.txt`**：纯文本摘要（测试结论、通过率、用时等）；
  - **产物 4：`failure_logcat.txt`**：若测试过程中记录到失败，通过 `Runtime.getRuntime().exec("logcat -d -t 1500")` 自动截取当前系统与相机相关的 logcat 日志并保存；
  - **系统分享能力**：提供辅助方法，生成分享 Intent，允许测试人员一键分享 `report.html` 或报告目录。

### Task 2: 压测执行器接入报告管理器与 WakeLock 保活
- [ ] 在 `StressLabActivity.kt` 中：
  - **WakeLock 保活**：压测开始时获取 `PowerManager.PARTIAL_WAKE_LOCK`，保持测试期间 CPU 不休眠，测试结束（无论成功、失败还是手动停止）或 `onDestroy` 时安全释放；
  - **切摄压测卡片 (Camera Switch Stress)** 接入 `StressReportManager`：
    - 循环执行切摄时，记录每一轮的开摄耗时与状态；
    - 测试完成或中止时，触发报告落盘；
    - 界面动态更新「查看报告目录」与「分享报告」按钮，并弹出 Toast 提示报告路径。
  - **新增 Flush 冲刷压测卡片 (HAL Flush & In-flight Stress)**：
    - 对应 `flush_stress_test.sh` 逻辑；
    - 预设 TC1（Abort+Repeating）、TC2（EV 序列+慢速冲刷）、TC3（EV 序列+快速 Abort）、TC4（在途抓拍 Abort）；
    - 接入已有的 `FlushStressRunner` / `FlushStressCommand`，执行并产出测试报告。
  - **VTS Rapid Session Stress 卡片** 完善与接入：
    - 统计每一轮 Session 创建/销毁耗时，测试结束产出测试报告。

### Task 3: 布局与交互优化 (`activity_stress_lab.xml`)
- [ ] 在 `activity_stress_lab.xml` 中：
  - 在卡片底部增加醒目的报告操作栏（例如：测试完成后显示绿色成功或红色警示横幅、报告文件路径展示、一键「分享报告」按钮）；
  - 补充 Flush 冲刷压测相关的 UI 控件（用例预设 Spinner、循环次数、启动/停止按钮、实时日志与状态文本）。

### Task 4: 单元测试与验证
- [ ] 编写 `StressReportManagerTest.kt`：
  - 校验 `report.json` 的 JSON 格式与字段完整性；
  - 校验 `report.html` 的生成无报错且包含关键状态文字；
  - 校验报告目录创建逻辑。
- [ ] 运行 `.\gradlew.bat testDebugUnitTest` 确保 100% 通过；
- [ ] 运行 `.\gradlew.bat assembleDebug` 确保成功构建 Debug APK。
