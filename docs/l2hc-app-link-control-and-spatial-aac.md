# App 内链路格式控制 + L2HC 下空间音效不生效的根因与修复

日期：2026-12-20

## 用户反馈

> 请继续给我优化 640 档，这次好很多了；然后把开发者选项里面的选择 L2HC、96.0 kHz、
> 还有 24 bit 的选项帮我制作到 App 界面内；空间音效和头部追踪功能我也发现了问题，
> 就是这东西在 L2HC 下不生效，切换到 AAC 下就能正常，也请帮我修复这个 L2HC 下不生效的问题。

## 1. 640 档继续优化：撤销「队列深就只发 1 帧」的软限流

`d30fe7d` 加入的水位护栏里有一条 `kTxQueueSoftLimit = 6`：
队列长度 ≥ 6 时本轮只发 1 帧、放弃补帧。真机验证（用户"好很多"）后，这条是
640 仍周期性断续的剩余原因：

- Android 17 的 A2DP 源 tick 实测约 **92 次/秒**（每约 13 个 tick 有一个 19 ms 空档），
  而 RTP 时钟要维持 100 帧/秒 = 48 kHz / 96 kHz 的 10 ms 帧率，**必须**在被漏掉的 tick
  上补发第 2 帧；
- 软限流把队列 ≥ 6 的时段压成 1 帧/tick ⇒ 生产速率掉到 ~92 帧/秒；
- 耳机 jitter buffer 每秒净流失约 8 帧（80 ms），数秒后抽空 ⇒ 周期性断一下。

修复（`codec-l2hc/src/main/cpp/l2hc_interface.cpp`）：

- 删除 `kTxQueueSoftLimit` 及其分支与注释；保留 `kMaxDuePerTick = 2` 的墙钟补帧，
  以及 `kTxQueueHardLimit = 24` 的丢帧护栏（队列过深时由 `Packetizer::skip()` 丢
  10 ms 帧、照常推进 RTP 时间戳，由耳机隐藏；栈的 28 帧整队清空永远不会触发）。
- 遥测改为窗口速率：
  - `l2hc_transport`：`a`=本窗口（~1024 帧）实际发出帧数（健康 ≈1024）、
    `b`=本窗口护栏主动丢帧数（健康 = 0）；
  - 新增 `l2hc_queue_peak`：`a`=窗口内 `tx_audio_queue` 峰值、`b`=累计主动丢帧数。

## 2. App 内加入「编解码器 / 采样率 / 位深」控制

对应开发者选项「蓝牙音频编解码器」里的三项，独立 App 新增一张卡：

- 编解码器：`L2HC` / `AAC`；
- 采样率：`44.1 / 48.0 / 88.2 / 96.0 kHz`；
- 位深：`16 / 24 / 32-bit`（L2HC 固定 24-bit —— 协议 CIE 位深码固定为 BPS24，
  native `set_audio` 恒写 `kBits24`；界面选中的 24-bit 即开发者选项的 24bit 项，
  16/32 仅作对照，点击会说明限制）；
- 状态行实时显示「当前链路：编解码器 · 采样率 · 位深」（来自蓝牙进程实际协商结果）。

广播链（沿用既有鉴权：蓝牙进程只接受 `com.android.settings` / App 包名且
`setShareIdentityEnabled(true)` 的广播）：

| Action | Extra | 蓝牙进程处理 |
|---|---|---|
| `L2HC_CODEC_SET` | `codec`=`l2hc`/`aac` | 取 active device 的 `BluetoothCodecStatus`，在 `selectable` 里找候选，调用标准 `setCodecConfigPreference(device, BluetoothHost.codecConfig(...))` 原地重协商；已一致则跳过 |
| `L2HC_RATE_SET` | `rate_hz` | `setRatePreference(hz)`（native + Prefs）；若当前是 L2HC 且协商采样率不同，再用 `setCodecConfigPreference` 带目标采样率触发重协商（与开发者选项同路径，依赖 `kSessionRestartOn=true` 的 session_restart 让 framework port rate 跟随） |
| `L2HC_QUALITY_STATE`（回传） | 新增 `current_codec` / `current_rate_hz` / `current_bits` | codec 回调实时更新，App 高亮 + 状态行使用 |

回到前台（`onStart`）时 App 会把保存的编解码器 / 采样率 / 空间模式重新同步一次；
蓝牙进程对「已一致」项直接跳过，不会重复触发重协商。

## 3. L2HC 下空间音效 / 头部追踪不生效：根因是耳机固件的编解码绑定

华为官方支持页《华为耳机空间音频功能》写明：

- **独立空间音频**（Unlimited spatial audio，耳机端算力渲染 + 六轴头部跟踪，
  适用于 iOS / Android / HarmonyOS 2.X/3.X）：**"开启空间音频，音频编解码将被
  自动设置为 AAC 且无法修改；如需修改其他音频编解码，可关闭空间音频后再进行切换。"**
- **高清空间音频**（L2HC + 手机端华为闭源引擎渲染，仅 HarmonyOS 4.0+ 华为手机）。

也就是说，AAC 下正常、L2HC 下无效并非本模块命令写错或 native 让路逻辑的问题：
App 写入的 `2BB4 / feature 18` + `0B` 命令在 L2HC 下同样被耳机回读确认，但耳机
固件的独立空间音频引擎只在 AAC 链路启用，L2HC 链路下被固件旁路。华为自己的系统
也是这个行为——开空间音效就锁 AAC，关掉才允许改回其它编解码器。

### 修复：按华为官方语义联动编解码器

- App 开启空间音效（头部跟踪/固定）时：
  1. 先广播 `L2HC_CODEC_SET("aac")`，把链路切到 AAC（`BluetoothHost.codecConfig` 取
     AAC 候选、48 kHz）；
  2. 蓝牙进程状态回传 `current_codec=AAC` 后，再通过 SPP 写 `2BB4` 模式帧 +
     `0B` 头动采集帧并回读确认（避免重协商过程冲掉命令）；3.5 s 超时兜底仍会尝试写入；
  3. 界面提示"正在切换到 AAC（耳机端空间音效仅在 AAC 下生效）并写入「头部跟踪」…"。
- 关闭空间音效时：广播 `L2HC_CODEC_SET("l2hc")` 恢复用户选择的编解码器（默认 L2HC，
  采样率用 App 里保存的偏好），并写 `0x18=0` + `0x0B=0` 关闭耳机端空间与 IMU。
- 在空间音效开启时点 `L2HC` 按钮：自动先关闭空间音效（耳机端渲染与 L2HC 不可兼得），
  再切回 L2HC。
- 空间音效开启期间，App 回前台会自动重新下发一次 SPP 模式（此时链路是 AAC，
  不会像 L2HC 高码率那样被 SPP 会话干扰）。

### 兼容性说明

- 想要 96 kHz / 640 / 960 kbps 的 L2HC 时请把空间音效设为「关闭」；
- 想要耳机端空间音效 + 头部追踪时链路会自动为 AAC（与华为官方行为一致），
  音质取决于 AAC 码率；
- 手机端 Dolby 渲染 + 自采头部姿态的"L2HC 空间音效"是另一条产品路线（需持续读取
  耳机 43/89 四元数流，会与高码率 L2HC 争抢 ACL），本轮未采用。

## 改动文件

| 文件 | 改动 |
|---|---|
| `codec-l2hc/src/main/cpp/l2hc_interface.cpp` | 删除 `kTxQueueSoftLimit`；窗口发射/丢弃计数；`l2hc_transport` 改为窗口速率 + 新增 `l2hc_queue_peak` |
| `codec-l2hc/.../L2hcSettingsQualityBridge.java` | 新增 `ACTION_CODEC_SET` / `ACTION_RATE_SET` 及 extras、`EXTRA_CURRENT_*` |
| `codec-l2hc/.../L2hcFeature.java` | 保存 `hostRef` 与当前链路状态；`applyCodecRequest` / `applyRateRequest`；codec 回调覆盖 AAC 等非 L2HC 并回传状态 |
| `app/.../MainActivity.java` | 编解码器 / 采样率 / 位深卡片逻辑；空间音效→AAC 联动与确认后写 SPP；onStart 同步保存状态；链路状态行 |
| `app/src/main/res/layout/activity_main.xml`、`values*/strings.xml` | 新卡片与文案 |
| `docs/high-bitrate-driver-flow-control.md` | 记录软限流回退原因与新的遥测语义 |

## 验收

1. 640 档播放 5 分钟：`l2hc_transport` 每 10 秒左右一行，`a≈1024`、`b=0`；
   `l2hc_queue_peak` 的 `b` 不增长；耳朵无周期性断续。
2. App 采样率点 `96.0 kHz`：日志 `l2hc_rate ui_set hz=96000`；「当前链路」变为
   `L2HC · 96.0 kHz · 24-bit`；切 `48.0 kHz` 同理（`session_restart a=96000 b=48000`）。
3. App 点 `头部跟踪`：日志 `l2hc_codec switch target=AAC` → 状态回传 `current_codec=AAC`
   → `CodecInjectorSpatial stage=spatial event=write mode=1` → 界面「耳机已确认：头部跟踪」；
   转动头部有声场随动。点 `关闭`：`l2hc_codec switch target=L2HC hz=...`，链路恢复 L2HC。
4. 空间音效开启时点 `L2HC`：应自动关闭空间音效并切回 L2HC。


---

## 2026-12-20 追记：自动切 AAC 后头部追踪仍无效的修复

真机反馈「头部追踪在 AAC 下依旧没有效果」后复核：`2BB4 feature 0x0B` 实为来电头动控制
（点头接听/摇头拒接），与空间音频无关，已移除发送；并且「切完 AAC 立刻写 SPP」「onStop 断开
SPP 会话」「缺回读校对」三个问题会让耳机侧模式被冲掉或中断。修复细节、43/88+43/89 头姿实时
读数与验收步骤见 `docs/spatial-head-tracking-aac-fix.md`。


---

## 2026-12-20 最终结论：废弃自动切 AAC，改为 L2HC 手机端渲染

自动切 AAC 在本 ROM 上会冻结 A2DP（耳机无声、选什么都无效），且耳机端独立空间音频在
L2HC 下不生效。现已删除自动切 AAC，空间音效与头部追踪改由手机端 Dolby 阶段 + 耳机 IMU
头姿在 L2HC 下实现，详见 `docs/l2hc-phone-side-spatial.md`。
