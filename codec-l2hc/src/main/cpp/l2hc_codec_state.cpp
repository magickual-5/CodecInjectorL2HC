// 作者：LostMyMind
// L2HC codec-object 状态：设置栈在协商和上报码流时读取的配置块。
// 对象本身由核心层构造并注册。布局沿用 SSC/AAC-ELD；只有 codec 信息
// （华为单热 rate 掩码、大端码率）是 L2HC 特有的。
//

#include "l2hc_codec_state.h"

#include <string.h>

#include "codec_object.h"
#include "l2hc_codec_info.h"
#include "port_api.h"

namespace l2hc {
using namespace port::codec_object;

namespace {

// 框架没有显式请求速率时使用的采样率偏好（Hz，作用与原作者 SSC uhq_preferred
// 相同）。0=从未设置（Java 首次连接会按耳机声明的最高档初始化）；
// 44100/48000/88200/96000=用户设定，一直沿用。框架的每连接 kUser 请求始终优先。
uint32_t preferred_rate_hz = 0;

// 最近一次协商读到的框架显式速率请求（kUser+8 原值）。
// Java 层据此判断采样率变化是否来自用户在开发者选项下拉的显式选择：
// 只有显式 48k/96k（2/8）才写回持久化偏好；掩码(0x0A)/无请求(0)一律跳过，
// 避免把协商瞬态或非用户发起的 48k 误写回偏好（12-09 回退 48k 的根因）。
uint32_t last_rate_request = 0;

void set_audio(void* object, size_t offset, uint32_t rates) {
    port::codec_object::set_audio(object, offset, kIndex, rates, kBits24, kStereo);
}

void set_info(uint8_t* target, const uint8_t* source, size_t size) {
    port::codec_object::set_info(target, source, size);
}

}  // namespace

// 有 external linkage，供 jni_l2hc.cpp 调用（故不能放在上面的匿名 namespace 里）。
uint32_t last_rate_request_value() {
    return __atomic_load_n(&last_rate_request, __ATOMIC_RELAXED);
}

bool init_codec(void* object) {
    uint8_t capability[kInfoSize];
    make_capability(capability);
    set_audio(object, kLocal, kRate48k | kRate96k);
    set_info(field(object, kOta), capability, kInfoSize);
    return true;
}

// 把耳机 CIE 的单热 rate 掩码翻译成栈侧 BluetoothCodecConfig 采样率位，
// 只登记编码器真正支持的 4 档；192k/32k 等不支持值自然被排除。
static uint32_t stack_rates_from_peer(const uint8_t* peer) {
    Info info;
    if (!peer || !parse(peer, &info)) return kRate48k;
    uint32_t rates = 0;
    const uint32_t hz = rate_from_mask(info.rate_mask);
    if (hz == 44100) rates = kRate44100;
    else if (hz == 48000) rates = kRate48k;
    else if (hz == 88200) rates = kRate88200;
    else if (hz == 96000) rates = kRate96k;
    // 多位置位时按实际声明逐位登记（正常单热只有一位）。
    if (info.rate_mask & kRate44100Mask) rates |= kRate44100;
    if (info.rate_mask & kRate48kMask) rates |= kRate48k;
    if (info.rate_mask & kRate88200Mask) rates |= kRate88200;
    if (info.rate_mask & kRate96kMask) rates |= kRate96k;
    return rates ? rates : kRate48k;
}

bool set_peer_capability(void* object, const uint8_t* peer) {
    if (!supports_profile(peer)) return false;
    uint32_t rates = stack_rates_from_peer(peer);
    set_audio(object, kLocal, rates);
    set_audio(object, kSelectable, rates);
    set_info(field(object, kPeerCapability), peer, kInfoSize);
    return true;
}

uint8_t select_codec(void* object, const uint8_t* peer, bool is_capability,
                     uint8_t* selected) {
    // 用户请求切 AAC 时 Java 把 L2HC 临时置为不参与选择（槽位优先级 1200000
    // 高于框架偏好的 HIGHEST，栈只看优先级会永远选回 L2HC）。仅跳过配置选择
    // （is_capability=false），本地 SEP 能力仍正常构建，切回 L2HC 不受影响。
    if (!is_capability && !port::l2hc_select_allowed()) {
        port::info("l2hc_select_skipped", 0, 0);
        return kBadCodec;
    }
    uint8_t config[kInfoSize];

    // 采样率选择仿照原作者的 SSC UHQ hook
    // （ssc_codec_state.cpp::select_ssc_codec）：当开发者选项采样率下拉变化时，
    // 框架把用户请求的速率写进 kUser+8。显式 96 kHz 请求选 96 kHz；显式 48 kHz
    // 请求选 48 kHz；没有请求时回退到持久化偏好。把判据放在协商路径里，
    // 系统下拉与 L2HC 码流就会一起重协商，无需手动重连。
    //
    // and the L2HC stream renegotiate together, with no manual reconnect.
    const uint32_t want_hz = requested_rate_for(object);
    // a=栈写入 kUser+8 的请求（SAMPLE_RATE 位：1=44.1k/2=48k/4=88.2k/8=96k），
    // b=最终采用的 Hz。192k(0x10) 等不支持值在 requested_rate_for 里被过滤为 0。
    port::info("l2hc_rate_select", static_cast<int>(get_u32(object, kUser + 8)),
               static_cast<int>(want_hz));
    if (!make_config_for_rate(peer, config, want_hz))
        return is_capability ? kUnsupported : kBadCodec;

    Info chosen;
    if (!parse(config, &chosen)) return kUnsupported;
    // 音频字段的 rates 用栈的编码；CIE 里带的是华为单热掩码。
    // 把选中的 CIE rate 翻译成字段值。
    uint32_t rates = 0;
    if (chosen.rate_mask & kRate44100Mask) rates |= kRate44100;
    if (chosen.rate_mask & kRate48kMask) rates |= kRate48k;
    if (chosen.rate_mask & kRate88200Mask) rates |= kRate88200;
    if (chosen.rate_mask & kRate96kMask) rates |= kRate96k;
    if (!rates) rates = kRate48k;

    // 交给栈的 A2DP vendor codec 信息需要 AVDTP service-capability  framing：
    // [0]=LOSC（后面 CIE 的字节数），[1]=媒体类型，然后是 make_config() 的 12 字节 CIE。
    // 没有这 2 字节前缀，A2DP_VendorCodecGetCodecId 会读到 [codec_info+7]
    // （这里是 0x02、0x04），而不是 0x4c37 codec id，于是栈认不出 L2HC，
    // 在 SET_CONFIGURATION 里发出空的 MEDIA_CODEC。
    // init_capability() 已经为本地 SEP 写了完全相同的前缀。
    uint8_t framed[kInfoSize + 2] = {0};
    framed[0] = 0x0c;   // LOSC：后面跟 12 字节 CIE
    framed[1] = 0x00;   // 媒体类型：音频
    memcpy(framed + 2, config, kInfoSize);
    set_info(selected, framed, sizeof(framed));
    set_info(field(object, kOta), framed, sizeof(framed));
    set_info(field(object, kPeerConfig), peer, kInfoSize);
    set_audio(object, kCurrent, rates);
    return kSuccess;
}

void set_rate_preference(uint32_t hz) {
    // 只接受编码器支持的 4 档；其它值（含 0 之外的非法值）视为未设置。
    if (hz != 44100 && hz != 48000 && hz != 88200 && hz != 96000) hz = 0;
    __atomic_store_n(&preferred_rate_hz, hz, __ATOMIC_RELAXED);
}

uint32_t preferred_rate() {
    return __atomic_load_n(&preferred_rate_hz, __ATOMIC_RELAXED);
}

uint32_t requested_rate_for(const void* object) {
    // 无显式请求时回落到持久化偏好（Hz；0=未设置，调用方用默认 48k）。
    uint32_t want_hz = __atomic_load_n(&preferred_rate_hz, __ATOMIC_RELAXED);
    uint32_t requested = 0;
    if (object) {
        requested = get_u32(object, kUser + 8);
        // 记录本次协商栈实际写入的显式请求，供 Java 判定是否为用户下拉选择。
        __atomic_store_n(&last_rate_request, requested, __ATOMIC_RELAXED);
        // kUser+8 是 AOSP SAMPLE_RATE 位；只认编码器支持的 4 档，
        // 192k(0x10)/32k(0x20)/掩码(0x0A) 等一律当无请求处理。
        if (requested == kRate44100) want_hz = 44100;
        else if (requested == kRate48k) want_hz = 48000;
        else if (requested == kRate88200) want_hz = 88200;
        else if (requested == kRate96k) want_hz = 96000;
    }
    return want_hz;
}

}  // namespace l2hc
