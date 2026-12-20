// 作者：WorkBuddy
#pragma once

// 华为空间音频接入层（2026-12-20 改为手机端渲染）。
//
// 背景：耳机端「独立空间音频」固件只在 AAC 链路上启用；L2HC 下写 0x18 回读成功却没有
// 声场/头随动，而 App 原地把 L2HC 切到 AAC 在本 ROM 上会让 A2DP 写路径冻结（耳机无声）。
// 因此 L2HC 链路不再切 codec，改由手机端完成空间渲染：
//   1. mode>=1 时在 L2HC 编码前调用本模块的 Dolby Spatializer 阶段
//      （与 SSC/AAC-ELD 共用 port::spatial()，编码线程内做 Q8.23 双耳渲染）；
//   2. 头姿来自耳机 IMU：App 通过 SPP 43/88 使能、43/89 读取四元数，再经 PoseLink
//      送到蓝牙进程 NativeBridge.setYaw/setPitch → 本阶段 set_yaw/set_pitch；
//   3. 耳机端 0x18 空间模式保持关闭，避免耳机固件与手机端二次渲染。
// mode: 0=关（无任何开销，不启动 Dolby 阶段）, 1=头部跟踪, 2=固定声场。
#include <stddef.h>
#include <stdint.h>

namespace l2hc {
namespace spatial {

// 进程启动时调用一次（在 codec bind、Hiecho hook 安装之后）。
void install();

// 每次 L2HC 会话 init() 成功后调用：mode>=1 时启动 Dolby 阶段（96000/960 或 48000/480）。
void on_stream_start(uint32_t sample_rate, size_t frame_samples);

// 会话 cleanup() 时调用：停止 Dolby 阶段并清掉活动流状态。
void on_stream_stop();

// 当前模式（0/1/2），供诊断。
int mode();

// 运行时切换模式（界面开关调用）：更新内存并立即启动/停止 Dolby 阶段，同时写回 persist
// 属性供下次启动恢复。mode>=2 时顺带重读 Hiecho 抓包帧属性。返回实际生效的模式。
int set_mode(int mode);

}  // namespace spatial
}  // namespace l2hc
