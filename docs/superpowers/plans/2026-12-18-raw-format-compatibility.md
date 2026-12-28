# RAW16 格式兼容（DNG 与原始 HAL RAW）实施计划

> **给 Copilot / AI 开发者：**
> 本文档是任务拆解与执行计划，采用逐步实现和验证（`- [ ]` Checkbox）模式。请按 Task 顺序执行，每步均需通过对应的单元测试或构建验证。

---

## 一、目标与架构设计

**目标：**
在拍摄 `ImageFormat.RAW_SENSOR` (RAW16) 时，支持两种保存格式并在设置中兼容切换：
1. **DNG (Standard)**：现有的标准 Adobe DNG 格式，打包相机元数据，供普通相册与修图软件使用。
2. **RAW (HAL Original)**：直接 1:1 dump 底层 HAL 返回的内存 Buffer（包含 row stride 对齐），供 HAL/ISP 算法工程师分析。
3. **统一存储路径**：与正常 JPEG / DNG 一致，均保存到系统公共目录 `DCIM/MyCamera/`。

**技术细节：**
- 原始 RAW 文件名格式：`RAW16_${width}x${height}_stride${rowStride}_${cfa}_${timestamp}.raw`。
- 文件大小：直接保存 `image.planes[0].buffer` 全量字节，大小为 `rowStride * height`。
- Android 10+ (Q+) MediaStore 适配：使用 `MediaStore.Files.getContentUri("external")` 配合 `RELATIVE_PATH = "DCIM/MyCamera"` 保存 `.raw`，MIME 设为 `application/octet-stream`。
- 格式控制通道：
  - **UI 切换**：`QuickSettingsBottomSheet` 下拉选择并持久化至 `SelectionPrefs`。
  - **ADB 命令行**：`CaptureTestCommand` 支持 `--es raw_format raw|dng`。

  > **平台兼容说明：** Android scoped storage 下，AOSP 的 `MediaStore.Files` 对 `application/octet-stream` 只允许 `Download/` 或 `Documents/` 顶级目录，不能写入 `DCIM/`。因此 HAL RAW 文件使用 `Documents/MyCamera/`，DNG/JPEG 仍使用 `DCIM/MyCamera/`。

---

## 二、任务拆解与步骤

### Task 1: 扩展 `RawMediaSpec` 与数据模型

**涉及文件：**
- 修改：`app/src/main/java/com/mingjw/camera/core/RawMediaSpec.kt`
- 测试：`app/src/test/java/com/mingjw/camera/core/RawMediaSpecTest.kt`

**需求：**
1. 定义枚举 `RawFormat`，包含 `DNG("dng", "DNG (Standard)")` 和 `RAW("raw", "RAW (HAL Original)")`，支持 `fromCode(String?)`。
2. `RawMediaSpec` 保留现有 `MIME_TYPE` 与 `fileName` 保证兼容。
3. `RawMediaSpec` 新增：
   - `RAW_MIME_TYPE = "application/octet-stream"`
   - `rawFileName(width: Int, height: Int, rowStride: Int, cfa: String, timestamp: Long): String`
   - `getCfaName(characteristics: CameraCharacteristics?): String`，将 `SENSOR_INFO_COLOR_FILTER_ARRANGEMENT` 映射为 `RGGB` / `BGGR` / `GRBG` / `GBRG` / `BAYER`。

- [x] **Step 1: 在 `RawMediaSpecTest.kt` 中添加单元测试**
  验证 `RawFormat.fromCode`、`rawFileName` 命名格式以及默认值回退逻辑。

- [x] **Step 2: 运行测试并确认失败**
  ```powershell
  .\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.RawMediaSpecTest"
  ```

- [x] **Step 3: 实现 `RawMediaSpec.kt`**
  实现 `RawFormat` 枚举及 `rawFileName`、`getCfaName` 方法。

- [x] **Step 4: 运行测试并确认通过**
  ```powershell
  .\gradlew.bat testDebugUnitTest --tests "com.mingjw.camera.core.RawMediaSpecTest"
  ```

---

### Task 2: 偏好设置持久化与 ADB 指令支持

**涉及文件：**
- 修改：`app/src/main/java/com/mingjw/camera/core/SelectionPrefs.kt`
- 修改：`app/src/main/java/com/mingjw/camera/core/CaptureTestCommand.kt`
- 测试：`app/src/test/java/com/mingjw/camera/core/CaptureTestCommandTest.kt`（如有）

**需求：**
1. `SelectionPrefs` 中增加 `rawFormat: RawFormat` 读写属性（SharedPreferences key: `"raw_format_selection"`，默认 `RawFormat.DNG`）。
2. `ShotOptions` 中增加 `rawFormatOverride: RawFormat? = null` 字段。
3. `ShotOptions.parse` 支持读取 `--es raw_format dng|raw`。

- [x] **Step 1: 修改 `CaptureTestCommand.kt`**
  在 `ShotOptions` 中添加字段与解析逻辑。

- [x] **Step 2: 修改 `SelectionPrefs.kt`**
  添加 `rawFormat` getter/setter。

- [x] **Step 3: 运行相关单元测试确保无编译或行为破坏**
  ```powershell
  .\gradlew.bat testDebugUnitTest
  ```

---

### Task 3: 在 `MediaRepository` 中实现原始 RAW 写入与分发

**涉及文件：**
- 修改：`app/src/main/java/com/mingjw/camera/core/MediaRepository.kt`

**需求：**
1. 保留现有 `saveDng` 方法。
2. 新增 `saveRawBuffer(image: Image, characteristics: CameraCharacteristics, callback: (Boolean) -> Unit)`：
   - 提取 `image.planes[0].buffer`，`rewind()`。
   - 文件名通过 `RawMediaSpec.rawFileName` 生成。
   - 写入 `DCIM/MyCamera/`（通过 `MediaStore.Files.getContentUri("external")` 或兼容逻辑），写入全部 buffer 字节。
   - 在 `finally` 块中调用 `image.close()` 并回调结果。
3. 新增统一调度方法：
   ```kotlin
   fun saveRaw(
       image: Image,
       characteristics: CameraCharacteristics,
       result: TotalCaptureResult,
       format: RawFormat,
       callback: (Boolean) -> Unit
   ) {
       when (format) {
           RawFormat.RAW -> saveRawBuffer(image, characteristics, callback)
           RawFormat.DNG -> saveDng(image, characteristics, result, callback)
       }
   }
   ```

- [x] **Step 1: 在 `MediaRepository.kt` 中实现 `saveRawBuffer` 与 `saveRaw`**
- [x] **Step 2: 编译工程确保无语法错误**
  ```powershell
  .\gradlew.bat compileDebugSources
  ```

---

### Task 4: UI 交互与 `MainActivity` 拍照串联

**涉及文件：**
- 修改：`app/src/main/res/layout/sheet_quick_settings.xml`
- 修改：`app/src/main/java/com/mingjw/camera/QuickSettingsBottomSheet.kt`
- 修改：`app/src/main/java/com/mingjw/camera/MainActivity.kt`

**需求：**
1. 在 `sheet_quick_settings.xml` 中增加 `RAW Format` 标题与下拉 Spinner（`quick_raw_format_spinner`）。
2. 在 `QuickSettingsBottomSheet.kt` 中绑定 `RawFormat` 选项（`DNG (Standard)` 与 `RAW (HAL Original)`），并在 Apply 时保存到 `SelectionPrefs`。
3. 在 `MainActivity.kt` 的 `takeRawPicture` 中：
   - 将原先直接调用 `mediaRepo.saveDng` 改为读取 `options.rawFormatOverride ?: selectionPrefs.rawFormat`。
   - 调用 `mediaRepo.saveRaw(image, characteristics, result, format) { saved -> finish(saved) }`。
   - 提示 Toast 根据保存格式显示相应的成功信息（如 `"RAW DNG saved"` 或 `"HAL RAW saved"`）。

- [x] **Step 1: 修改布局 `sheet_quick_settings.xml`**
- [x] **Step 2: 修改 `QuickSettingsBottomSheet.kt` 绑定逻辑**
- [x] **Step 3: 修改 `MainActivity.kt` 串联逻辑**
- [x] **Step 4: 编译并运行全量单元测试**
  ```powershell
  .\gradlew.bat testDebugUnitTest
  ```

---

## 三、给 Copilot 的执行提示词（可直接复制给 Copilot）

```text
请阅读文档 `docs/superpowers/plans/2026-12-18-raw-format-compatibility.md`。
按照文档中的 Task 1 到 Task 4 逐步实现“RAW16 兼容输出原始 HAL RAW 图”功能。
要求：
1. 存储路径保持在 DCIM/MyCamera/，与 JPEG/DNG 一致。
2. RAW 格式为 1:1 dump 底层 HAL buffer，包含 row stride 对齐，文件名带尺寸/stride/CFA 信息。
3. 每一步都要执行对应的 gradlew 测试或编译命令验证无误后再进入下一步。
```
