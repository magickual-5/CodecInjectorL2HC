// 作者：LostMyMind
// 华为 L2HC 作为核心 codec 插件：codec 信息与协商在
// l2hc_codec_info / l2hc_codec_state 里，华为自家的编码器在 bind 时从
// libl2hcV2.so 加载（l2hc_vendor / l2hc_interface / l2hc_packet）。
//
// 码流与华为手机逐字节一致，因为用的是同一个私有库。包走栈的原生
// enqueue 回调（不直连发送）：RTP 头由栈构建、AVDT 由栈驱动，
// 这正是链路状态机能保持完好的原因。
// AVDTP, which is what keeps the link state machine intact.

#include "l2hc_codec.h"

#include <string.h>

#include "l2c_echo_hook.h"
#include "l2hc_codec_info.h"
#include "l2hc_spatial.h"
#include "l2hc_codec_state.h"
#include "l2hc_codec_table.h"
#include "l2hc_interface.h"
#include "port_api.h"

namespace l2hc {
namespace {

port::EncoderInterface observed_encoder{};

bool bind_encoder(const port::StackApi& stack) {
    // 在协商前装好 Hiecho audio-SDP 握手。耳机只有在这次交换后才在
    // GET_CAPABILITIES 里声明 L2HC；没有它，codec 虽能注册却永远不会被选中
    // （对方只提供 AAC）。失败不致命：codec 照样 bind。
    // 失败不致命：codec 照样 bind。
    echo::install(stack);
    // 华为原版空间音效：读系统属性决定是否透传 / 重发抓包命令。
    // 默认 mode=0，完全不介入；属性缺失或非法帧只记日志，不影响 codec bind。
    spatial::install();

    const port::EncoderInterface* encoder = bind(stack);
    if (!encoder) {
        port::info("l2hc_encoder_unavailable", 0, 0);
        return false;
    }
    observed_encoder = *encoder;
    port::info("l2hc_encoder_bound", 0, 0);
    return true;
}

bool source_valid(const uint8_t* codec) { return supports_profile(codec); }

bool init_capability(uint8_t* capability) {
    // 栈把原始 SEP capability 缓冲区交给插件，对 vendor codec 不会自动加上
    // A2DP Media Codec IE 头 —— 这得由插件自己做。抓到的 SEP 元素是
    //
    //   0C 00 | FF 7D 02 00 00 37 4C 02 10 01 60
    //   LOSC   media  codec-specific（12 字节）
    // 只写 12 个 codec 字节会让元素少 2 字节，对方按错误偏移解析 codec 块：
    // SET_CONFIGURATION 仍能成功（那个 CIE 由 make_config 构造、栈会正确加框），
    // 但通告出去的 SEP 与实际配置对不上。
    // correctly) but the advertised SEP never matched what was configured.
    capability[0] = 0x0c;  // LOSC：后面跟随的字节数
    capability[1] = 0x00;  // 媒体类型：音频
    // 栈把这个 SEP 块原样当作 SET_CONFIGURATION 发出。它必须是合法已选配置，
    // 不能是那个让对方在开流约 32 帧后 ABORT 的 capability 占位符
    // （rate 0x08、bitrate 0）。这副耳机有声抓包用的是 rate 0x04（48 kHz）/ 0x0160。
    //
    make_config_cie(capability + 2);
    return true;
}

const port::EncoderInterface* get_encoder() { return &observed_encoder; }

// 空操作。packetizer 现在自己写完整的 legacy 布局：
//   [RTP 预留 12][payload 头 1][codec 帧]
// 且 BT_HDR.offset 已含 payload 头。在这版 ROM 上，通用 build-header 回调
// 在 RTP 字节写入之前就跑了，所以它插的 `frames` 字节被覆盖 / 在空中落为 0。
// legacy port 直接在包缓冲里写：首分片 0x01、续片 0x00，这正是对方期望的。
//
// 这正是对方期望的。
bool build_header(const uint8_t*, port::BtHdr* packet, uint16_t) {
    return packet != nullptr;
}

// L2HC 时间戳从包数据头部的 4 字节字段读取，packetizer 用递增的帧时间戳填充它。
//
bool packet_timestamp(const uint8_t*, const uint8_t* data, uint32_t* timestamp) {
    memcpy(timestamp, data, sizeof(*timestamp));
    return true;
}

// CodecPlugin::make_config 适配器。核心把活的 A2dpCodecConfig 对象交给我们；
// requested_rate_for() 从中读取框架请求的采样率（开发者选项「蓝牙音频采样率」
// 下拉把 AOSP SAMPLE_RATE 位写进 kUser+8），判据与 select_codec() 完全一致，
// 保证选中的 CIE 和线上 SET_CONFIGURATION 永远一致。
//
bool make_config_adapter(const void* codec, const uint8_t* peer, uint8_t* result) {
    if (!port::l2hc_select_allowed()) return false;
    const uint32_t want_hz = requested_rate_for(codec);
    // 把最终判据同步给 core 的 codec_info 路由，让 cfg 报出的采样率与
    // 这里生成的 CIE 严格一致；无请求/不支持值回落到 48k。
    port::note_preferred_rate(want_hz ? want_hz : 48000);
    return make_config_for_rate(peer, result, want_hz);
}

const port::CodecPlugin kPlugin{
    "L2HC",
    kIndex,
    UINT64_C(0x0000004c37027dff),  // 0xff | vendor << 8 | codec << 24
    1200000,  // 对方提供 L2HC 时，优先级高于旧 codec
    make_codec_table,
    bind_encoder,
    is_l2hc,
    source_valid,
    init_capability,
    get_encoder,
    build_header,
    packet_timestamp,
    make_config_adapter,
    true,  // needs_start_handle_fix: 仅 L2HC 需要 START 句柄重试修复
};
}  // namespace

const port::CodecPlugin* plugin() { return &kPlugin; }

}  // namespace l2hc
