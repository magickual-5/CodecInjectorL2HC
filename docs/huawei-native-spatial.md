# 华为原版空间音效 + 头部追踪（耳机端独立空间音频）接入方案（2026-12-21）

## 1. 目标与约束

用户要求：320 / 640 / 960 kbps（L2HC 24-bit / 96 kHz）保持可用；空间音效与头部追踪优先使用
**华为原版**——即耳机端「独立空间音频（Unlimited spatial audio）」：耳机固件（Kirin A2/A3）
自己完成空间渲染，耳机 IMU 自己完成头部跟踪，通过 SPP 帧 `2BB4 18 02`（0x18=1 头部跟踪 /
2 固定）与 `2BB4 18 03`（场景音效）控制。

已知硬约束（前几轮真机确认）：

1. 华为固件只在 **AAC 链路**上真正启用耳机端空间渲染；L2HC 下写 0x18 能回读成功但没有头随动。
2. 本 ROM（HyperOS 4 / Android 17）播放中原地 `setCodecConfigPreference` 重协商 codec 时，
   MIUI 的 `BtifAvStateMachine::StateOpened::ProcessEvent` 走私有旁路
   「Reconfig done - Ignore calling startSession()」→ 不重建 HAL 会话 → A2DP 写路径冻结，
   耳机无声、播放器照走（`docs/codec-switch-fix-plan.md` §4.9）。

因此「华为原版」路线 = 修掉（2）让 codec 能安全往返 L2HC ↔ AAC + App 按链路自动选择引擎。

## 2. 改动分层

### 2.1 native 栈（`core/src/main/cpp/stack.cpp`）——修掉 MIUI reconfig 旁路

按 `docs/codec-switch-fix-plan.md` §4.9.5-(a) 落地：

- 解析并 hook `_ZN9bluetooth5audio4a2dp15is_aidl_enabledEv`；
- 在 hook 里读 `__builtin_return_address(0)`，仅当 LR 命中 **reconfig gate 调用点**时返回
  `false`。gate 位置按 ROM 自适应：安装时扫描 libbluetooth_jni 可执行段里所有 `BL`
  到 `is_aidl_enabled` 的调用点，按调用后指令形状（`tbz w0` + `adrp/ldrb/tbz` + 可选
  `movz #0xbae`）识别；扫描不到才退回静态候选偏移（`0x6ada30` / `0x6adc4c`）。随后迫使 ROM 走 AOSP 分支
  `btif_a2dp_source_start_session()` → `setup_codec → start_session → report`，由 ROM 自己
  重建 HAL 会话；其它调用点原样透传；
- 日志：`stage=module event=aidl_bypass_installed ...`，命中时
  `stage=module event=aidl_bypass a=<次数> b=<相对偏移>`；
- 开关：`persist.codecinjector.aidl_bypass=0` 可关闭对照（`aidl_bypass_disabled`）。

`l2hc_spatial` / `DolbyHalStage` 的现有上下文：`observe_setup_codec` 在注册 codec 身份切换时
仍会做 `session_switch`，与 AOSP 分支配合正好复刻已验证可用的「setup 内清空会话 → ROM
start_session 重建」节奏。

### 2.2 蓝牙进程（`codec-l2hc/.../L2hcFeature.java`、`core/.../BluetoothHost.java`）

**空间引擎按实际 codec 自动选择**（`syncSpatialEngine()`，`updateLinkState()` 每次 codec 变更调用）：

| 当前链路 | 空间模式 ≠ 关 | 手机端 Dolby 阶段 | 耳机端 0x18 |
|---|---|---|---|
| AAC | 华为原版（耳机端渲染 + 耳机 IMU） | 关闭（不二次空间化） | 由 App 写 1/2 + 场景 |
| L2HC / 其它 | 手机端 Dolby 渲染（头姿 43/89 → PoseLink） | 开启 | 由 App 写 0 关闭 |
| 任意 | 关 | 关闭 | App 写 0 |

**codec 切换（`applyCodecRequest`，支持 `aac` 与 `l2hc`，2026-12-21 更新）**：

1. 从 `codecStatus` 的 selectable 能力里取候选（AAC 优先 48 kHz；L2HC 用保存的采样率并
   `setRatePreference`）；
2. 原地 `setCodecConfigPreference`（标准框架路径；切换前用 native 最近成功 AVDT 写入时间
   `streamActiveNow()` 记录 `wasActive` 与 `writesAtStart`）；
3. 1.5 s 后 `verifyCodecSwitch()` 复核：目标 codec 命中 **且** 若原本在播放则本窗口内
   `writes_delta > 0` 且 `last_write_age ≤ 800 ms`（`nativeWriteReqCount` /
   `nativeMsSinceLastWrite`，不依赖会误报的 `isA2dpPlaying`）；
4. 复核失败（hook 未命中或流仍冻结）→ `requestReconnect` 物理断开，断连后 700 ms 自动回连
   （未连上每 2.3 s 重试，最多 4 次；断连事件丢失 1.8 s 兜底），`CONNECTED` 后 1.2 s
   重新下发一次偏好（`reapplyCodecPreference`）；再失败则 `give_up` 不再循环重连；
5. 成功路径立即清理 `reapplyOnReconnect`，避免后续无关重连时多余 reconfig 再次冻结流。

详见 `docs/codec-switch-auto-recover.md`。

日志：`stage=l2hc_codec switch target=AAC via=inplace ...`、
`stage=l2hc_codec switch target=... result=ok / verify_failed ...`、
`stage=l2hc_codec reapply ...`、`stage=l2hc_codec switch target=... give_up=1`、
`stage=l2hc_spatial engine=huawei_native|phone_dolby|off ...`。

### 2.3 耳机协议（`app/.../spatial/HuaweiSpatial.java`）

- `configureNative(device, mode, scene)`：写 `0x18` 三态帧并回读确认（没等到就补发查询帧），
  非关闭再写场景帧 `0x18/0x03`（0 默认 / 1 有声剧场 / 2 电影院 / 3 音乐厅，CRC 与
  HuaweiPods 抓包向量逐字节一致），完成后关闭 SPP 会话；`poseForward=false`（原生模式不往
  PoseLink 送头姿）。
- `configurePhoneRenderer(device, mode)`（L2HC 回退）：保持原逻辑（写 0x18=0、头部跟踪开
  43/88 并常驻会话供 43/89 解析；固定/关闭立即释放会话）。现在关闭/Fixed 后也会 drop。
- 新增 `buildSceneFrame` / `parseScene` / `sceneLabel` / `Session.waitForScene`。
- 日志：`stage=spatial event=huawei_native mode=.. reported=.. confirmed=.. scene=.. scene_confirmed=.. via=..`。

### 2.4 独立 App（`app/.../MainActivity.java` + 布局/文案）

- 空间模式三键（关闭 / 头部跟踪 / 固定）与新增场景四键（默认空间 / 有声剧场 / 电影院 / 音乐厅）；
- 新增「空间音效引擎」行与文案：AAC→华为原版（耳机端渲染）；L2HC→手机端 Dolby 回退；
- 用户意图 `preferAac`（SharedPreferences）：点空间模式 → 偏好 AAC 并自动把链路切到 AAC；
  点码率档（320/640/960/自适应）或 L2HC 按钮 → 清除偏好并切回 L2HC，空间音效保留、自动
  换成手机端 Dolby 渲染；点「关闭」→ 写耳机 0x18=0，若在 AAC 则切回 L2HC；
- `appliedSpatialKey = codec|mode|scene|engine` 去重编排 `maybeApplySpatial()`：链路 codec /
  模式 / 场景变化时自动按正确引擎重配耳机，失败记键不刷屏；
- 重连兜底：状态广播若发现偏好 AAC、空间开、链路又回到 L2HC（耳机入盒重连后抢跑 L2HC），
  间隔 6 s 最多自动补切 2 次 AAC；
- 看门狗：L2HC 头部跟踪沿用 43/88 补发；AAC 华为原版每 8 s `query` 一次耳机回报模式，
  若被耳机重置（≠ 当前模式）立即重写 0x18；
- 移除旧的「检测到 AAC 自动回 L2HC」逻辑与「禁止切换 AAC」提示。

## 3. 真机验收步骤

前置：升级安装 APK + 模块后，重启蓝牙进程（开关蓝牙或重启手机）；确保音频「正在播放」。

1. **华为原版头部跟踪**：打开 App，点「头部跟踪」。预期日志：
   - `stage=l2hc_codec switch target=AAC via=inplace ...`（若此前链路就是 AAC 则无）；
   - 正常情况 `stage=module event=aidl_bypass ...` 命中 + `stage=l2hc_codec switch target=AAC result=ok codec=AAC playing=true`（无断连、~1 秒内完成）；
   - 若 hook 未命中：应看到 `verify_failed ... attempt=1` → `stage=l2hc_reconnect ...` →
     `stage=l2hc_codec reapply target=AAC ...`，最终 `result=ok`（约 3~4 秒）；
   - `stage=l2hc_spatial engine=huawei_native ... codec=AAC`（手机端阶段停）；
   - `stage=spatial event=huawei_native mode=1 reported=1 confirmed=true scene=0 scene_confirmed=...`；
   - 听感：开启后声场明显变宽/靠前，左右转头声源方向固定（头随动由耳机固件完成）；点
     「固定」声场不再跟头；点「关闭」恢复原声。切「有声剧场/电影院/音乐厅」应有不同混响/空间感。
2. **码率回归**：在 App 里点「640」或「960」。预期：
   - `stage=l2hc_codec switch target=L2HC via=inplace ... result=ok codec=L2HC`；
   - `stage=l2hc_spatial engine=phone_dolby mode=... codec=L2HC`（或关空间后 `engine=off`）；
   - 上方「实际码率」到 640/960、「正在推流」正常；若空间仍开，头部跟踪改由手机端 Dolby
     阶段渲染（下方显示 yaw/pitch 读数，转动头部声场跟随）；
   - 再点「头部跟踪」会再次切回 AAC 华为原版。
3. **无空间/关闭**：点「关闭」→ `configurePhoneRenderer(mode=0)` 写耳机 0x18=0 并释放 SPP；
   若当前 AAC 会切回 L2HC；`stage=l2hc_spatial engine=off`。
4. **hook 对照**（可选）：`setprop persist.codecinjector.aidl_bypass 0` 重启蓝牙进程后重复 1，
   应看到 verify_failed + 物理重连兜底路径；恢复 `1` 后重新验证原地切换。

## 4. 热点日志速查

| 日志事件 | 含义 |
|---|---|
| `stage=module event=aidl_bypass` | MIUI reconfig 私有旁路被推回 AOSP 分支 |
| `stage=module event=aidl_gate_scan` | gate 扫描结果：`a=`强匹配数 `b=`弱匹配数 |
| `stage=module event=aidl_gate` | 选中的 gate 调用点 LR 相对基址偏移 |
| `stage=module event=aidl_other` | 未匹配 gate 的调用点 LR 诊断（前 4 次） |
| `stage=module event=aidl_bypass_installed` | `a=1` 符号定位 / `a=2` 调用点 BL 解码定位 |
| `stage=l2hc_codec switch target=AAC/L2HC via=inplace` | 已写 codec 偏好 |
| `stage=l2hc_codec switch target=... result=ok` | 目标 codec 已协商且写路径存活（含 `writes_delta`/`last_write_age`） |
| `stage=l2hc_codec switch target=... verify_failed` | 未命中/冻结，触发物理重连兜底 |
| `stage=l2hc_reconnect ...` | 物理断开、自动回连与重试（`disconnect_sent`/`reconnected`/`connect_sent`） |
| `stage=l2hc_spatial engine=huawei_native` | 手机端阶段关闭，空间由耳机端渲染 |
| `stage=l2hc_spatial engine=phone_dolby` | L2HC 回退手机端 Dolby 阶段 |
| `stage=spatial event=huawei_native ... confirmed=true` | 耳机 0x18 写入并回读确认 |
| `stage=spatial event=phone_renderer ...` | 手机端渲染配置（写 0x18=0 + 43/88） |

## 5. 风险与回退

- `is_aidl_enabled` hook 的 gate 调用点由运行时指令扫描定位，不依赖固定偏移；若系统升级后
  指令形状变化导致扫描失败，会退回静态候选 `0x6ada30` / `0x6adc4c`，仍找不到时 hook 只会
  透传（`aidl_bypass` 不命中），App 仍会走物理重连兜底；不会破坏其它调用点。可用
  `persist.codecinjector.aidl_bypass=0` 完全关闭。
- 华为原版渲染需要耳机端固件在 AAC 上启用独立空间音频（FreeClip 2 / FreeBuds 7i / Pro 5 等）；
  若耳机不支持，AAC 切换成功但无空间听感，可点码率档回到 L2HC 手机端渲染。
- L2HC 下无法使用耳机端渲染（固件限制），此时空间音效自动由手机端 Dolby 阶段承接，功能不丢。
