# 【工程实现任务】厂商辅摄 (AUX Camera) Root 白名单安全注入与长度防护实现

## ⚠️ 执行指令（给 主力工程实现者）
- **目标仓库**：当前 Android 项目 `D:\mingjw1\my-camera`。
- **任务性质**：**立即执行的工程实现任务**。
- **详细设计文档**：请参考同目录下的设计规范：`docs/superpowers/specs/2026-12-25-aux-camera-root-whitelist-and-multicam.md`。

---

## 一、 任务目标与需求分解

### Task 1: 实现安全长度守护与 Root 注入核心类 (`AuxCameraManager.kt`)
- [ ] 在 `app/src/main/java/com/mingjw/camera/core/physical/AuxCameraManager.kt` 中实现：
  - 属性名常量：`vendor.camera.aux.packagelist`、`persist.vendor.camera.aux.packagelist`、`camera.aux.packagelist`；
  - `MAX_PROP_LENGTH = 91`（严格遵守 Android 底层 `PROPERTY_VALUE_MAX 92 - 1` 限制）；
  - `computeSafePropValue(currentValue: String, myPkg: String): String`：
    - 若已有则直接返回；
    - 优先直接追加（若 `<= 91`）；
    - 若超长，智能精简只保留系统关键原厂相机（如包含 `android.camera`、`snapcam`）；
    - 若仍超长，兜底采用 `com.android.camera,com.mingjw.camera`（37 字符极简安全模式）；
  - `isAppInAuxList(context: Context): Boolean`：检测当前包名是否已在系统中；
  - `grantAuxWithRoot(context: Context): Result<String>`：
    - 执行前自动备份原始 prop 值至应用私有文件 `aux_prop_backup.txt`；
    - 通过 `su` 执行针对各属性的 `setprop` 写入计算出的安全值；
    - 执行 `pkill -f cameraserver || killall cameraserver` 重启媒体服务使白名单立刻生效；
  - `restoreOriginalAux(context: Context): Result<String>`：从备份恢复出厂值并重启 `cameraserver`。

### Task 2: 编写单元测试 (`AuxCameraManagerTest.kt`)
- [ ] 在 `app/src/test/java/com/mingjw/camera/core/physical/AuxCameraManagerTest.kt` 中：
  - 测试已有包名时幂等不重复追加；
  - 测试短列表安全追加且总长 `<= 91`；
  - 测试超长列表（模拟 80 字符的冗余三方包名）触发智能精简后总长 `<= 91` 且包含原厂相机与当前包名；
  - 测试极端超长（>91 字符）自动兜底极简模式（37 字符）且 `<= 91`；
  - 无论任何输入组合，断言 `result.length <= 91` 恒成立。

### Task 3: 界面交互集成（一键 Root 注入与状态指示）
- [ ] 在 `SelectorActivity` 顶部增加 AUX 状态横幅：
  - 若已处于白名单或全量摄已公开，显示绿色提示（如 `✅ AUX 辅摄已公开 · 可访问全部物理摄`）；
  - 若检测到物理摄存在但未在列表公开，显示黄色/橙色横幅 `⚠️ 辅摄未公开 (点击一键 Root 解锁)`；
  - 点击弹出 Dialog，显示安全计算出的包名列表，点击确认后调用 `AuxCameraManager.grantAuxWithRoot(this)`，成功后提示并自动刷新列表。
- [ ] 在 `PhysicalMultiCameraActivity` 顶部同样提供 AUX 状态查看与一键解锁按钮。

### Task 4: 提供开箱即用的 PC 端脚本
- [ ] 根目录下编写 `enable_aux_cameras.sh` 和 `enable_aux_cameras.bat`：
  - 脚本执行 `adb shell "su 0 sh -c '...'"`，同样内置 `<= 91` 字符安全判定与 `cameraserver` 重启。

### Task 5: 验证
- [ ] 运行 `.\gradlew.bat testDebugUnitTest` 确保 100% 通过；
- [ ] 运行 `.\gradlew.bat assembleDebug` 确保成功构建 Debug APK。
