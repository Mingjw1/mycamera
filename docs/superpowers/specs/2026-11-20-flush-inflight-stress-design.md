# Flush / Inflight 竞争压力测试 — 设计

Date: 2026-11-20

## 目标

在真机上复现 / 排除 HAL `CusCameraDeviceSession` 里 inflight map 的两个问题（vendor_v / vendor_w 的
`custom_zone/custom/device/3.x/CusCameraDeviceSession.cpp`）：

1. **flush 与出结果并发的 use-after-free**：`skipPreviewFrame()`（结果线程，经 `setResultHook`）
   在锁内 `find` 拿到迭代器、锁外使用；`flush()` 在下层 flush 返回后 `mInflightRequests.clear()`。
   flush 期间请求线程仍在下新请求时，新请求的结果可能在 hook 拿着迭代器时碰上 `clear()`。
2. **flush 后 skip preview 失效**：`flush()` 清了 `mPreviewStreamIds`，流配置没变却要等下一次
   `configureStreams` 才重新收集；之间带 EV 列表的预览帧不再被置成 ERROR。

问题 2 是确定性的，测试应稳定复现；问题 1 是时间窗口竞争，测试只能提高命中率，
结论是"N 次未复现"而不是"不存在"。

HAL 侧修复 patch：`vendor_v/custom_zone_test/cz_inflight_lock_v.patch`、
`vendor_w/custom_zone_test/cz_inflight_lock_w.patch`。同一套测试在打 patch 前后各跑一遍对比。

## HAL 行为要点（决定测试怎么写）

- app 的 `CameraCaptureSession.abortCaptures()` → cameraserver `Camera3Device::flush()` →
  HAL `flush()`。它同时清掉 repeating request，app 要立即重新 `setRepeatingRequest`。
  这是 app 唯一能直接触发 HAL flush 的接口（`close()` / 换 session 走 waitUntilIdle，不一定 flush）。
- 竞争窗口要求 flush 时 **请求线程正在下请求、结果在回**：所以预览帧率越高越好，
  abort 后立刻重下 repeating，并且 abort 之间的间隔要短且带抖动。
- skip preview 只对满足条件的 **预览 intent** 请求生效（`applyEvinfolist()`）：
  - `com.lenovo.moto.postproc.ev_frame_number`（byte）= N
  - `com.lenovo.moto.postproc.ev_info_list`（int32[3N]）= 每帧 `[ev_step, ae_lock, ae_bracket_mode]`
  - `CONTROL_CAPTURE_INTENT = PREVIEW`
  - 从第一个 `ev_step != 0` 开始，后续每个预览请求取一个 EV、带上 `MOTO_POSTPROC_USE_CUSTOM_ZSL=1`；
    这些请求的预览 buffer 在结果里被置为 ERROR → app 侧表现为预览 Surface 的
    `onCaptureBufferLost`。
- 代码只在 `MOT_KPI_ZSL_FRAME_SELECT_CUSTOMIZATION`（v）/ `MOT_FAST_FRAME_COLLECTION`（w）打开时生效，
  测试前确认编进去（log 里有 `[Frame Gap]`）。

## App 侧新增

### 1. `FlushStressCommand`（新 adb 广播，和 `CaptureTestCommand` 同模式）

```
adb shell am broadcast -a com.mingjw.camera.action.FLUSH_STRESS -p com.mingjw.camera \
  --ei cycles 2000 --ei interval_ms 30 --ei jitter_ms 30 \
  --es ev_list "0,-6,-12" --ei ev_every 5 --ei capture_every 0 --es tag TC3
```

| extra | 默认 | 含义 |
|---|---|---|
| `cycles` | 500 | abort 次数（上限 100000） |
| `interval_ms` / `jitter_ms` | 30 / 30 | 两次 abort 之间 `interval + rand(0..jitter)`；0 = 回调里立即下一轮 |
| `ev_list` | 空 | 非空时，每 `ev_every` 轮在 abort 之前先下一组 EV 预览请求（见下） |
| `ev_every` | 1 | 每几轮注入一次 EV 序列 |
| `capture_every` | 0 | 每几轮在 abort 之前补一张 still（JPEG），让 flush 时有拍照在途；0 = 不拍 |
| `tag` | flush | 写进每行 `FlushStress` 日志 |

一轮（全部在 camera background handler 上执行）：

1. （可选）`capture()` 一张 still；（可选）下 EV 序列：一个带 `ev_frame_number` + `ev_info_list`
   的预览 intent 请求，`setRepeatingRequest` 用它，后续 repeating 帧由 HAL 依次套 EV。
2. 等 `interval + jitter`。
3. `session.abortCaptures()`，记录耗时。
4. 立刻 `setRepeatingRequest(普通预览)`。
5. 统计本轮：预览帧数、预览 Surface 的 `onCaptureBufferLost` 次数、`onCaptureFailed` 次数。

结束时打一行汇总：`FlushStress tag=.. done cycles=.. abort_ms(avg/max)=.. buffer_lost=.. failed=.. camera_error=..`。
相机 `onError` / `onDisconnected`（provider 崩溃时会走到这里）立即打 `FlushStress ... ABORTED camera_error=N`
并停止。

### 2. 预览 buffer lost 计数

`CameraEngine.captureCallback` 增加 `onCaptureBufferLost`：目标是预览 Surface 时按帧号记录，
供 TC2 判断 skip preview 是否生效。不影响现有逻辑。

### 3. `flush_stress_test.sh / .bat`

- 启动前记 `pidof vendor.camera.provider*`（或 `android.hardware.camera.provider` 进程，按机型），
  清 logcat，记录 `/data/tombstones` 最新文件。
- `am start` 打开指定 camera / combo（复用 `run_feature_combo.sh` 的参数），等 `CaptureTest ready`。
- 发 `FLUSH_STRESS` 广播，等 `FlushStress ... done|ABORTED`。
- 判定（任一不满足即 FAIL）：provider pid 不变；无新 tombstone；logcat 无
  `Fatal signal` / `SIGSEGV` / `HWASan` / `AddressSanitizer`；汇总里 `camera_error=0`；
  每轮都有预览帧（汇总 `stall_cycles=0`）。
- 输出 `FlushStress` 日志、HAL 日志（`skipPreviewFrame`/`Not find .* in mInflightRequests`/`[Frame Gap]`）到
  `out/flush_stress_<time>/`。

## 测试用例

| 用例 | 目的 | 配置 | 通过标准 |
|---|---|---|---|
| **TC1 纯 flush 竞争** | 问题 1 基线：只有 abort + 重下 repeating | camera 0 / 1；`priv:1920x1080@texture`，FPS 选设备最高（60 或 30）；`cycles=5000 interval_ms=0 jitter_ms=20` | 无崩溃、无 tombstone、`camera_error=0` |
| **TC2 skip preview 跨 flush** | 问题 2，确定性 | camera 0；`ev_list="0,-6,-12" ev_every=1 interval_ms=500 jitter_ms=0 cycles=20` | 每轮 EV 帧对应的预览都 `buffer_lost`（期望 = 非零 EV 个数 × cycles）。**未修复时：第 1 轮之后 buffer_lost 为 0**（flush 清了 `mPreviewStreamIds`） |
| **TC3 EV + flush 竞争** | 问题 1 最可能命中的路径：hook 正在处理 EV 帧时 flush | camera 0；`ev_list="0,-6,-12,-18" ev_every=1 interval_ms=0 jitter_ms=15 cycles=5000` | 同 TC1 |
| **TC4 拍照在途 + flush** | flush 时有 still / CZ HDR 拍照在途，结果晚到 | camera 0；`priv:1920x1080@texture+jpeg:4096x3072@reader`；`capture_every=3 interval_ms=50 jitter_ms=50 cycles=1000` | 同 TC1，另外每张 still 都有 completed 或 failed 回调（无丢失） |
| **TC5 前摄** | 前摄 / 不同 sensor 走同一路径 | camera 1；TC1 + TC3 参数 | 同 TC1 |

每个用例在 vendor_v（kuga）、vendor_w（andes）各跑一遍；TC1/TC3/TC5 至少 3 轮。

## 提高命中率（问题 1）

- 用 **HWASan** 版本的 camera provider 跑 TC1 / TC3：UAF 不再依赖碰巧崩溃，访问已释放节点会直接报错，
  这是唯一能给出确定结论的方式。没有 HWASan 时只能说"N 次未复现"。
- HAL 调试 patch `custom_zone_test/cz_inflight_debug_window_v.patch` / `_w.patch`（只用于测试，不合入）：
  - `vendor.debug.camera.cz.inflight.delay_us`：`skipPreviewFrame` 拿到迭代器后先睡这么久，再在锁内检查条目是否已被
    flush 清掉；被清掉时打 `[inflight-debug] R<n> cleared by flush while in use` 并跳过（不碰已释放内存）。
  - `vendor.debug.camera.cz.inflight.touch=1`：被清掉也照常使用，用来复现真实崩溃 / 拿 HWASan 报告。
  - flush 清 map 时打 `[inflight-debug] flush clears N inflight entries`。
  - `flush_stress_test.sh` 统计命中行，`race_hits > 0` 判 FAIL。
  - 例：`adb shell setprop vendor.debug.camera.cz.inflight.delay_us 20000`，跑 TC1 / TC3。延时会拖慢出结果（预览帧率下降），
    属正常。修复 patch 把整个 hook 放进锁内，结构上不可能命中，因此调试 patch 只针对未修复的代码。
- 关掉 log 级别（`vendor.debug.camera.*` 默认），日志多会把时序拉开。

## 判读

- TC2 是问题 2 的直接证据，可以和问题 1 分开报。
- TC1 / TC3 / TC4 无 HWASan 时只给出 "cycles × 轮数 内未复现"；有 HWASan 报告时附调用栈。
- 打 patch 后：TC2 每轮都应有 buffer_lost；TC1–TC5 全部通过；对比 abort 耗时，确认加锁没有拖慢 flush。

## 实现与用法

| 文件 | 内容 |
|---|---|
| `core/stress/FlushStressCommand.kt` | 广播参数解析、EV 列表、调度（JVM 单测 `FlushStressCommandTest`） |
| `core/stress/FlushStressRunner.kt` | 在相机线程上跑循环、计数、打 `FlushStress` 日志 |
| `CameraEngine.startFlushStress / stopFlushStress` | 用当前 session 启动；相机 error / disconnect / close 时以 `ABORTED` 结束 |
| `MainActivity.flushStressReceiver` | `FLUSH_STRESS` / `FLUSH_STRESS_STOP` 广播；still 图像直接丢弃，不存图库 |
| `flush_stress_test.sh` / `.bat` | 预设用例、启动、等待、判定、收集日志 |

```bash
./flush_stress_test.sh TC1 0 60      # case camera_id fps
./flush_stress_test.sh TC2 0 30
./flush_stress_test.sh TC3 1 30      # TC5 = TC1 / TC3 换 camera_id 1
SPEC="priv:1920x1080@texture+jpeg:4000x3000@reader" ./flush_stress_test.sh TC4 0 30
SPEC="priv:1920x1080@texture" EXTRAS="--ei cycles 100 --ei interval_ms 0" ./flush_stress_test.sh custom 0 30
```

结果在 `out/flush_stress_<case>_<time>/`：`verdict.txt`、`flush_stress.txt`（app 侧）、`hal_inflight.txt`（HAL 相关行）、
完整 `logcat.txt`、前后进程 pid。

TC2 在未打 HAL patch 的版本上预期 FAIL（`ev_skip_missing`），这正是问题 2 的证据；
若第 1 轮也是 0，先确认 HAL 宏是否编入、vendor tag 是否生效（`hal_inflight.txt` 里应有 `[Frame Gap] ... set EV`）。

## 不做

- 不改 `CaptureTestCommand` / 现有压力脚本的行为。
- 不在 app 侧做 HAL 结果正确性校验（EV 是否生效看 HAL `[Frame Gap]` 日志）。
