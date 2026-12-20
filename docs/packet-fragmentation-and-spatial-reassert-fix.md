# 高码率封包与空间音效重发修复（b949e8a）

> **2026-12-20 更正**：本文「交给栈分片即可」的结论只解决了「一帧一个 RTP 包」的帧边界问题，
> 但栈的分片只按 `stream_mtu` 切字节，不会给续片补 L2HC payload 头 `0x00`。真机上
> 960 kbps 因此出现「左耳正常、右耳电流声」，640 kbps（低 MTU 两片时）发毛/断续。
> 已在 `l2hc_packet.cpp` 中按 `stream_mtu` 预置每片 `0x01/0x00` 头修复，详见
> `docs/l2hc-fragment-header-and-pacing-fix.md`。下文保留为当时的历史记录。

日期：2026-12-19

## 用户反馈

> 这次不锁 320 但是 640 依旧没有得到优化声音还是会断续，960 完全不生效，
> 请帮我把项目的代码整体优化一下，起码让 640 能够正常使用，头部追踪功能再次失效。

三个现象串起来看：320 正常、640 断续、960 完全不生效，且"华为原版不会断续"。
同时又出现"头部追踪再次失效"——上一轮刚用 `feature 0x0B` 命令修好。

## 根因一：packetizer 自己把编码帧切成多个独立 AVDTP 媒体包（主因）

`l2hc_packet.cpp::emit()` 原先把一个编码帧按 `capacity_`（= `mtu - 13`）切片，
每片各分配一个 `BT_HDR`、各写 1 字节 L2HC 头（首片 `0x01`、续片 `0x00`），
再分别交给 `enqueue()`。每片经 `bta_av_data_path` 都会成为**一个独立媒体包，
各带一个 RTP 头、RTP 序列号各递增一次**。

按 10 ms 帧算：

| 档位 | 压缩帧长 | 单包容量（mtu 1005） | 原行为 | 现象 |
|------|----------|----------------------|--------|------|
| 320 | 400 B | 992 B | 1 包 | 正常 |
| 640 | 800 B | 992 B | 1 包（VBR 抖动偶尔超） | 断续 |
| 960 | 1200 B | 992 B | 恒 2 包 | 完全不生效 |

续片头 `0x00` 声明"0 帧"，却被当成独立 RTP 包；对方据此解析必然错乱。

**栈本来就负责分片。** AOSP `bta_av_aact.cc::bta_av_data_path`：

> Fragment the payload if larger than the MTU.
> NOTE: The fragmentation is RTP-compatible.

超过 `stream_mtu` 的媒体包由栈拆成多个 L2CAP 包，**共享同一个 timestamp，
只给最后一个分片置 RTP marker bit**，帧边界由此正确表达。本项目 `PR-FULL.md`
的真机实验也记录：

> A packetizer-MTU experiment (forced to 1300) proved ineffective —
> the stack re-fragments at AVDT using its own peer MTU (~883).

即栈一定会按自己的 peer MTU 重新分片。项目在上游又自己切一次，是重复且错误的分片。

### 修复

- `kSinglePacketPerFrame = true`：`emit()` 一次 `send_fragment()` 交出完整帧，
  不再按 `capacity_` 切片；`false` 可一键回到旧自分片路径做对照。
- `frame_capacity_`（= `kMaxFrameBytes` 2048，受 `kPayloadMax` 约束）作为单帧上限；
  `mtu_capacity_` 保留原 `mtu - 13` 值，**只用于 `effective_frame_size()` 与回退路径**。
  `effective_frame_size()` 返回值因此完全不变，栈的 MTU 协商不被惊动。
- 保留 `commit()`：只有整帧成功才推进 RTP 时间戳。

## 根因二：一次瞬时失败让整条流永久静音

`send_frames()` 原来在 `vendor_encode()` 返回 `<=0` 或 `emit()` 失败时立刻置
`faulted = true`，而 `send_frames()` 开头就有 `if (... || faulted) return`。
`faulted` 只在 `init()`/`cleanup()` 里的 `reset()` 才清零 —— **播放过程中一次
ACL 瞬时拥塞就会让流永久静音**，直到下次重连。高码率下拥塞概率显著更高，
把"一次丢帧"放大成"再也不出声"，与断续现象叠加。

### 修复

- 瞬时失败只 `continue` 跳过当前帧、保持流活跃；`skipped_frames` 计数，
  每 64 次打一条诊断日志，成功出一帧即清零。
- `faulted` 仅保留给真正的接口契约破坏（`read_pcm` 返回超过请求字节数）。
- 失败帧不调用 `commit()`，RTP 时钟不推进，下一帧仍按同一时刻发送。

## 根因三：流重协商重置耳机空间模式，命令只发一次

华为耳机在音频流重配（码率切换触发 `vendor_configure`、起流、重连）时会把
耳机端空间音效模式重置。上一轮修好广播鉴权后码率切换**真的生效了**，
而 App 只在用户点空间音效按钮时发一次 `0x18` + `0x0B` 两条 SPP 命令，
于是"换档后头部追踪再次失效"。这是同一条因果链，不是协议回归。

### 修复

- 新增 `ACTION_SPATIAL_REASSERT`（蓝牙进程 → App）。`addCodecListener` 在
  L2HC codec 配置变化时发该广播。
- `MainActivity.reassertSpatial()`：换档后 1.5 s、回前台 0.8 s、收到
  `L2HC_SPATIAL_REASSERT` 时，自动重发当前空间模式的两条命令；
  `REASSERT_MIN_GAP_MS = 1200` 做时间窗去重，避免命令互相打断。
- 用户主动点按钮时同样记录时间戳，避免与自动重发重复。

## 诊断能力

- native 新增 `last_frame_bytes()` / `last_packet_count()`，经 JNI → `broadcastState()`
  → `ACTION_STATE` 的两个 extra → App 状态卡「帧形状」一行显示。
- 周期日志 `l2hc_frame_shape`：a=最近一帧压缩长度(B)，b=该帧交给栈的媒体包数。
- **验收基准**：640 档约 800 B、960 档约 1200 B，`b` 恒为 1；`b > 1` 即封包又被切片。
- App 状态卡同时保留「请求码率 / 编码器实际码率 / Codec 内部码率 / 推流状态 / 帧形状」。

## 改动文件

| 文件 | 改动 |
|------|------|
| `codec-l2hc/src/main/cpp/l2hc_packet.h` | `kSinglePacketPerFrame`、`frame_capacity_`/`mtu_capacity_`、诊断字段与方法 |
| `codec-l2hc/src/main/cpp/l2hc_packet.cpp` | 一帧一包路径 + 旧自分片回退路径 |
| `codec-l2hc/src/main/cpp/l2hc_interface.cpp` | `skipped_frames`、瞬时失败不再永久静音、`l2hc_frame_shape` 遥测、诊断接口 |
| `codec-l2hc/src/main/cpp/l2hc_interface.h` | `last_frame_bytes()` / `last_packet_count()` 声明 |
| `codec-l2hc/src/main/cpp/jni_l2hc.cpp` | 两个 JNI 诊断接口 |
| `codec-l2hc/src/main/java/.../L2hcNative.java` | 两个 native 声明 |
| `codec-l2hc/src/main/java/.../L2hcSettingsQualityBridge.java` | `EXTRA_FRAME_BYTES` / `EXTRA_PACKET_COUNT` / `ACTION_SPATIAL_REASSERT` |
| `codec-l2hc/src/main/java/.../L2hcFeature.java` | 状态广播带封包形状；codec listener 发 REASSERT |
| `app/src/main/java/.../MainActivity.java` | `reassertSpatial()`、换档/回前台/广播三处触发、帧形状渲染 |
| `app/src/main/res/layout/activity_main.xml`、`values*/strings.xml` | 「帧形状」一行 |
| `codec-l2hc/src/test/cpp/l2hc_packet_test.cpp` | 改为一帧一包语义 + 超上限拒绝测试 |

## 验收顺序

1. 装新 APK，选 640 → 播放应无周期性断续；「帧形状」应显示约 `800 B / 1 包（一帧一包，正确）`。
2. 选 960 → 「实际码率」应变 960，帧形状约 `1200 B / 1 包`。若 `b > 1`，把
   logcat 里 `l2hc_frame_shape` 打点发回，说明 `kSinglePacketPerFrame` 未生效。
3. 点「头部跟踪」→ 转动头部应有头随动；**再切一次码率**，头部追踪应保持有效
   （界面会显示「耳机已确认：头部跟踪（换档后自动重发）」）。
4. 若仍异常，抓 logcat `CodecInjectorSpatial` 的 `stage=spatial` 与
   `l2hc_frame_shape` / `pacing` / `l2hc_emit_error` 三类打点。
