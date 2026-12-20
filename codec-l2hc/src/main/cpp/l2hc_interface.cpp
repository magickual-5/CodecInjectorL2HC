// 作者：LostMyMind
// L2HC 源编码器接口，形状仿照 SSC：一个 bind() 包装 vendor 编码器并返回
// EncoderInterface；init/cleanup/send_frames 累积 PCM 并把包 enqueue。
// 这里不挂钩任何栈内部逻辑 —— 握手在它自己的独立模块里，bind 时安装。
//

#include "l2hc_interface.h"

#include <string.h>
#include <time.h>

#include "codec_object.h"
#include "l2hc_codec_info.h"
#include "l2hc_packet.h"
#include "l2hc_spatial.h"
#include "l2hc_vendor.h"
#include "port_api.h"

namespace l2hc {
namespace {

using port::info;
using port::Read;
using port::Enqueue;
using port::Allocate;

constexpr uint32_t kChannels = 2;
constexpr uint32_t kBits = 24;
constexpr uint32_t kBytesPerSample = kBits / 8;
constexpr uint32_t kIntervalMs = 10;

// 码率（kbps）。阶梯不是固定的，而是由*协商到的码率掩码*生成：
// 掩码的档位表见 l2hc_codec_info.h（bit4..bit11 = 96/144/192/256/320/528/640/960）。
// 耳机通告 0x0160 = {144,192,320}，所以阶梯就是 320/192/144。
//
// 为什么要绑在掩码上：线上宣告的码率字段是掩码，编码器必须落在掩码内。
// 之前编码器固定跑 960 kbps，而宣告的是 0x0160（最高 320 kbps）——
// 对方按 320 kbps 的解码器收到 960 kbps 的码流，只能出静音。
// 参考抓包（华为真机 / 小米真机，都有声）里，实际流恰好是掩码里的最高档
// 320 kbps：400 字节/帧，RTP 包 413 字节。
//
// 开发者档位：0 = 自适应（从阶梯最高档起步，遇 ACL 拥塞沿阶梯降档，
// 长时间干净后恢复），1/2/3/4 = 阶梯的第 1/2/3/4 档。
// 阶梯来自对方的掩码，所以开发者选项里的档位永远合法。
//
uint16_t g_ladder[kBitrateLadderSize];
uint32_t g_ladder_size = 0;

// 最近一次成功 emit 一帧的单调时刻（微秒，0=从未出帧）。
// 供 Java 判断采样率切换后 reconfig 是否自愈：若切完后持续有新帧，
// 说明音频已恢复，不必再走物理断连重连（后者中断 2-3 秒更慢）。
uint64_t g_last_emit_us = 0;

// 自适应（档位 0）调参。源每 slot 写 10 ms 帧；一次 AVDT_WriteReq 失败
// 意味着 ACL 写路径拥塞。持续失败就快速降档，长时间无失败才升一档。
//
constexpr uint32_t kAbrEvalMs = 1000;      // 每秒评估一次失败差值
constexpr uint32_t kAbrDownFails = 3;      // 窗口内 >=3 次失败 => 降档
constexpr uint32_t kAbrUpTicks = 30;       // 30 秒零失败才允许升档
constexpr uint64_t kAbrCooldownUs = 60ULL * 1000 * 1000;  // 降档后 60 秒冷却

// 固定高档位（>=528 kbps）的 ACL 拥塞护栏。
// 2026-12-19 真机回退：该护栏会让用户明确选的 960 在 ACL 抖动时自动掉到 320，
// 而用户反馈华为原版（无此护栏）在同码率下并不断续。说明降档比偶发丢帧更不可接受，
// 且 960/640 的断续另有根因（见 l2hc_packet.h 的分片头说明）。
// false = 固定档位完全不自动降档，用户选什么就跑什么；自适应档仍由 abr_evaluate 管理。
constexpr bool kHighTierGuard = false;
constexpr uint32_t kGuardMinKbps = 528;
constexpr uint32_t kGuardDownFails = kAbrDownFails * 2;  // 比自适应更保守
constexpr uint32_t kGuardSafeKbps = 320;                 // 声明档位里公认稳定档

// 阶梯没建起来（还没有协商结果）时的兜底：参考抓包的 320 kbps。
constexpr uint32_t kFallbackBitrate = 320;

// ---------------------------------------------------------------------------
// 发送队列水位护栏（驱动层）。
//
// 栈的 btif_a2dp_source_enqueue_callback() 一旦发现
//   fixed_queue_length(tx_audio_queue) + 1 > MAX_OUTPUT_A2DP_FRAME_QUEUE_SZ(28)
// 就把整队 28 帧全部 osi_free + flush（300 ms 音频瞬间消失，tx_queue_dropouts++）。
// 320 kbps（413 B/帧）时空口余量充足，队列长不起来；640/960 时每帧 813/1213 B，
// 一旦空口重传或被 Wi-Fi/2.4G 共存抢占，消费端（L2CAP 5 包窗口 / 控制器 ACL 配额）
// 落后于 100 帧/秒的生产端，队列就会一路涨到 28 然后整队清空 ——
// 听感正是「每几秒断一下」（640）或「几乎无法使用」（960）。
//
// 驱动层自己按水位限流。
//   - kTxQueueHardLimit：队列到这个深度就丢弃当前帧（推进 RTP 时间戳，让耳机做
//     10 ms 丢帧隐藏），栈的 enqueue 永远不越界，永远不会触发整队清空。
//   - kMaxDuePerTick：单次回调最多按墙钟补发 2 帧。注意绝不能因为队列深就
//     「每 tick 只发 1 帧」：本 ROM 音频 tick 实测约 92 次/秒，必须靠每隔若干
//     tick 的一次 2 帧补发才能维持 100 帧/秒；强行压到 1 帧/tick 会让 RTP 时钟
//     只有约 92 帧/秒，耳机 jitter buffer 每秒净流失约 80 ms，几秒后必然断音
//     （这正是 640 仍周期性断续的来源）。队列过深由硬上限护栏丢帧吸收。
// 阈值 24 给栈留 4 帧（40 ms）余量；默认 28。
constexpr uint32_t kTxQueueHardLimit = 24;
// 单次回调最多补发 2 帧（原为 4）。960 档一帧 1201 B、栈还要拆 2 片，
// 4 帧补发 = 8 个 AVDTP 写请求瞬时灌入，远超 bta_av 的 a2dp_list 缓冲。
constexpr uint32_t kMaxDuePerTick = 2;

// due 取整方式（640/960 平滑优化）。
// false = 历史行为：elapsed / 10ms 向下取整。本 ROM 约每 13 个 tick 有一次
//   19 ms 空档：当这个 19 ms 回调恰好赶上取整余数很小的周期时只补 1 帧
//   （19/10=1），耳机侧出现一次 19 ms 的帧间隔，随后某轮回调再补 2 帧追回；
//   对 10 ms 帧序列就是周期性的到达抖动（640 上表现为「发紧/一断一断」）。
// true = 四舍五入：19 ms 空档的 elapsed=19 ms → (19+5)/10=2 必补 2 帧，
//   帧间隔稳定在 9~11 ms；长期平均仍严格 100 帧/秒（时钟只按实际发出的
//   slot 数推进，不会漂移）。
constexpr bool kPacingRoundNearest = true;

// 用协商到的掩码重建阶梯。掩码为空时退回 320 kbps 一档。
void build_ladder(uint16_t mask) {
    g_ladder_size = static_cast<uint32_t>(bitrate_ladder(mask, g_ladder, kBitrateLadderSize));
    if (g_ladder_size == 0) {
        g_ladder[0] = static_cast<uint16_t>(kFallbackBitrate);
        g_ladder_size = 1;
    }
}

// ---------------------------------------------------------------------------
// 开发者选项的显示表。
//
// 显示集合 = 耳机声明的所有档位 + {320, 640, 960} 中未声明的固定档，去重。
// 声明档位按其在声明集合中的位置命名：最低=连接、最高=质量、中间=兼顾；
// 只有一档时叫连接质量，两档时无「兼顾」。未声明的固定档=超频档位。
// 第一项恒为自适应，起点取声明集合的最高档（不取超频档，避免默认就超频）。
//
// 显示表与 mode 一一对应：mode N 就是 display[N]，N 越大码率越高。
// 用户选超频档会真跑该值（承担对方解码器不支持而静音的风险，已确认）。
constexpr uint32_t kDisplayCapacity = 16;  // role+kbps 对数上限
uint32_t g_display[kDisplayCapacity][2];  // [i][0]=role, [i][1]=kbps
uint32_t g_display_size = 0;

// 固定的三个「知名档」，无论耳机是否声明都会出现在显示表里（未声明=超频）。
constexpr uint16_t kFixedTiers[] = {320, 640, 960};
constexpr size_t kFixedTierCount = sizeof(kFixedTiers) / sizeof(kFixedTiers[0]);

bool ladder_has(uint16_t kbps) {
    for (uint32_t i = 0; i < g_ladder_size; ++i)
        if (g_ladder[i] == kbps) return true;
    return false;
}

void add_display(uint32_t role, uint16_t kbps) {
    if (g_display_size >= kDisplayCapacity) return;
    // 第 0 项自适应不参与去重（它的 kbps 只是起点展示，与具体档位同值也保留）。
    // 具体档位之间按码率去重：原生档先加入，超频档因此自动被挡掉。
    for (uint32_t i = 1; i < g_display_size; ++i)
        if (g_display[i][1] == kbps) return;
    g_display[g_display_size][0] = role;
    g_display[g_display_size][1] = kbps;
    ++g_display_size;
}

void build_display() {
    g_display_size = 0;
    // 第 0 项恒为自适应，kbps 记声明集合最高档（自适应起点）。
    add_display(kRoleAdaptive, g_ladder_size ? g_ladder[0] : kFallbackBitrate);
    // g_ladder 从高到低；声明档位的角色按位置定。
    // 只有一档 → 连接质量；两档 → [最高=质量, 最低=连接]；
    // 三档及以上 → 最高=质量、最低=连接、中间=兼顾。
    const uint32_t n = g_ladder_size;
    for (uint32_t i = 0; i < n; ++i) {
        uint32_t role;
        if (n == 1) role = kRoleConnection;
        else if (i == 0) role = kRoleQuality;
        else if (i + 1 == n) role = kRoleConnection;
        else role = kRoleBalanced;
        add_display(role, g_ladder[i]);
    }
    // 固定档里未声明的补成超频档（从低到高，保证显示表整体码率递增）。
    for (size_t j = 0; j < kFixedTierCount; ++j) {
        if (!ladder_has(kFixedTiers[j]))
            add_display(kRoleOverclock, kFixedTiers[j]);
    }
    // 第 1 项起按 kbps 升序排列（第 0 项自适应固定不动）。
    // 简单插入排序，条目极少（<=16）。
    for (uint32_t i = 2; i < g_display_size; ++i) {
        for (uint32_t k = i; k > 1 && g_display[k][1] < g_display[k - 1][1]; --k) {
            uint32_t r = g_display[k][0], b = g_display[k][1];
            g_display[k][0] = g_display[k - 1][0];
            g_display[k][1] = g_display[k - 1][1];
            g_display[k - 1][0] = r;
            g_display[k - 1][1] = b;
        }
    }
}

uint32_t bitrate_for_mode(uint32_t mode) {
    if (g_display_size == 0) return kFallbackBitrate;
    uint32_t index = mode < g_display_size ? mode : g_display_size - 1;
    return g_display[index][1];
}

// 一个 10 ms 的 PCM 块，packed 24-bit 立体声。96 kHz 下是 960*2*3 = 5760
// 字节。kMaxFrameBytes 限制的是*压缩后*的帧，不是原始 PCM，
// 所以暂存缓冲单独按余量分配。
constexpr uint32_t kMaxPcmBytes = 960 * 2 * 3;
alignas(8) uint8_t pcm[kMaxPcmBytes + 64];
uint32_t pcm_fill;
// 手机端空间渲染工作缓冲：int32 Q8.23 立体声（与 SSC/AAC-ELD 的 Dolby 阶段输入格式一致）。
constexpr uint32_t kMaxSpatialFrames = 960;
alignas(8) int32_t spatial_pcm[kMaxSpatialFrames * 2];

// 手机端 Dolby 空间渲染（2026-12-20）：L2HC 读到的 PCM 是 packed 24-bit 小端立体声，
// 符号扩展成 int32 后正好落在 Q8.23 满幅（±2^23），交给 port::spatial() 阶段处理
// 再压回 24-bit。阶段未运行时（mode=0）零开销直接返回。
// 头部朝向由耳机 IMU 经 43/89 → PoseLink → NativeBridge.setYaw/setPitch 写入该阶段。
void spatialize_pcm(uint32_t frames) {
    if (frames == 0 || frames > kMaxSpatialFrames || !port::spatial().running()) return;
    const uint32_t samples = frames * 2;
    for (uint32_t i = 0; i < samples; ++i) {
        const uint8_t* b = pcm + i * 3;
        spatial_pcm[i] = static_cast<int32_t>(b[0]) |
                         (static_cast<int32_t>(b[1]) << 8) |
                         (static_cast<int32_t>(static_cast<int8_t>(b[2])) << 16);
    }
    port::spatial().process(spatial_pcm, frames);
    for (uint32_t i = 0; i < samples; ++i) {
        const int32_t v = spatial_pcm[i];
        uint8_t* b = pcm + i * 3;
        b[0] = static_cast<uint8_t>(v);
        b[1] = static_cast<uint8_t>(v >> 8);
        b[2] = static_cast<uint8_t>(v >> 16);
    }
}

Read read_pcm;
Enqueue enqueue;
Allocate allocate = nullptr;
Packetizer packets;
uint32_t sample_rate;
uint32_t frame_samples;
uint32_t block_bytes;
uint64_t previous_tick;
uint64_t pacing_clock;      // 单调发送时钟，不受栈 tick 抖动影响
uint32_t catchup_frames;    // 诊断：在补帧 tick 里发出的帧数
// 连续因瞬时错误跳过的帧数。旧代码把一次 enqueue 失败/编码失败直接置
// faulted=true，之后 send_frames() 每次都提前 return，整条流永久静音直到
// 下次 init/cleanup。高码率下 ACL 瞬时拥塞很常见，这会把「一次丢帧」放大成
// 「再也不出声」。现在只跳过当前帧、保持流活跃，成功出一帧即清零。
uint32_t skipped_frames;
bool faulted;               // 仅用于真正的接口契约破坏（read_pcm 返回超额）
uint32_t quality_mode = 0;  // 原子：由控制线程写
// 独立 App 直接按 kbps 指定的固定码率（0=未指定，走档位表/自适应）。
// 这是独立于显示表的权威值：显示表只在 init() 构建，若按「kbps -> mode 索引」
// 间接控制，表为空/未刷新时 mode 会被算成 0，直接退回自适应(320)。
uint32_t target_kbps = 0;   // 原子
// 自适应码率状态（仅档位 0）。active_bitrate 是编码器实际运行的速率，
// 也是 current_bitrate_bps() 上报的值。
uint32_t active_bitrate = kFallbackBitrate;  // 原子
uint32_t ladder_index = 0;                   // g_ladder 的索引
uint32_t abr_last_fail;                 // 上次评估时的 enqueue_fail() 快照
uint64_t abr_last_eval;                 // 上次评估的单调时间
uint32_t abr_clean_ticks;               // 连续无写失败的 1 秒窗口数
uint64_t abr_last_down;                 // 上次降档的时间
// 高档位护栏状态（单变量，仅 quality_mode != 0 时使用）。
uint32_t guard_last_fail;
uint64_t guard_last_eval;
bool guard_tripped = false;             // 本次会话是否已降档（不再回升）

uint64_t now_us() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000ULL +
           static_cast<uint64_t>(ts.tv_nsec) / 1000ULL;
}

// 周期性 pacing 遥测的帧计数（每 1024 帧打点一次）。
uint32_t raw_read_logs;
// 驱动层遥测（同一发送线程读写，无需原子）：
uint32_t tx_queue_len;        // 本 tick 开始时栈 tx_audio_queue 的长度（set_transmit_queue_length）
uint32_t tx_queue_high;       // 当前遥测窗口内见过的最大队列深度
uint32_t dropped_frames;      // 累计被水位护栏主动丢弃的帧数（时间戳仍推进）
uint64_t encode_us_total;     // 窗口内 vendor_encode 耗时合计（微秒）
uint32_t encode_us_samples;   // 窗口内编码次数
uint32_t max_encode_us;       // 窗口内单帧编码最大耗时（微秒）
uint32_t window_emitted;      // 本遥测窗口内实际发出的帧数
uint32_t window_dropped;      // 本遥测窗口内护栏主动丢弃的帧数

void reset() {
    pcm_fill = 0;
    previous_tick = 0;
    pacing_clock = 0;
    catchup_frames = 0;
    skipped_frames = 0;
    faulted = false;
    abr_last_eval = 0;
    abr_last_fail = 0;
    abr_clean_ticks = 0;
    abr_last_down = 0;
    guard_last_eval = 0;
    guard_last_fail = 0;
    guard_tripped = false;
    tx_queue_len = 0;
    tx_queue_high = 0;
    dropped_frames = 0;
    encode_us_total = 0;
    encode_us_samples = 0;
    max_encode_us = 0;
    window_emitted = 0;
    window_dropped = 0;
    packets.reset();
}

// 把一个码率应用到活编码器。由 init()、ABR tick 和 set_quality_mode() 调用。
// 在任何帧边界都安全：只有压缩帧长度变化，PCM 块大小和 MTU 不变。
//
void apply_bitrate(uint32_t kbps) {
    // 编码器还没初始化时（frame_samples == 0）不要去配置 vendor 编码器：
    // 那是 Java 层在建立连接前设置质量档位，采样率与帧长都还不完整，
    // vendor 会直接拒绝。init() 之后会用同样的码率正式配置一次。
    bool ok = (vendor_ready() && frame_samples != 0)
            ? vendor_configure(sample_rate, kBits, kChannels, frame_samples,
                               static_cast<int>(kbps))
            : true;
    if (ok) __atomic_store_n(&active_bitrate, kbps, __ATOMIC_RELAXED);
    // 诊断：a=请求码率, b=vendor so 内部读回码率（0=无读回）。两者不同不影响生效，
    // 但可用于确认 so 是否真的按高码率工作（华为 so 常回报量化后的值）。
    info("l2hc_bitrate", static_cast<int>(kbps), vendor_readback_bitrate());
}

// 拥塞事件累计：栈的 enqueue 失败（含整队 flush 后的连带失败）+ 驱动层护栏主动丢帧。
// 自适应档（mode 0）用它做升降档评估，否则护栏丢帧对 ABR 是不可见的。
uint32_t congestion_events() { return packets.enqueue_fail() + dropped_frames; }

// 自适应模式（0）：ACL 写路径拥塞时沿阶梯降档，长时间干净才升一档。
// 固定档位不受影响。
void abr_evaluate(uint64_t now) {
    const uint32_t mode = __atomic_load_n(&quality_mode, __ATOMIC_RELAXED);
    if (mode != 0) return;
    if (abr_last_eval == 0) {
        abr_last_eval = now;
        abr_last_fail = congestion_events();
        return;
    }
    if (now - abr_last_eval < kAbrEvalMs * 1000) return;
    const uint32_t fails = congestion_events();
    const uint32_t delta = fails >= abr_last_fail ? fails - abr_last_fail : 0;
    abr_last_eval = now;
    abr_last_fail = fails;
    if (delta >= kAbrDownFails) {
        abr_clean_ticks = 0;
        if (ladder_index + 1 < g_ladder_size) {
            ++ladder_index;
            abr_last_down = now;
            apply_bitrate(g_ladder[ladder_index]);
        }
    } else if (delta == 0) {
        if (++abr_clean_ticks >= kAbrUpTicks &&
            (now - abr_last_down) >= kAbrCooldownUs && ladder_index > 0) {
            --ladder_index;
            abr_clean_ticks = 0;
            apply_bitrate(g_ladder[ladder_index]);
        }
    } else {
        abr_clean_ticks = 0;  // 少量失败：保持，既不升也不降
    }
}

// 固定高档位护栏：只在 quality_mode != 0 且当前码率 >= kGuardMinKbps 时工作。
// 与 abr_evaluate() 用同一份 enqueue_fail 计数，但阈值翻倍、只降不升，
// 且一次会话只动作一次，避免 960<->320 来回震荡带来的更大听感破坏。
void guard_evaluate(uint64_t now) {
    if (!kHighTierGuard || guard_tripped) return;
    const uint32_t mode = __atomic_load_n(&quality_mode, __ATOMIC_RELAXED);
    if (mode == 0) return;  // 自适应走 abr_evaluate()，这里不重复
    const uint32_t current = __atomic_load_n(&active_bitrate, __ATOMIC_RELAXED);
    if (current < kGuardMinKbps) return;
    if (guard_last_eval == 0) {
        guard_last_eval = now;
        guard_last_fail = congestion_events();
        return;
    }
    if (now - guard_last_eval < 1000ULL * 1000) return;
    const uint32_t fails = congestion_events();
    const uint32_t delta = fails >= guard_last_fail ? fails - guard_last_fail : 0;
    guard_last_eval = now;
    guard_last_fail = fails;
    if (delta < kGuardDownFails) return;
    guard_tripped = true;
    // 目标档必须落在协商阶梯内，且不能高于声明档位的最高值。
    uint32_t target = kFallbackBitrate;
    for (uint32_t i = 0; i < g_ladder_size; ++i) {
        if (g_ladder[i] <= kGuardSafeKbps) { target = g_ladder[i]; break; }
    }
    info("l2hc_guard_down", static_cast<int>(current), static_cast<int>(target));
    apply_bitrate(target);
}

void cleanup() {
    spatial::on_stream_stop();
    vendor_close();
    read_pcm = nullptr;
    enqueue = nullptr;
    sample_rate = 0;
    reset();
}

uint32_t codec_rate(void* codec) {
    // 从解析出的 CIE 读单热 rate 掩码，而不是固定偏移。
    // select_codec() 现在把带框的配置（[0x0c][0x00][12字节CIE]）存进
    // kOta，让栈发出合法的 SET_CONFIGURATION；这会让 CIE 偏移 2 字节，
    // 于是字面的 kOta[8] 落在 codec-id 低字节（0x4c）上，
    // 它的 0x08 位被误读为 legacy 96k 掩码 —— 结果是编码器按 96 kHz 配置，
    // 而线上配置写的是 48 kHz。对方随后在约 4.5 秒时关闭码流。
    // parse() 会扫描 0xFF 标记，对带框和裸 12 字节布局都适用。
    //
    Info parsed;
    if (!codec || !parse(port::codec_object::field(codec, port::codec_object::kOta), &parsed))
        return 48000;
    // 按 CIE 单热掩码精确翻译 4 档（44100/48000/88200/96000）；
    // 不支持的位（如 0x01=32k）或解析失败回落到 48k。
    uint32_t rate = rate_from_mask(parsed.rate_mask);
    return rate ? rate : 48000;
}

// 协商到的码率掩码。它和采样率来自同一块 CIE —— 线上宣告什么，
// 编码器就必须在什么范围里跑。
uint16_t codec_bitrate_mask(void* codec) {
    if (!codec) return kDefaultBitrateMask;
    Info parsed;
    if (!parse(port::codec_object::field(codec, port::codec_object::kOta), &parsed))
        return kDefaultBitrateMask;
    return max_bitrate(parsed.bitrate) ? parsed.bitrate : kDefaultBitrateMask;
}

void init(const port::PeerParams* peer, void* codec, Read read, Enqueue write) {
    cleanup();
    if (!vendor_open()) return;
    sample_rate = codec_rate(codec);
    frame_samples = sample_rate >= 88200 ? 960 : 480;
    block_bytes = frame_samples * kChannels * kBytesPerSample;
    const uint16_t mtu = peer && peer->mtu >= 128 ? peer->mtu : 672;
    // 码率阶梯由协商到的掩码生成；显示表 = 声明档位 + 未声明的固定档(超频)。
    build_ladder(codec_bitrate_mask(codec));
    build_display();
    // 显式目标码率优先于档位表：App 选了 640 就永远是 640，
    // 不依赖显示表是否已构建、条目顺序如何。
    const uint32_t target = __atomic_load_n(&target_kbps, __ATOMIC_RELAXED);
    const uint32_t bitrate = target
            ? target
            : bitrate_for_mode(__atomic_load_n(&quality_mode, __ATOMIC_RELAXED));
    if (!vendor_configure(sample_rate, static_cast<int>(kBits), static_cast<int>(kChannels),
                          static_cast<int>(frame_samples), static_cast<int>(bitrate))) {
        cleanup();
        return;
    }
    read_pcm = read;
    enqueue = write;
    packets = Packetizer(mtu, allocate, write);
    // 华为原版空间音效：mode>=1 关闭本模块 Dolby，mode>=2 在码流开始前
    // 重发用户抓包得到的 Hiecho 命令帧。默认 mode=0 时是空操作。
    spatial::on_stream_start(sample_rate, frame_samples);
    port::note_l2hc_encoder_rate(sample_rate);
    // 每个会话从档位的基准速率起步；自适应沿最高档向下走，固定档原地不动。
    //
    ladder_index = 0;
    __atomic_store_n(&active_bitrate, bitrate, __ATOMIC_RELAXED);
    reset();
    info("l2hc_encoder_init", static_cast<int>(sample_rate), static_cast<int>(frame_samples));
    // 链路能力快照：a 位0=EDR(2 Mbps 物理层可用)、位1=对端声明 3 Mbps EDR；b=stream_mtu。
    // 640/960 kbps 在空口上需要 2-DH5 / 3-DH5：若位1为 0，链路只有 2 Mbps EDR，
    // 960 kbps（约 75% 占空比）在重传/共存下没有余量，这属于链路能力上限而非编码器问题。
    const int edr = (peer && peer->is_edr) ? 1 : 0;
    const int three_mbps = (peer && peer->supports_3mbps) ? 1 : 0;
    info("l2hc_peer_link", edr | (three_mbps << 1), static_cast<int>(mtu));
    // 协商结果单独打一行，便于核对「宣告的」与「实跑的」是否一致。
    info("l2hc_encoder_bitrate", static_cast<int>(bitrate),
         static_cast<int>(codec_bitrate_mask(codec)));
}

uint64_t interval_ms() { return kIntervalMs; }
int effective_frame_size() { return static_cast<int>(packets.capacity()); }

void send_frames(uint64_t /*timestamp_us*/) {
    // 现在按单调墙钟做 pacing；故意忽略栈的 timestamp 参数，
    // 因为它 19 ms 的抖动会造成欠载。
    if (!vendor_ready() || !read_pcm || !enqueue || faulted) return;
    if (block_bytes == 0 || block_bytes > sizeof(pcm)) return;

    // Android 17 的 A2DP enqueue tick 并不是稳定的 10 ms：实测约 92 次/秒，
    // 每约 13 个 tick 有一个 19 ms 的空档（logcat 与 btsnoop 一致）。
    // 因此每次回调发一帧只会得到约 92 帧/秒，而 RTP 每帧推进 480 采样 ->
    // 约 44.7k 采样/秒，低于对方的 48 kHz 时钟。
    // 这 7% 的缺口每隔几秒就把耳机 jitter buffer 抽空
    // （就是听到的「每 4 秒断一下」）。
    //
    // 改成按单调墙钟 pacing：每次回调按实际经过的 10 ms slot 数发帧。
    // 栈在漏掉的 tick 上没读，FMQ 里多缓冲的 PCM 正好拿来补上。
    // 由于 AudioTrack 是实时写入，这会精确收敛到 100 帧/秒 = 48 kHz，
    // 而且绝不会给没发出的音频推进 RTP。
    //
    const uint64_t now = now_us();
    if (pacing_clock == 0) pacing_clock = now;
    const uint64_t elapsed = now > pacing_clock ? now - pacing_clock : 0;
    const uint64_t slot = static_cast<uint64_t>(kIntervalMs) * 1000;
    uint32_t due = kPacingRoundNearest
            ? static_cast<uint32_t>((elapsed + slot / 2) / slot)
            : static_cast<uint32_t>(elapsed / slot);
    // 长时间停顿（AVRCP 暂停 / codec 重启）不能一口气倒出一堆陈旧帧。
    // 重新锚定到当前时刻，只发一帧新鲜帧。pacing_clock 回退一个 slot，
    // 循环末尾再按「已处理的 slot 数」统一推进，正好落到 now。
    if (elapsed > 100 * 1000) {
        pacing_clock = now > slot ? now - slot : 0;
        due = 1;
    }
    if (due == 0) return;
    if (due > kMaxDuePerTick) due = kMaxDuePerTick;  // 限制单次回调的补帧量
    // 注意：这里不要再加「队列偏高就只发 1 帧」的软限流。tick 只有约 92 次/秒，
    // 压到 1 帧/tick 等于把生产速率降到 92 帧/秒，RTP 时钟跟不上 100 帧/秒，
    // 耳机 jitter buffer 每秒净流失约 8 帧，几秒内必然抽空 → 周期性断音。
    // 队列堆积只能靠下面的硬上限（kTxQueueHardLimit）丢帧吸收。

    uint32_t emitted = 0;
    uint32_t dropped = 0;
    for (uint32_t i = 0; i < due; ++i) {
        if (pcm_fill < block_bytes) {
            const uint32_t want = block_bytes - pcm_fill;
            const uint32_t got = read_pcm(pcm + pcm_fill, want);
            if (got > want) {  // 绝不信任外部回调返回的计数
                faulted = true;
                return;
            }
            ++raw_read_logs;  // pacing 遥测的帧计数
            pcm_fill += got;
            if (pcm_fill < block_bytes) break;  // 真的短读：保留部分数据，不推进时钟
        }

        // 队列水位护栏：栈的 tx_audio_queue 已到安全上限，主动丢弃当前帧。
        // 时间戳照常推进（packets.skip），耳机看到 10 ms 缺口做隐藏；
        // 绝不喂到 28 让 enqueue_callback 把整队 28 帧清空（数百毫秒静音）。
        if (tx_queue_len + emitted >= kTxQueueHardLimit) {
            pcm_fill = 0;
            packets.skip(frame_samples);
            ++dropped;
            ++dropped_frames;
            ++window_dropped;
            continue;
        }

        // 手机端空间渲染：仅在 Dolby 阶段运行时转换（L2HC 链路不切 AAC）。
        spatialize_pcm(frame_samples);

        alignas(8) uint8_t out[kMaxFrameBytes];
        const uint64_t enc_begin = now_us();
        const int size = vendor_encode(pcm, block_bytes, out, sizeof(out));
        const uint32_t enc_us = static_cast<uint32_t>(now_us() - enc_begin);
        encode_us_total += enc_us;
        ++encode_us_samples;
        if (enc_us > max_encode_us) max_encode_us = enc_us;
        pcm_fill = 0;
        if (size <= 0) {
            // 偶发编码失败：只跳过这一帧，绝不让整条流永久静音。
            ++skipped_frames;
            if ((skipped_frames & 0x3f) == 1)
                info("l2hc_encode_error", size, static_cast<int>(skipped_frames));
            continue;
        }
        if (!packets.emit(out, static_cast<size_t>(size), block_bytes, frame_samples)) {
            // enqueue 失败 = ACL 瞬时拥塞。不调用 commit()（RTP 时钟不推进，
            // 下一帧仍按同一时刻发送，避免不可逆静音洞），但保持流活跃。
            ++skipped_frames;
            if ((skipped_frames & 0x3f) == 1)
                info("l2hc_emit_error", size, static_cast<int>(skipped_frames));
            continue;
        }
        // emit() 成功后才推进时间戳：整帧失败时 RTP 时钟不前进。
        packets.commit();
        skipped_frames = 0;  // 恢复出帧，清掉连续失败计数
        ++emitted;
        ++window_emitted;
        __atomic_store_n(&g_last_emit_us, now_us(), __ATOMIC_RELAXED);
    }

    // 按「已处理（发出或主动丢弃）的 slot 数」推进发送时钟：护栏丢掉的帧同样
    // 消耗了一个 10 ms slot（RTP 时间戳已推进）。若只按发出帧数推进，欠账会
    // 累积成下一轮追帧突发。PCM 短读提前 break 的 slot 不计入，下次回调再补。
    if (emitted || dropped) {
        pacing_clock += static_cast<uint64_t>(emitted + dropped) * slot;
        catchup_frames += (emitted > 1 ? emitted - 1 : 0);
        // 周期性 pacing/链路遥测：健康流收敛后 catchup 应接近零，
        // dropped 应为 0、tx_queue_high 应远小于 24。
        if ((raw_read_logs & 0x3ff) == 0) {
            info("pacing", static_cast<int>(emitted), static_cast<int>(catchup_frames));
            // a=最近一帧压缩长度(B), b=该帧交给栈的 BT_HDR 数(恒为 1；每片 L2HC 头由
            // packetizer 预置在 staged payload 里，见 l2hc_frame_frags)。
            // 640 档应约 800 B、960 档约 1200 B，且 b 恒为 1；
            // b>1 说明封包被切片，帧边界语义又坏了。
            info("l2hc_frame_shape", static_cast<int>(packets.last_frame_bytes()),
                 static_cast<int>(packets.last_packet_count()));
            // 分片布局：a=最近一帧被栈切出的 AVDTP 分片数、b=交给栈的 staged 长度(B)。
            // 320 档应 1 片（帧长+1）；640 档取决于 stream_mtu：≥814 时 1 片，低于则 2 片；
            // 960 档通常 2 片。每片开头由 packetizer 预置 0x01/0x00 头，
            // b = 帧长 + 分片数；若 a 异常增大说明协商 MTU 变小。
            info("l2hc_frame_frags", static_cast<int>(packets.last_fragment_count()),
                 static_cast<int>(packets.last_frame_bytes() +
                                  static_cast<uint32_t>(packets.last_fragment_count())));
            // 窗口内编码耗时：a=平均微秒/帧, b=最慢一帧。96 kHz 下 960 kbps 走
            // 编码库的 HighCost 路径，指令数比 320 高约 41%，用它判断是否逼近 10 ms 预算。
            const int avg_us = encode_us_samples
                    ? static_cast<int>(encode_us_total / encode_us_samples) : 0;
            info("l2hc_encode_time", avg_us, static_cast<int>(max_encode_us));
            // 传输速率：a=本窗口(约 1024 帧)实际发出的帧数, b=本窗口护栏主动丢弃的帧数。
            // 健康状态应为 a≈1024（≈100 帧/秒）、b=0。a 明显小于 1024 说明 tick 或
            // 编码/入队跟不上；b>0 说明空口消费慢于码率，队列撞到了 24 帧硬上限。
            info("l2hc_transport", static_cast<int>(window_emitted),
                 static_cast<int>(window_dropped));
            // 队列峰值：a=窗口内 tx_audio_queue 峰值, b=累计主动丢帧数。
            // 峰值长期贴近 24 ⇒ 空口/控制器吞吐低于码率，链路成为瓶颈；
            // 峰值接近 0 而仍有丢帧 ⇒ 时间戳/解码侧问题，另查。
            info("l2hc_queue_peak", static_cast<int>(tx_queue_high),
                 static_cast<int>(dropped_frames));
            window_emitted = 0;
            window_dropped = 0;
            tx_queue_high = tx_queue_len;
            encode_us_total = 0;
            encode_us_samples = 0;
            max_encode_us = 0;
        }
        // 自适应码率只在音频真正流动时起作用。
        abr_evaluate(now);
        guard_evaluate(now);
    }
}

void set_transmit_queue_length(size_t length) {
    // 栈在每个 10 ms tick 的 send_frames() 之前调用，传入 tx_audio_queue 当前长度。
    // 这是驱动层唯一的「消费端落后程度」反馈：拿它做水位限流（见 send_frames）。
    tx_queue_len = static_cast<uint32_t>(length);
    if (tx_queue_len > tx_queue_high) tx_queue_high = tx_queue_len;
}

const port::EncoderInterface kInterface{
    init, cleanup, reset, reset, interval_ms, effective_frame_size,
    send_frames, set_transmit_queue_length,
};

}  // namespace

void set_quality_mode(uint32_t mode) {
    // 显示表条目数可变（声明档 + 超频档），上限由容量约束；越界回自适应。
    const uint32_t safe = mode < kDisplayCapacity ? mode : 0U;
    __atomic_store_n(&quality_mode, safe, __ATOMIC_RELAXED);
    // 开发者选项的档位是「按表驱动」：清掉 App 的显式目标码率，避免覆盖用户这次选择。
    __atomic_store_n(&target_kbps, 0u, __ATOMIC_RELAXED);
    // 当流正在播放时，开发者选项的改动应当无需重连就能听到。
    // 重置自适应状态并立即应用新的基准速率；下次会话 init() 也会重新应用。
    //
    ladder_index = 0;
    abr_clean_ticks = 0;
    abr_last_down = 0;
    abr_last_eval = 0;
    // 用户主动换档 = 给高档位一次新的机会，清掉护栏的一次性降档标记。
    guard_tripped = false;
    guard_last_eval = 0;
    guard_last_fail = congestion_events();
    if (vendor_ready()) apply_bitrate(bitrate_for_mode(safe));
}

uint32_t target_bitrate_kbps() {
    return __atomic_load_n(&target_kbps, __ATOMIC_RELAXED);
}

void set_target_kbps(uint32_t kbps) {
    const uint32_t target = kbps;
    __atomic_store_n(&target_kbps, target, __ATOMIC_RELAXED);
    // 把档位表里的对应项同步成 quality_mode：固定档位必须非 0，
    // 否则 abr_evaluate()（只看 quality_mode==0）会把固定 640 当自适应降速。
    uint32_t mode = 0;
    if (target) {
        mode = 1;  // 兜底：非 0 即固定档
        for (uint32_t i = 1; i < g_display_size; ++i) {
            if (g_display[i][1] == target) { mode = i; break; }
        }
    }
    __atomic_store_n(&quality_mode, mode, __ATOMIC_RELAXED);
    ladder_index = 0;
    abr_clean_ticks = 0;
    abr_last_down = 0;
    abr_last_eval = 0;
    guard_tripped = false;
    guard_last_eval = 0;
    guard_last_fail = congestion_events();
    if (vendor_ready()) apply_bitrate(target ? target : bitrate_for_mode(mode));
    info("l2hc_target_kbps", static_cast<int>(target), static_cast<int>(mode));
}

int32_t current_bitrate_bps() {
    return static_cast<int32_t>(__atomic_load_n(&active_bitrate, __ATOMIC_RELAXED)) * 1000;
}

size_t bitrate_ladder_snapshot(uint16_t* out, size_t capacity) {
    const uint32_t n = g_ladder_size;
    const size_t count = n < capacity ? static_cast<size_t>(n) : capacity;
    if (out) {
        for (size_t i = 0; i < count; ++i) out[i] = g_ladder[i];
    }
    return count;
}

size_t display_entries_snapshot(uint32_t* out, size_t capacity) {
    const size_t count = g_display_size < capacity ? static_cast<size_t>(g_display_size) : capacity;
    for (size_t i = 0; i < count; ++i) {
        out[i * 2] = g_display[i][0];
        out[i * 2 + 1] = g_display[i][1];
    }
    return count;  // 项数；调用方按 2*count 读 uint32
}

uint32_t bitrate_for_display_mode(uint32_t mode) {
    if (g_display_size == 0) return kFallbackBitrate;
    uint32_t index = mode < g_display_size ? mode : g_display_size - 1;
    return g_display[index][1];
}

uint32_t active_bitrate_kbps() {
    return __atomic_load_n(&active_bitrate, __ATOMIC_RELAXED);
}

uint32_t active_readback_bitrate() {
    return static_cast<uint32_t>(vendor_readback_bitrate());
}

// 最近一帧的封包诊断：让界面能直接确认高码率帧是不是完整交给栈。
uint32_t last_frame_bytes() {
    return static_cast<uint32_t>(packets.last_frame_bytes());
}

uint32_t last_packet_count() {
    return packets.last_packet_count();
}

uint32_t last_fragment_count() {
    return packets.last_fragment_count();
}

// 距最近一帧输出的毫秒数；从未出帧返回 0xffffffff。
// Java 在采样率切换后轮询：数值持续很小说明 reconfig 已自愈，
// 长时间不回落说明栈停了 PCM 采集线程、需要物理重连兜底。
uint32_t ms_since_last_frame() {
    const uint64_t last = __atomic_load_n(&g_last_emit_us, __ATOMIC_RELAXED);
    if (last == 0) return 0xffffffffu;
    const uint64_t now = now_us();
    if (now <= last) return 0;
    const uint64_t delta_ms = (now - last) / 1000;
    return delta_ms > 0xffffffffull ? 0xffffffffu : static_cast<uint32_t>(delta_ms);
}

const port::EncoderInterface* bind(const port::StackApi& stack) {
    if (!stack.allocate || !vendor_open()) {
        info("l2hc_vendor_unavailable", 0, 0);
        return nullptr;
    }
    allocate = stack.allocate;
    return &kInterface;
}

}  // namespace l2hc
