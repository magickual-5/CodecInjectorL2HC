// 作者：LostMyMind
#pragma once

// 华为 L2HC 媒体包：每个 AVDTP 媒体包负载开头是 1 字节 L2HC payload 头
// （帧计数：本包开始一个新帧 = 0x01，续片 = 0x00），后面跟编码帧的该分片数据。
// 线上布局：[RTP 12][payload 头 1][帧分片]
//
// 超过 stream_mtu 的编码帧由栈按「RTP 兼容」方式分片（共享 timestamp、
// 仅最后一片置 marker bit），但栈只按 stream_mtu 切字节，不会给续片补
// L2HC payload 头。直接交一整帧时，第二片开头是帧数据而不是 0x00：
// 耳机把首字节当成头解析，帧尾（右声道/高频残差）整体错位 →
// 960 左耳正常右耳电流声、640 在低 MTU 下断续/发毛。
//
// 因此本模块在交给栈之前就按 stream_mtu 对齐 staged payload：
//   [0x01][帧 0 .. mtu-2][0x00][帧 mtu-1 .. 2*mtu-3][0x00]...
// 栈随后按 mtu 切出的每一片都恰好以正确的 L2HC 头开头、长度不超 mtu，
// 驱动层仍是一帧只 enqueue 一个 BT_HDR（不会出现半帧送达）。

#include <stddef.h>
#include <stdint.h>

#include "a2dp_types.h"

namespace l2hc {

using port::Allocate;
using port::BtHdr;
using port::Enqueue;

constexpr size_t kBufferBytes = 0x1010;
constexpr uint16_t kMediaOffset = 23;  // BT_HDR + 给 AVDTP/RTP 头预留的空间
constexpr size_t kRtpHeaderSize = 12;
constexpr size_t kPayloadHeaderSize = 1;
// 96 kHz / 24-bit / 960 kbps 的 10 ms 帧是 1200 B；2048 给 vendor 的帧头
// 和码率抖动留出余量。kBufferBytes(0x1010) 扣掉 BT_HDR/kMediaOffset 后
// 约 4081 B 可用，2048 帧即使分成多片也远小于上限。
constexpr size_t kMaxFrameBytes = 2048;
constexpr size_t kPayloadMax = kBufferBytes - sizeof(BtHdr) - kMediaOffset;

// 在栈缓冲里构造包并交给 enqueue 回调，包所有权归回调所有。
// 一帧只构造一个 BT_HDR：内部已经按 stream_mtu 预置了每片的 L2HC payload 头，
// 栈负责把它们切成多个 RTP 兼容的 AVDTP 媒体包。
class Packetizer {
public:
    Packetizer() = default;
    Packetizer(uint16_t mtu, Allocate allocate, Enqueue enqueue);
    // effective_frame_size() 用这个值：必须始终是协商 MTU 减去 RTP/头预留，
    // 不能随封包策略变化，否则会惊动栈重新协商 MTU。
    size_t capacity() const { return mtu_capacity_; }
    // 单个编码帧的最大字节数（帧本身，不含每片 1 字节头与 RTP 头）。
    size_t frame_capacity() const { return frame_capacity_; }
    // 栈做分片时使用的 stream_mtu（= 编码器 init 拿到的 PeerParams.mtu）。
    size_t stream_mtu() const { return stream_mtu_; }
    uint32_t enqueue_ok() const { return enqueue_ok_; }
    uint32_t enqueue_fail() const { return enqueue_fail_; }
    // 最近一帧诊断：压缩帧长度(B)、本帧交给栈的 BT_HDR 数（恒为 1）、
    // 按 stream_mtu 切出的 AVDTP 分片数（320 档 1 片；640/960 低 MTU 时 2 片）。
    size_t last_frame_bytes() const { return last_frame_bytes_; }
    uint32_t last_packet_count() const { return last_packet_count_; }
    uint32_t last_fragment_count() const { return last_fragment_count_; }
    // 驱动层主动丢弃的帧数（tx 队列水位护栏触发；时间戳仍推进，由耳机做丢帧隐藏）。
    uint32_t skipped() const { return skipped_; }

    // 把一个编码帧交给栈；帧为空、超出容量或 enqueue 失败时返回 false。
    // 成功时**不**推进时间戳；调用方必须在整帧成功后调用 commit()。
    bool emit(const uint8_t* frame, size_t size, uint32_t pcm_bytes, uint32_t frame_samples);
    // 仅在 emit() 成功后调用：按该帧的采样数推进时间戳。
    void commit() { timestamp_ += pending_samples_; pending_samples_ = 0; }
    // 主动丢弃一帧（链路/队列拥塞时的降级）：不分配、不入队，但推进 RTP 时间戳，
    // 让接收端看到一个 10 ms 时间缺口并做丢帧隐藏，而不是让栈清空整队、
    // 造成数百毫秒的断音。与 commit() 一样只在帧边界调用。
    // 最近一帧诊断值保持「最近一次真正发出的帧」不变。
    void skip(uint32_t frame_samples) {
        pending_samples_ = 0;
        timestamp_ += frame_samples;
        ++skipped_;
    }
    void reset() {
        timestamp_ = 0;
        pending_samples_ = 0;
        last_frame_bytes_ = 0;
        last_packet_count_ = 0;
        last_fragment_count_ = 0;
        skipped_ = 0;
    }

private:
    Allocate allocate_ = nullptr;
    Enqueue enqueue_ = nullptr;
    size_t stream_mtu_ = 0;
    size_t mtu_capacity_ = 0;
    size_t frame_capacity_ = 0;
    uint32_t timestamp_ = 0;
    uint32_t pending_samples_ = 0;  // emit() 成功但尚未 commit() 的帧采样数
    uint32_t enqueue_ok_ = 0;
    uint32_t enqueue_fail_ = 0;
    size_t last_frame_bytes_ = 0;
    uint32_t last_packet_count_ = 0;
    uint32_t last_fragment_count_ = 0;
    uint32_t skipped_ = 0;
};

}  // namespace l2hc
