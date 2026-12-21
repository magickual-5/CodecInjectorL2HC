// 作者：LostMyMind
#include <jni.h>

#include "l2c_echo_hook.h"
#include "l2hc_codec_state.h"
#include "l2hc_interface.h"
#include "l2hc_spatial.h"
#include "port_api.h"

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetQualityMode(JNIEnv*, jclass,
                                                                            jint mode) {
    l2hc::set_quality_mode(static_cast<uint32_t>(mode));
    port::info("l2hc_quality_mode", mode, 0);
}

// 独立 App 直接按 kbps 指定固定码率（0=自适应）。绕开显示表 mode 索引，
// 选 640 就一定是 640，不受显示表是否构建/顺序影响。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetTargetKbps(JNIEnv*, jclass,
                                                                          jint kbps) {
    l2hc::set_target_kbps(kbps > 0 ? static_cast<uint32_t>(kbps) : 0u);
    port::info("l2hc_target_kbps_applied", kbps, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeTargetKbps(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::target_bitrate_kbps());
}

// 华为原版空间音效开关：0=不介入 1=透传（禁本模块 Dolby）2=透传+起流重发命令帧。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetSpatialMode(JNIEnv*, jclass,
                                                                            jint mode) {
    l2hc::spatial::set_mode(static_cast<int>(mode));
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetEchoEnabled(JNIEnv*, jclass,
                                                                            jboolean enabled) {
    l2hc::echo::set_enabled(enabled == JNI_TRUE);
    port::info("l2hc_echo_enabled", enabled == JNI_TRUE, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetRateHz(JNIEnv*, jclass,
                                                                       jint hz) {
    const uint32_t rate = hz > 0 ? static_cast<uint32_t>(hz) : 0;
    l2hc::set_rate_preference(rate);
    // 读回 native 归一化后的偏好（非法 Hz 已被 set_rate_preference 归 0），
    // 让 codec_info 路由的 cfg 与 CIE/encoder 用同一个值，杜绝分裂。
    // 0（未设置）时用 48k 兜底，与 make_config_for_rate 的兜底一致。
    const uint32_t normalized = l2hc::preferred_rate();
    port::note_preferred_rate(normalized ? normalized : 48000);
    port::info("l2hc_rate_hz_pref", static_cast<int>(normalized), 0);
}

// 最近一次协商读到的栈显式速率请求（kUser+8 原值）：
// 0=无请求、2=显式48k、8=显式96k、10=48|96 掩码。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeLastRateRequest(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::last_rate_request_value());
}

// 协商出的码率阶梯（kbps，从高到低）。开发者选项用它显示每个档位的真实值。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jintArray JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeBitrateLadder(JNIEnv* env, jclass) {
    uint16_t kbps[8] = {0};
    const size_t n = l2hc::bitrate_ladder_snapshot(kbps, 8);
    jintArray out = env->NewIntArray(static_cast<jsize>(n));
    if (!out) return nullptr;
    jint values[8];
    for (size_t i = 0; i < n; ++i) values[i] = static_cast<jint>(kbps[i]);
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(n), values);
    return out;
}

// 开发者选项的显示档位表：扁平数组 [role0, kbps0, role1, kbps1, ...]。
// role 见 l2hc_interface.h 的 DisplayRole；kbps 是该档真实码率。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jintArray JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeDisplayEntries(JNIEnv* env, jclass) {
    // 每项 2 个 uint32（role, kbps），容量 16 项 => 需要 32 个 uint32。
    // 原来只开了 pairs[16]，当显示表条目数达到 9 项（满掩码 8 档 + 自适应）
    // 时会写越界踩栈，直接破坏返回的数组甚至崩掉蓝牙进程。
    uint32_t pairs[32];
    const size_t n = l2hc::display_entries_snapshot(pairs, 16);
    jintArray out = env->NewIntArray(static_cast<jsize>(n * 2));
    if (!out) return nullptr;
    env->SetIntArrayRegion(out, 0, static_cast<jsize>(n * 2),
                           reinterpret_cast<const jint*>(pairs));
    return out;
}

// 当前自适应实际码率（kbps），0 表示还没有起流。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeActiveBitrateKbps(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::active_bitrate_kbps());
}

// 编码器 so 最近一次 GetParam 读回的码率（诊断用）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeReadbackBitrateKbps(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::active_readback_bitrate());
}

// 距最近一帧输出的毫秒数（0xffffffff=从未出帧）。采样率切换后用来判断
// reconfig 是否让音频恢复；数值持续很小即可跳过物理重连。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeMsSinceLastFrame(JNIEnv*, jclass) {
    const uint32_t ms = l2hc::ms_since_last_frame();
    return static_cast<jint>(ms > 0x7fffffffu ? 0x7fffffff : ms);
}

// 最近一帧的封包诊断：压缩帧长度(B) 与交给栈的媒体包数。
// 老版 native 库没有这两个符号时 Java 侧用 try/catch 兜底，不影响主状态。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeLastFrameBytes(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::last_frame_bytes());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeLastPacketCount(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::last_packet_count());
}

// 最近一帧按 stream_mtu 切出的 AVDTP 分片数（每片已预置 0x01/0x00 L2HC 头）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeLastFragmentCount(JNIEnv*, jclass) {
    return static_cast<jint>(l2hc::last_fragment_count());
}

// A2DP 发包存活检测（任意 codec 通用）：AVDT_WriteReqOpt 成功累计次数与距最近一次
// 成功发包的毫秒数。codec 切换后用它判断流是否真的恢复；ROM 冻结时 A2dpService 的
// isA2dpPlaying 仍可能报 true，但写路径没有包。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jlong JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeWriteReqCount(JNIEnv*, jclass) {
    return static_cast<jlong>(port::write_ok_count());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeMsSinceLastWrite(JNIEnv*, jclass) {
    return static_cast<jint>(port::ms_since_last_write());
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jint JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeAidlBypassState(JNIEnv*, jclass) {
    return static_cast<jint>(port::aidl_bypass_status());
}

// 用户请求 AAC 时临时让 L2HC 不参与 codec 选择（true=允许，默认）。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeSetL2hcSelectable(
        JNIEnv*, jclass, jboolean allowed) {
    port::set_l2hc_select_allowed(allowed == JNI_TRUE);
    port::info("l2hc_selectable", allowed == JNI_TRUE, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jlong JNICALL
Java_io_github_wxxsfxyzm_codecinjector_l2hc_L2hcNative_nativeAidlHookCalls(JNIEnv*, jclass) {
    return static_cast<jlong>(port::aidl_bypass_calls());
}
