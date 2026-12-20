// 作者：LostMyMind
#include "l2hc_packet.h"

#include <string.h>

namespace l2hc {

Packetizer::Packetizer(uint16_t mtu, Allocate allocate, Enqueue enqueue)
    : allocate_(allocate), enqueue_(enqueue) {
    // 预留 12 字节给栈自己的 RTP 头（AVDTP media 路径会写），
    // 再加上我们自己 stage 的 1 字节 L2HC payload 头。
    // 绝不能把 RTP 头写进发出的 payload：栈已经加了一个，
    // 两个 RTP 头会让对方在约 32 帧后 ABORT。
    const size_t reserve = kRtpHeaderSize + kPayloadHeaderSize;
    size_t limit = mtu > reserve ? mtu - reserve : 128;
    if (limit > kMaxFrameBytes) limit = kMaxFrameBytes;
    if (limit > kPayloadMax - kPayloadHeaderSize) limit = kPayloadMax - kPayloadHeaderSize;
    // 只用于 effective_frame_size()；值必须与历史一致（mtu - 13），不惊动 MTU 协商。
    mtu_capacity_ = limit;
    // 栈分片的真实预算：PeerParams.mtu 就是 bta_av 的 stream_mtu（已扣掉 12B RTP 头），
    // bta_av_data_path 会把交给它的 payload 按 stream_mtu 切成多个 RTP 兼容分片。
    stream_mtu_ = mtu < 16 ? 16 : static_cast<size_t>(mtu);
    // 一帧多片时会多出 (片数-1) 字节的续片头，按最保守的单片余量留出上限。
    frame_capacity_ = kMaxFrameBytes < kPayloadMax - kPayloadHeaderSize
                              ? kMaxFrameBytes
                              : kPayloadMax - kPayloadHeaderSize;
}

// 构造并交给栈一个媒体包。包所有权始终归 enqueue 回调（成功失败都一样），
// 失败时下一次调用会重新分配，绝不复用已经交出去的指针。
//
// staged payload 按 stream_mtu 对齐：
//   第 0 片：[0x01][帧前 mtu-1 字节]                （正好 mtu 字节）
//   第 k 片：[0x00][后续 mtu-1 字节]                 （最后一片可短）
// 栈的 bta_av_data_path 按 stream_mtu 逐片切字节并各加 12B RTP 头：
// 共享 timestamp、仅最后一片置 marker；由于每个边界都已放好 L2HC 头，
// 对方收到的每一片都以正确 payload 头开头，整帧无误码。
bool Packetizer::emit(const uint8_t* frame, size_t size, uint32_t pcm_bytes,
                      uint32_t frame_samples) {
    if (!allocate_ || !enqueue_ || !frame || size == 0 || size > kMaxFrameBytes) return false;
    const size_t per_fragment = stream_mtu_ - kPayloadHeaderSize;
    if (per_fragment == 0) {
        ++enqueue_fail_;
        return false;
    }
    const size_t fragments = (size + per_fragment - 1) / per_fragment;
    const size_t staged_len = size + fragments;  // 每片 1 字节 L2HC payload 头
    if (staged_len > kPayloadMax) {
        // 缓冲区放不下：整帧失败，不推进 RTP 时钟。
        ++enqueue_fail_;
        return false;
    }

    auto* packet = static_cast<BtHdr*>(allocate_(kBufferBytes));
    if (!packet) {
        ++enqueue_fail_;
        return false;
    }
    memset(packet, 0, sizeof(BtHdr) + kMediaOffset);
    // 发出的 payload 只有 L2HC 分片（每片自带 1 字节头）。AVDTP media 路径
    // 把 12 字节 RTP 头写进预留区；这里若再写 RTP，空中会出现两个 80 60 头。
    packet->len = static_cast<uint16_t>(staged_len);
    packet->offset = kMediaOffset;
    packet->layer_specific = 0;
    auto* data = reinterpret_cast<uint8_t*>(packet + 1);
    // A2DP_GetPacketTimestamp 从包头部读时间戳。
    memcpy(data, &timestamp_, sizeof(timestamp_));

    uint8_t* staged = data + kMediaOffset;
    size_t out = 0;
    size_t in = 0;
    for (size_t i = 0; i < fragments; ++i) {
        staged[out++] = (i == 0) ? 0x01 : 0x00;
        const size_t remain = size - in;
        const size_t take = remain > per_fragment ? per_fragment : remain;
        memcpy(staged + out, frame + in, take);
        out += take;
        in += take;
    }

    last_frame_bytes_ = size;
    last_fragment_count_ = static_cast<uint32_t>(fragments);
    last_packet_count_ = 0;
    uint32_t before = enqueue_ok_;
    if (!enqueue_(packet, 1, pcm_bytes)) {
        ++enqueue_fail_;
        return false;
    }
    ++enqueue_ok_;
    last_packet_count_ = static_cast<uint32_t>(enqueue_ok_ - before);
    pending_samples_ = frame_samples;
    return true;
}

}  // namespace l2hc
