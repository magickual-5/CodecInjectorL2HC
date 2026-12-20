// 作者：WorkBuddy
// L2HC 封包层的主机测试：按 stream_mtu 预置每片 L2HC payload 头、时间戳提交语义、
// 高码率帧容量。不依赖 Android / 蓝牙栈，分配与 enqueue 都用桩函数模拟。

#include "l2hc_packet.h"

#include <cassert>
#include <cstring>

using namespace l2hc;

namespace {

struct Sink {
    int enqueue_calls = 0;
    int fail_first_n = 0;
    int sent_bytes = 0;
    uint32_t last_timestamp = 0;
    uint32_t last_len = 0;
    uint8_t last_payload[kBufferBytes] = {0};
};

Sink* g_sink = nullptr;

void* fake_alloc(size_t) {
    static uint8_t storage[sizeof(port::BtHdr) + kBufferBytes];
    memset(storage, 0, sizeof(storage));
    return storage;
}

bool fake_enqueue(port::BtHdr* hdr, size_t, uint32_t) {
    assert(g_sink != nullptr);
    ++g_sink->enqueue_calls;
    auto* data = reinterpret_cast<uint8_t*>(hdr + 1);
    memcpy(&g_sink->last_timestamp, data, sizeof(g_sink->last_timestamp));
    if (g_sink->enqueue_calls <= g_sink->fail_first_n) return false;
    g_sink->last_len = hdr->len;
    memcpy(g_sink->last_payload, data + kMediaOffset, hdr->len);
    g_sink->sent_bytes += hdr->len;
    return true;
}

// 按栈（bta_av_data_path）的方式把 staged payload 按 stream_mtu 切片，
// 校验每片开头是 L2HC payload 头（首片 0x01、续片 0x00）并重组成原始编码帧。
void assert_staged_matches(const Sink& sink, const uint8_t* frame, size_t size, size_t mtu) {
    // staged 长度 = 帧长 + 片数；栈的分片数 = ceil(staged_len / mtu)。
    const size_t staged_len = sink.last_len;
    assert(staged_len > size);
    const size_t fragments = staged_len - size;
    assert(fragments >= 1);
    assert((staged_len + mtu - 1) / mtu == fragments);

    uint8_t rebuilt[kMaxFrameBytes];
    size_t built = 0;
    for (size_t i = 0; i < fragments; ++i) {
        const size_t offset = i * mtu;
        const size_t frag_len = (staged_len - offset > mtu) ? mtu : (staged_len - offset);
        const uint8_t* frag = sink.last_payload + offset;
        assert(frag_len >= 1 && frag_len <= mtu);
        assert(frag[0] == (i == 0 ? 0x01 : 0x00));
        memcpy(rebuilt + built, frag + 1, frag_len - 1);
        built += frag_len - 1;
    }
    assert(built == size);
    assert(memcmp(rebuilt, frame, size) == 0);
}

}  // namespace

int main() {
    // 960 kbps @ 10 ms = 1200 B，必须装得下（原来 1400 余量太小）。
    static_assert(1200 <= kMaxFrameBytes, "960 kbps frame must fit");
    static_assert(kMaxFrameBytes < kPayloadMax, "frame buffer must fit stack packet");

    uint8_t frame[kMaxFrameBytes];
    for (size_t i = 0; i < sizeof(frame); ++i) frame[i] = static_cast<uint8_t>(i * 7 + 3);

    // 1) 960 kbps 1200 B 在 mtu 672：一帧仍只 enqueue 一个 BT_HDR，
    //    staged = [01][671B][00][529B]（1202 B），栈按 stream_mtu=672 切成 2 片，
    //    每片开头都是正确的 L2HC payload 头；重组后与编码帧逐字节一致。
    Sink sink1;
    g_sink = &sink1;
    Packetizer p1(672, fake_alloc, fake_enqueue);
    assert(p1.capacity() > 0 && p1.capacity() < 1200);  // effective_frame_size 仍是 mtu-13
    assert(p1.frame_capacity() >= 1200);
    assert(p1.stream_mtu() == 672);
    assert(p1.emit(frame, 1200, 5760, 960));
    assert(sink1.enqueue_calls == 1);
    assert(sink1.last_len == 1202);
    assert(sink1.last_payload[0] == 0x01);
    assert(sink1.last_payload[1] == frame[0]);
    assert(sink1.last_payload[672] == 0x00);
    assert(sink1.last_payload[673] == frame[671]);
    assert_staged_matches(sink1, frame, 1200, 672);
    assert(p1.enqueue_ok() == 1 && p1.enqueue_fail() == 0);
    assert(p1.last_packet_count() == 1 && p1.last_frame_bytes() == 1200);
    assert(p1.last_fragment_count() == 2);
    // emit() 不推进时间戳，必须显式 commit()。
    assert(sink1.last_timestamp == 0);
    p1.commit();
    assert(p1.emit(frame, 4, 5760, 960));
    assert(sink1.last_timestamp == 960);
    assert(sink1.last_len == 5);  // 单碎片：[01][4B]
    assert(p1.last_fragment_count() == 1);

    // 2) 640 kbps 800 B：mtu 672 时切 2 片（671 + 129），mtu 1005 时单片。
    {
        Sink sink;
        g_sink = &sink;
        Packetizer p(672, fake_alloc, fake_enqueue);
        assert(p.emit(frame, 800, 5760, 960));
        assert(sink.last_len == 802);
        assert(p.last_fragment_count() == 2);
        assert_staged_matches(sink, frame, 800, 672);
    }
    {
        Sink sink;
        g_sink = &sink;
        Packetizer p(1005, fake_alloc, fake_enqueue);
        assert(p.emit(frame, 800, 5760, 960));
        assert(sink.last_len == 801);  // [01][800B]，单片
        assert(sink.last_payload[0] == 0x01);
        assert(p.last_fragment_count() == 1);
        assert_staged_matches(sink, frame, 800, 1005);
    }

    // 3) 320 kbps 400 B：mtu 672 下恒单片，行为与历史完全一致。
    {
        Sink sink;
        g_sink = &sink;
        Packetizer p(672, fake_alloc, fake_enqueue);
        assert(p.emit(frame, 400, 5760, 960));
        assert(sink.last_len == 401);
        assert(sink.last_payload[0] == 0x01);
        assert(memcmp(sink.last_payload + 1, frame, 400) == 0);
        assert(p.last_fragment_count() == 1);
    }

    // 4) 连续分片：mtu 400 时 1200 B 帧切成 4 片（399*3 + 3），
    //    每片开头依次 01/00/00/00，staged 长度 = 1200 + 4 = 1204。
    {
        Sink sink;
        g_sink = &sink;
        Packetizer p(400, fake_alloc, fake_enqueue);
        assert(p.emit(frame, 1200, 5760, 960));
        assert(p.last_fragment_count() == 4);
        assert(sink.last_len == 1204);
        assert_staged_matches(sink, frame, 1200, 400);
    }

    // 5) enqueue 失败：一帧只尝试一次（不重发），整帧失败且不推进时间戳。
    {
        Sink sink;
        sink.fail_first_n = 1;
        g_sink = &sink;
        Packetizer p(672, fake_alloc, fake_enqueue);
        assert(!p.emit(frame, 1200, 5760, 960));
        assert(sink.enqueue_calls == 1);
        assert(p.enqueue_fail() == 1 && p.enqueue_ok() == 0);
        assert(p.last_packet_count() == 0);
        p.commit();  // 空操作
        assert(sink.last_timestamp == 0);
        assert(p.emit(frame, 4, 5760, 960));
        assert(sink.last_timestamp == 0);  // 失败帧没有消耗时间戳
    }

    // 6) 超过帧上限必须整帧拒绝（不分配、不入队、不推进时间戳）。
    {
        Sink sink;
        g_sink = &sink;
        Packetizer p(672, fake_alloc, fake_enqueue);
        assert(p.frame_capacity() < 4096);
        uint8_t huge[kMaxFrameBytes + 16];
        memset(huge, 0x5a, sizeof(huge));
        assert(!p.emit(huge, sizeof(huge), 5760, 960));
        assert(sink.enqueue_calls == 0);
        // 超限帧在参数校验阶段直接拒绝，不是一次 enqueue 失败。
        assert(p.enqueue_fail() == 0);
    }

    // 7) 水位护栏主动丢弃（skip）：不分配、不入队，但推进 RTP 时间戳并计数；
    //    最近一帧诊断值保持上一次真正发出的帧不变；skip 后 commit 是空操作。
    {
        Sink sink;
        g_sink = &sink;
        Packetizer p(672, fake_alloc, fake_enqueue);
        assert(p.emit(frame, 1200, 5760, 960));
        p.commit();
        assert(sink.enqueue_calls == 1 && sink.last_timestamp == 0);
        p.skip(960);
        assert(sink.enqueue_calls == 1);  // 未再入队
        assert(p.skipped() == 1);
        assert(p.last_frame_bytes() == 1200);
        assert(p.last_packet_count() == 1);
        assert(p.last_fragment_count() == 2);
        p.commit();  // pending_samples_ 已清零：时间戳不再重复推进
        assert(p.emit(frame, 4, 5760, 960));
        // 第一帧 commit 后时钟=960，skip 再推进 960 -> 下一帧时间戳 1920：
        // 丢弃的那一帧同样占了一个 10 ms 时间槽。
        assert(sink.last_timestamp == 1920);
        assert(sink.enqueue_calls == 2);
        p.reset();
        assert(p.skipped() == 0);
        assert(p.last_fragment_count() == 0);
    }

    g_sink = nullptr;
    return 0;
}
