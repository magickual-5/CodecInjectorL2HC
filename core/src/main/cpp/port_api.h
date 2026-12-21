#pragma once

#include <stddef.h>
#include <stdint.h>

#include "codec_plugin.h"
#include "dolby_hal_stage.h"

namespace port {

// Module log line (tag CodecInjector, "stage=module event=...").
void info(const char* event, int a, int b);

// The Dolby Spatializer stage, shared by all codecs: started and stopped by a codec's encoder,
// switched and steered from Java.
DolbyHalStage& spatial();

// 通用 rate 上报：只记录 PCM 速率，不再触发 HAL 会话重建（SSC/AAC-ELD 走这条）。
void note_encoder_rate(uint32_t rate);

// A2DP 发包存活检测：AVDT_WriteReqOpt 返回成功的累计次数，以及距最近一次成功
// 发包的毫秒数（从未成功返回 0x7fffffff）。codec 切换后用它判断流是否真的
// 恢复：不依赖 A2dpService.isA2dpPlaying（ROM 冻结时它仍可能报 true）。
unsigned long write_ok_count();
int ms_since_last_write();

// aidl bypass 诊断：状态 1=符号安装 2=BL 解码安装 -1 禁用 -2 不可用 -3 hook 失败，
// 以及 hook 函数被调用总次数（0 表示目标未命中/未被调用）。
int aidl_bypass_status();
unsigned long aidl_bypass_calls();

// L2HC 是否参与当前 codec 选择（默认 true）。用户请求 AAC 时置 false：
// L2HC 槽位优先级 1200000 高于框架写偏好的 HIGHEST(1000000)，仅靠偏好无法
// 切到 AAC；置 false 后 L2HC 的 select_codec 返回失败，栈改选 AAC。
// 仍保留 L2HC 的本地 SEP 能力构建（is_capability=true 不跳过）。
bool l2hc_select_allowed();
void set_l2hc_select_allowed(bool allowed);
// L2HC 专用：记录速率并置 pending，触发 HAL 会话重建（见 docs/l2hc-isolation-plan.md）。
void note_l2hc_encoder_rate(uint32_t rate);

// Sample-rate preference from the developer option, written by the codec's JNI
// nativeSetRate96k(). 48000 or 96000. Read by codec_info routing so the
// advertised config rate always matches the CIE/encoder rate (no 48k/96k split).
void note_preferred_rate(uint32_t rate);
uint32_t preferred_rate();

// 内联 hook 辅助函数，是对 LSPosed 在 native_init 时提供的 hook 函数的薄封装。
// 暴露出来是为了让 codec 的可选子功能（例如华为 Hiecho 握手）能用与核心层
// 相同的机制安装自己的 hook。target -> replacement，蹦床返回到 *backup。
//
using HookFn = int (*)(void*, void*, void**);
using UnhookFn = int (*)(void*);
int add_hook(void* target, void* replacement, void** backup);
int remove_hook(void* target);

}  // namespace port

// Defined by the app: the codecs the module adds, in order.
void port_codecs(const port::CodecPlugin* const** codecs, size_t* count);
