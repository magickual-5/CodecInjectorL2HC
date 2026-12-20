// 作者：LostMyMind
#pragma once

// 序列化后的 L2HC 源会话：把栈给的 packed 24-bit PCM 累积成编码块，
// 驱动华为的 libl2hcV2 编码器，并通过 L2HC packetizer 把每帧交给栈的
// enqueue 回调。全插件共用一个会话，和 SSC、AAC-ELD 一样
// （栈同一时刻只跑一个源编码器）。

#include "a2dp_types.h"
#include "codec_plugin.h"

namespace l2hc {

// 绑定 vendor 编码器，返回栈使用的八槽接口。
// 当 libl2hcV2.so 或其入口点不可用时返回 nullptr。
const port::EncoderInterface* bind(const port::StackApi& stack);

// 来自开发者选项的码率档位：0 自适应（从 960 kbps 起，遇 ACL 拥塞沿
// 960/640/320/192 阶梯降档），1/2/3/4 固定 960/640/320/192 kbps。
// 对正在播放的流立即生效，下次编码器初始化也生效。
void set_quality_mode(uint32_t mode);
// 独立 App 直接按 kbps 指定固定码率（0=恢复自适应/档位表驱动）。
// 不再经「显示档位表 -> mode 索引」间接映射：显示表只在 init() 里构建，
// 未起流或重连窗口内表为空时，按 mode 映射会把 640/960 误落到 0（自适应=320），
// 表现就是「选任何档都锁死 320」。显式目标码率是独立于显示表的权威值，
// init() 和热切换都优先使用它，跨重连/进程重启保持。
void set_target_kbps(uint32_t kbps);
// 当前显式目标码率（0=未指定，走自适应/档位表）。
uint32_t target_bitrate_kbps();
// 当前码率（bps），由 codec table 上报。
int32_t current_bitrate_bps();

// 协商出的码率阶梯快照（kbps，从高到低），供开发者选项显示真实档位值。
// 返回写入的元素个数，最多写 capacity 个。
size_t bitrate_ladder_snapshot(uint16_t* out, size_t capacity);
// 当前自适应实际码率（kbps）。
uint32_t active_bitrate_kbps();
// 编码器 so 最近一次 GetParam 读回的码率（kbps，0=无读回）。
// 与 active_bitrate_kbps() 一起显示，可判断 so 是否真的接受了高码率。
uint32_t active_readback_bitrate();
// 距最近一帧输出的毫秒数；从未出帧返回 0xffffffff。
// 用于判断采样率切换后 reconfig 是否让音频恢复（帧持续输出）。
uint32_t ms_since_last_frame();
// 最近一帧诊断：压缩帧字节数、该帧交给栈的 BT_HDR 数（恒为 1）、
// 按 stream_mtu 切出的 AVDTP 分片数（每片自带 L2HC payload 头）。
// 界面用它确认 640/960 是否真的以完整帧发送、分片是否由栈正确切开。
uint32_t last_frame_bytes();
uint32_t last_packet_count();
uint32_t last_fragment_count();

// 开发者选项的显示档位角色。显示表由「耳机声明的档位 + 固定 320/640/960
// 中未声明的超频档」去重后生成，角色由档位在声明集合里的位置决定。
enum DisplayRole : uint32_t {
    kRoleAdaptive = 0,       // 自适应（mode 0，始终第一项）
    kRoleConnection = 1,     // 偏重连接质量（声明档位里最低的）
    kRoleBalanced = 2,       // 兼顾音频和连接质量（声明档位的中间项）
    kRoleQuality = 3,        // 偏重音频质量（声明档位里最高的）
    kRoleOverclock = 4,      // 超频档位（耳机未声明的固定 320/640/960）
};
// 显示表快照：成对写入 (role, kbps)，第一项恒为 (kRoleAdaptive, 最高档 kbps)。
// 返回写入的*项数*（role/kbps 对），最多 capacity 对。Settings 用同一张表渲染，
// 蓝牙侧 mode 直接索引它，保证显示与生效码率一一对应。
size_t display_entries_snapshot(uint32_t* out, size_t capacity);
// 显示表第 mode 项的 kbps（mode 0 = 自适应，返回自适应起点码率）。
uint32_t bitrate_for_display_mode(uint32_t mode);

}  // namespace l2hc
