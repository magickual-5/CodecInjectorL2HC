# 分片续片头修复与 pacing 平滑（640 / 960 优化，2026-12-20）

## 用户反馈

> 这次基本修好，请继续帮我优化 640 频段；另外 960 频段下目前左耳正常，右耳有类似
> 电流声的噪音，导致右耳完全听不了。

## 根因一：栈分片只切字节，续片缺少 L2HC payload 头（960 右耳噪声 / 640 发毛）

AOSP `bta_av_aact.cc::bta_av_data_path` 的分片逻辑（`system/bta/av/bta_av_aact.cc`）：

```cpp
size_t extra_fragments_n = 0;
if (p_buf->len > 0) {
  extra_fragments_n = (p_buf->len / p_scb->stream_mtu) +
                      ((p_buf->len % p_scb->stream_mtu) ? 1 : 0) - 1;
}
uint8_t* data_begin = (uint8_t*)(p_buf + 1) + p_buf->offset;
while (extra_fragments_n-- > 0) {
  data_begin += p_scb->stream_mtu;
  size_t fragment_len = data_end - data_begin;
  if (fragment_len > p_scb->stream_mtu) fragment_len = p_scb->stream_mtu;
  ... memcpy(packet2, data_begin, fragment_len); ...
}
```

- `p_scb->stream_mtu = peer_mtu - AVDT_MEDIA_HDR_SIZE(12)`；encoder init 拿到的
  `PeerParams.mtu` 正是这个值（`l2hc_peer_link` 日志里的 `b`）。
- 耳机 L2CAP `peer_mtu` 为常见的 `672` 时，`stream_mtu = 660`：
  - 320 kbps：帧 400 B + 头 1 B = 401 ≤ 660 → **1 片**（一直正常）；
  - 640 kbps：帧 800 B + 头 1 B = 801 > 660 → **2 片**（660 + 141）；
  - 960 kbps：帧 1200 B + 头 1 B = 1201 > 660 → **2 片**（660 + 541）。
- 华为 L2HC 的每个 AVDTP 媒体包负载以 **1 字节 L2HC payload 头**开头
  （帧计数：本包开始一个新帧 `0x01`，续片 `0x00`）。上游模块自己分片时每片都写了
  这个头；`b949e8a` 改成「一帧只交一个 BT_HDR、让栈分片」后，栈只按 `stream_mtu`
  切原始字节，**不会给续片补 `0x00`**。续片开头的第一个帧数据字节被耳机当作
  payload 头吃掉，从该字节起整段帧尾错位。
- L2HC 帧的比特分配把左声道核心/低位带放在前部、右声道与高频残差放在后部：
  - 640：错位 141 B（约 18%）→ 尾部高频/右声道轻微发毛、发紧，听感「断续」；
  - 960：错位 541 B（约 45%）→ 右声道整段变成宽带噪声，左耳仍正常，
    正是「左耳正常、右耳电流声」。
  - 若某设备协商到 `stream_mtu ≥ 814`（peer_mtu ≥ 826），640 为单片不受影响，
    960（1201 B）仍会切 2 片，同样中招。

### 修复：在交给栈之前按 `stream_mtu` 预置每片头

`l2hc_packet.cpp::emit()` 仍只分配/入队 **一个** `BT_HDR`（一帧失败即整帧失败，
不会再有半帧送达），但把 staged payload 按 `stream_mtu` 对齐：

```
第 0 片：[0x01][帧 0 .. stream_mtu-2]               （正好 stream_mtu 字节）
第 1 片：[0x00][帧 stream_mtu-1 .. 2*stream_mtu-3]
...
最后一片：[0x00 或 0x01][剩余帧字节]                 （≤ stream_mtu）
```

- 每片长度 = `stream_mtu - 1`（帧数据）+ 1（头），片数
  `n = ceil(size / (stream_mtu - 1))`，`staged_len = size + n`；
  恒有 `(n-1)*stream_mtu < staged_len ≤ n*stream_mtu`，因此栈计算出的
  `extra_fragments_n` 恰好是 `n - 1`，每个 `stream_mtu` 边界都落在我们放好的
  续片头上。
- 栈随后对每片各加 12 B RTP 头（同一 timestamp、仅最后一片置 marker），
  每片 L2CAP SDU = 12 + 头 + 帧数据 ≤ `peer_mtu`。
- 320 kbps 时 `n=1`，布局退化为 `[0x01][帧]`，与历史逐字节一致；`effective_frame_size()`
  （`capacity()`）仍为 `mtu - 13`，不惊动 MTU 协商。
- 帧容量检查改为 `staged_len ≤ kPayloadMax`（4081 B），`kMaxFrameBytes` 仍 2048 B。

## 根因二：pacing 向下取整造成周期性 19 ms 帧间隔（640 仍不够顺）

本 ROM 的音频 tick 约 92 次/秒，每约 13 个 tick 有一次 ~19 ms 空档。
原逻辑 `due = elapsed / 10ms` 向下取整：当 19 ms 空档恰好落在取整余数很小的周期，
该回调 `19/10 = 1` 只补 1 帧，耳机侧出现一次 19 ms 的帧间隔，之后再靠另一轮回调的
2 帧补发追回。长期平均速率仍是 100 帧/秒，但到达抖动周期性达到 9 ms 量级，
640 kbps 下正好卡在 jitter buffer 的临界点。

### 修复：`kPacingRoundNearest = true`

`due = (elapsed + 5ms) / 10ms`（仍受 `kMaxDuePerTick = 2` 约束）：
- 19 ms 空档回调 `elapsed=19 ms → due=2` 立即补 2 帧，帧间隔稳定在 9~11 ms；
- 时钟仍只按「发出 + 主动丢弃」的 slot 数推进，长期平均严格 100 帧/秒、不漂移；
- 长停顿（>100 ms）重锚语义、`kTxQueueHardLimit = 24` 水位护栏与
  `Packetizer::skip` 时间戳推进逻辑保持不变。

## 诊断能力

- native 新增 `last_fragment_count()`（`l2hc::last_fragment_count()` → JNI
  `nativeLastFragmentCount`）。
- 周期日志新增 `l2hc_frame_frags`（每 1024 帧，tag `CodecInjector`）：
  - `a` = 最近一帧被栈切出的 AVDTP 分片数（320 档 1；640 档 mtu≥814 为 1，mtu 660 为 2；960 档通常 2）；
  - `b` = staged 长度 = 帧长 + 分片数（960 → 1202，640 → 802）。
- App 状态卡「帧形状」显示为：
  `帧形状：1200 B / 1 包 · 栈分 2 片（每片带头），正确`（`fragment_count` 经
  `EXTRA_FRAGMENT_COUNT` 广播）。
- `l2hc_frame_shape` 保持原语义（`1 包` = 驱动层一帧只交一个 BT_HDR）。

## 改动文件

| 文件 | 改动 |
|------|------|
| `codec-l2hc/src/main/cpp/l2hc_packet.h` | staged 分片头布局说明、`stream_mtu()`/`last_fragment_count()`、移除旧自分片常量 |
| `codec-l2hc/src/main/cpp/l2hc_packet.cpp` | 按 `stream_mtu` 预置每片 `0x01/0x00` 头并一次 enqueue；`l2hc_vendor` 不受影响 |
| `codec-l2hc/src/main/cpp/l2hc_interface.cpp` | `kPacingRoundNearest` 四舍五入 pacing；`l2hc_frame_frags` 遥测；`last_fragment_count()` |
| `codec-l2hc/src/main/cpp/l2hc_interface.h` | 导出 `last_fragment_count()` |
| `codec-l2hc/src/main/cpp/jni_l2hc.cpp` | 新增 `nativeLastFragmentCount` |
| `codec-l2hc/src/main/java/.../L2hcNative.java` | 声明 `nativeLastFragmentCount` |
| `codec-l2hc/src/main/java/.../L2hcSettingsQualityBridge.java` | 新增 `EXTRA_FRAGMENT_COUNT` |
| `codec-l2hc/src/main/java/.../L2hcFeature.java` | 状态广播带上分片数 |
| `app/src/main/java/.../MainActivity.java` | 「帧形状」显示栈分片数 |
| `codec-l2hc/src/test/cpp/l2hc_packet_test.cpp` | 新增多片重组、逐片头校验、640/960 在 mtu 672/1005/400 下的分片布局测试 |
| `README_CN.md`、`docs/packet-fragmentation-and-spatial-reassert-fix.md`、`docs/high-bitrate-driver-flow-control.md` | 文档更新/更正 |

## 真机验收

1. **640**：选 640 播放 2~3 分钟，「帧形状」应为
   `800 B / 1 包 · 栈分 2 片（每片带头），正确`（若 `stream_mtu ≥ 814` 则显示
   `1 片`，同样正确）。听感应明显更顺、无发毛/周期性断续。
   logcat：`l2hc_frame_frags a=2 b=802`、`l2hc_transport a≈1024 b=0`、
   `l2hc_queue_peak a 远小于 24 且 b 不增长`。
2. **960**：选 960 播放：左耳正常、**右耳噪声应消失**，两耳正常立体声；
   `l2hc_frame_frags a=2 b=1202`，`l2hc_transport` 的 `a` 接近 1024。
   - 若仍有断续：看 `l2hc_transport` 的 `b`（>0 说明链路吞吐不足，队列撞 24 护栏
     主动丢帧保连续）与 `l2hc_queue_peak` 的 `a`（贴近 24 即空口瓶颈），
     并确认 `l2hc_peer_link` 的位1=1（对端声明 3 Mbps EDR）。
   - 若右耳噪声仍在：把 `l2hc_peer_link`（`b`=stream_mtu）与 `l2hc_frame_frags`
     两行发回——若 `stream_mtu` 与 `a` 对不上（例如 `b` 不是 12+片长），说明该 ROM
     的 `PeerParams.mtu` 与 `stream_mtu` 含义不同，需要按实测调整分片边界。
3. **320 回归**：应显示 `400 B / 1 包 · 栈分 1 片（每片带头），正确`，听感无变化。
4. **空间音效**：开「头部跟踪」后再切 640/960 各听一遍；若 960 开空间音效时出现
   卡顿，先关空间音效对比，确认是否 Dolby 阶段额外延迟吃掉了 10 ms 预算
   （看 `l2hc_encode_time` 与 `l2hc_transport` 的 `a`）。
