# 厂商辅摄 (AUX Camera) Root 白名单安全注入与长度防护规范

## 1. 痛点与深度背景

### 1.1 平台厂商对物理摄的屏蔽机制
在 Qualcomm（高通）和 MTK（联发科）等主流平台中，Camera HAL 默认对第三方三方应用隐藏了额外的物理摄像头（例如超广角、长焦、微距等对应的大于 1 的 Camera ID）。第三方应用调用 `cameraManager.cameraIdList` 往往只能看到 `0`（后摄主摄）和 `1`（前摄单摄）。
若要使底层 HAL 暴露所有独立的物理 Camera ID（如 `2, 3, 4`），必须将当前 App 的包名（`com.mingjw.camera`）加入到系统属性白名单中：
* `vendor.camera.aux.packagelist`
* `persist.vendor.camera.aux.packagelist`
* `camera.aux.packagelist`

### 1.2 致命隐患：系统属性 `PROPERTY_VALUE_MAX = 92` 限制
在 Android 系统底层属性服务（`property_service`）与 `<cutils/properties.h>` 中硬编码：
```c
#define PROPERTY_VALUE_MAX 92
```
* **实际最大可用长度仅为 91 个 ASCII 字符**（最后 1 字节必须为 `\0` 终止符）。
* **灾难后果**：若各厂商或三方工具已经写入了多个系统相机包名（如 `org.codeaurora.snapcam,com.android.camera,com.qualcomm.qti.qmmi,com.google.android.GoogleCamera`），盲目在末尾累加 `,com.mingjw.camera` 会直接触发溢出，导致：
  1. `setprop` 静默失败或拒绝写入；
  2. 属性在 HAL 读取时被阶段性截断（包名被截断为 `com.mingjw.cam` 导致无法匹配）；
  3. 部分老旧 HAL 在解析被截断的逗号时出现越界内存访问，引发 `cameraserver` 发生 SIGSEGV 崩溃并循环死锁。

---

## 2. 安全解决方案与技术架构

### 2.1 智能精简策略 (Smart Pruning & Length Guard)
在计算将要写入的属性值时，执行严格的**三级长度保护算法**，确保生成的目标字符串长度绝对 `<= 91`：
1. **去重检查**：若现有列表中已包含 `com.mingjw.camera`，则保持原样，无需写入。
2. **安全追加**：若现有列表 + `,com.mingjw.camera` 的总长度 `<= 91`，则安全执行追加。
3. **超长时智能精简**：
   若直接追加会超过 91 字符，则过滤现有列表，仅保留关键的原厂相机包名（如包名包含 `android.camera` 或 `snapcam` 的系统应用），移除其他不相关的三方包名，腾出空间后再追加 `com.mingjw.camera`。
4. **极限兜底模式**：
   若精简后依然超过 91 字符，直接采取安全替换模式：
   `com.android.camera,com.mingjw.camera`（总长仅 37 字符，留有极高安全裕度）。

### 2.2 自动备份与一键恢复机制 (Backup & Restore)
- 首次执行 Root 提权注入前，将系统原始的 property 值持久化备份到应用私有目录（`aux_prop_backup.txt`）；
- 提供 `restoreOriginalAuxList()` 方法与 UI 按钮，允许测试人员随时一键恢复出厂属性，避免永久污染系统设置。

### 2.3 重启 `cameraserver` 立即生效机制
- 多数厂商平台的 CameraProvider 和 CameraServer 只在启动时读取一次 `vendor.camera.aux.packagelist`；
- 执行 `setprop` 后，通过 root 权限执行 `pkill -f cameraserver || killall cameraserver`；
- Android 系统 `init` 会在 100ms 内自动重新拉起 `cameraserver` 并重新加载已更新的白名单；
- 应用刷新 `cameraManager.cameraIdList`，即可直接获取到包括物理辅摄在内的全量 Camera ID，无需整机重启！

---

## 3. 核心模块与文件规范

### 3.1 `AuxCameraManager.kt`
* 路径：`app/src/main/java/com/mingjw/camera/core/physical/AuxCameraManager.kt`
* 核心 API：
  * `isAppInAuxList(context: Context): Boolean`：检测当前包名是否已生效；
  * `computeSafePropValue(currentValue: String, myPkg: String): String`：纯逻辑核心算法，保证 `<= 91` 字符（配有详尽单元测试）；
  * `grantAuxWithRoot(context: Context): Result<String>`：App 内直接申请 `su` 权限，计算安全字符串并写入属性，随后重启 `cameraserver`；
  * `restoreOriginalAux(context: Context): Result<String>`：恢复原始备份；
  * `getProp(key: String): String`：通过 `android.os.SystemProperties` 反射或 `getprop` 命令安全读取。

### 3.2 UI 提示与一键授权入口
* **`SelectorActivity` 顶部状态栏**：
  * 若未检测到辅摄且设备上有额外物理摄被隐藏，展示高亮横幅：
    `[⚠️ 辅摄已隐藏 · 点击一键 Root 注入解锁全摄]`
  * 点击弹出确认对话框，展示计算后的安全 prop 值并执行 root 提权，成功后 Toast 提示并自动刷新列表。
* **`PhysicalMultiCameraActivity`**：
  * 顶部增加 AUX 状态指示器与一键提权按钮。

### 3.3 PC 端独立脚本
* `enable_aux_cameras.sh`
* `enable_aux_cameras.bat`
* 脚本内部同样集成 `<= 91` 字符长度校验与精简算法，插上手机双击即可完成配置。
