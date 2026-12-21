// Bluetooth stack adapter: resolves the stack by symbol name when libbluetooth_jni.so loads, adds
// the registered vendor codecs to A2DP codec initialization and vendor dispatch, and restarts the
// audio HAL software session when a codec's PCM rate changes.

#include "port_api.h"

#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <stdint.h>
#include <string.h>
#include <sys/system_properties.h>
#include <time.h>
#include <unistd.h>

#include "elf_symbols.h"
#include "registration.h"
#include "vendor_dispatch.h"

namespace port {
namespace {
using Hook = int (*)(void*, void*, void**);
using Unhook = int (*)(void*);
using Init = bool (*)(void*);
using Supports = bool (*)(int32_t);
using Construct = void (*)(void*, int32_t, bool);
using BaseConstruct = void (*)(void*, int32_t, uint64_t, const void*, int32_t);
using BaseDestroy = void (*)(void*);
using SizedDelete = void (*)(void*, size_t);
using IsSupported = bool (*)(void*, int32_t);
using CodecInfo = bool (*)(int32_t, void*, uint8_t*, void*);
// A2dpCodecConfigExt::setCodecConfig(const uint8_t* peer, bool is_cap, uint8_t* result)
using SetCodecConfig = bool (*)(void*, const uint8_t*, bool, uint8_t*);
constexpr char kImage[] = "/apex/com.android.bt/lib64/libbluetooth_jni.so";
Hook hook;
Unhook unhook;
void* init_backup;
void* supports_backup;
void* construct_backup;
void* vendor_index_backup;
void* vendor_valid_backup;
void* vendor_init_backup;
void* vendor_encoder_backup;
void* generic_encoder_backup;
void* codec_info_hidl_backup;
void* codec_info_aidl_backup;
void* set_codec_config_backup;
void* start_req_backup;
void* scb_by_hdl_backup;
void* write_req_backup;
void* header_backup;
void* timestamp_backup;
void* is_aidl_enabled_backup;
uintptr_t image_base;
uint32_t aidl_bypass_hits;
uint32_t aidl_other_calls;
uint32_t aidl_hook_calls;
int aidl_bypass_state;   // 0=未尝试 1=符号安装 2=BL解码安装 -1=被禁用 -2=不可用 -3=hook失败
// MIUI reconfig 私有分支 gate 的 is_aidl_enabled() 调用点返回地址（绝对地址）。
// 安装前扫描 libbluetooth_jni 的所有 BL 调用，用指令形状定位 gate，按 ROM 版本自适应；
// 扫描失败时退回静态候选偏移。
constexpr size_t kMaxAidlGateLrs = 8;
uintptr_t aidl_gate_lrs[kMaxAidlGateLrs];
uint32_t aidl_gate_lr_count;
bool l2hc_select_allowed_flag = true;
BaseConstruct base_construct;
BaseDestroy base_destroy;
SizedDelete sized_delete;
IsSupported is_supported;
unsigned int supports_logs;
unsigned int factory_answer_logs;
unsigned int vendor_logs;
unsigned int start_fix_logs;
unsigned int write_req_logs;
unsigned long write_req_calls;   // total AVDT_WriteReqOpt invocations
unsigned long write_req_ok;      // invocations returning 0
unsigned long write_req_bad;     // invocations returning non-zero
uint64_t write_req_ok_last_ms;   // monotonic ms of the last successful write (0 = never)
bool l2hc_encoder_active;
DolbyHalStage stage;

uint64_t monotonic_ms() {
    struct timespec ts {};
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return static_cast<uint64_t>(ts.tv_sec) * 1000ULL
            + static_cast<uint64_t>(ts.tv_nsec) / 1000000ULL;
}

bool logs_left(unsigned int* counter) {
    return __atomic_fetch_add(counter, 1U, __ATOMIC_RELAXED) < 32U;
}

bool original_init(void* codecs) { return reinterpret_cast<Init>(init_backup)(codecs); }
bool original_supports(int32_t index) {
    bool result = reinterpret_cast<Supports>(supports_backup)(index);
    if (codec_for_index(index) && logs_left(&supports_logs)) info("provider_supports", result, index);
    return result;
}
void original_construct(void* object, int32_t index, bool source) {
    reinterpret_cast<Construct>(construct_backup)(object, index, source);
}
void construct_base(void* object, const CodecPlugin& codec) {
    // libc++ short string holding the codec name.
    struct ShortString { uint8_t bytes[24]; } name{};
    const size_t length = strnlen(codec.name, sizeof(name.bytes) - 2);
    name.bytes[0] = static_cast<uint8_t>(length * 2);
    memcpy(name.bytes + 1, codec.name, length);
    memset(object, 0, kCodecObjectSize);
    base_construct(object, codec.index, codec.codec_id, &name, codec.priority);
    info("codec_constructed", codec.index, 0);
}
void destroy_base(void* object) { base_destroy(object); }
void free_object(void* object, size_t size) { sized_delete(object, size); }

// Single-variable switch for the HAL software-session restart (grab: Q6 restore).
// Re-enabled 2026-12-11 22:56 after the framework route fix exposed the datapath as the
// last blocker (see docs/q6-restore-plan.md). Flip to false to fully disable.
constexpr bool kSessionRestartOn = true;   // 2026-12-14 §5.19：回退全关兜底实验。采样率切换需 session_restart 重建 HAL session 才能让 port rate 跟随新 rate，关掉会导致声音加快/减慢（48→96 锁 48k）。

// PR review R2: 把 START 句柄修复与 HAL 会话重建限制在声明需要的 codec。
// false = 恢复改动前的全局行为（任意注册 codec 都会触发）。见 docs/l2hc-isolation-plan.md。
constexpr bool kIsolateL2hcHooks = true;

// Audio HAL software session restart on a PCM rate change / codec switch. When the stack
// reconfigures the active stream MIUI prints "Ignore calling startSession()" and only
// ends the old offload session; the new A2DP_SOFTWARE_ENCODING_DATAPATH session is never
// started, so no PCM reaches our encoder. setup_codec only sends the new PCM config as an
// update, which this HAL drops for software sessions ("ReportAudioConfigChanged invalid
// non-a2dpConfig type"), so the reopened output keeps the old rate (96k PCM into a 48k
// encoder sounds an octave low, the reverse plays fast). A fresh session carries the right
// config, so after setup_codec the session is ended and started again. The same restart
// covers a codec switch between a registered (software encoded) and a built-in (offloaded)
// codec; on the way back to AAC the stack skips start_session so audio falls back to speaker.
using SessionCall = void (*)();
using SetupCodec = bool (*)(const void*);
void* setup_codec_backup;
void* start_session_backup;
void* end_session_backup;
uint32_t encoder_rate;       // rate reported by the last codec encoder init
bool encoder_rate_pending;   // that init precedes the next setup_codec
uint32_t g_preferred_rate;   // developer-option sample-rate preference (48k/96k)
uint32_t configured_rate;    // rate of the last setup_codec, 0 when not a registered codec
uint32_t session_rate;       // rate the running HAL session was started with, 0 when unknown
bool session_started;
bool session_registered;     // the running session was started for a registered codec

void observe_start_session() {
    reinterpret_cast<SessionCall>(start_session_backup)();
    session_started = true;
    session_rate = configured_rate;
    session_registered = configured_rate != 0;
}
void observe_end_session() {
    reinterpret_cast<SessionCall>(end_session_backup)();
    session_started = false;
    session_rate = 0;
}
bool observe_setup_codec(const void* config) {
    bool result = reinterpret_cast<SetupCodec>(setup_codec_backup)(config);
    const bool new_registered_codec = encoder_rate_pending;
    configured_rate = encoder_rate_pending ? encoder_rate : 0;
    encoder_rate_pending = false;
    const bool registered = configured_rate != 0;
    // 上游 03f5d17：software/offload 身份切换（含切回 AAC/LDAC）——栈重配时跳过
    // start_session（"Ignore calling startSession()"），切到 AAC 会无声、切回外放。
    // 这条对所有 codec 生效（registered 状态翻转即触发），补的是我们原来没覆盖的场景。
    if (session_started && registered != session_registered) {
        info("session_switch", session_registered, registered);
        observe_end_session();
        observe_start_session();
    // 我方 codec 的速率切换（48<->96）与身份切换（AAC->L2HC）。new_registered_codec
    // 把关：只有我们的 codec 才让 encoder init 先于 setup_codec，绝不碰 AAC/LDAC。
    // 坏路径首次连 AAC 走 offload 不过 hook，session_started 可能为 false，
    // 此时仍重建 software session；session_started 只决定要不要先 end。
    } else if (kSessionRestartOn && configured_rate && new_registered_codec) {
        info("session_restart", static_cast<int>(session_rate), static_cast<int>(configured_rate));
        if (session_started) observe_end_session();
        observe_start_session();
    }
    return result;
}

int32_t system_index(const uint8_t* codec) {
    return reinterpret_cast<int32_t (*)(const uint8_t*)>(vendor_index_backup)(codec);
}
bool system_valid(const uint8_t* codec) {
    return reinterpret_cast<bool (*)(const uint8_t*)>(vendor_valid_backup)(codec);
}
bool system_init_capability(int32_t index, void* capability) {
    return reinterpret_cast<bool (*)(int32_t, void*)>(vendor_init_backup)(index, capability);
}
const EncoderInterface* system_encoder(const uint8_t* codec) {
    return reinterpret_cast<const EncoderInterface* (*)(const uint8_t*)>(vendor_encoder_backup)(codec);
}
bool system_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    return reinterpret_cast<bool (*)(const uint8_t*, BtHdr*, uint16_t)>(header_backup)(codec, packet, frames);
}
bool system_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    return reinterpret_cast<bool (*)(const uint8_t*, const uint8_t*, uint32_t*)>(timestamp_backup)(codec, data, timestamp);
}
VendorDispatch dispatch({system_index, system_valid, system_init_capability,
                         system_encoder, system_header, system_timestamp});
int32_t route_index(const uint8_t* codec) {
    int32_t result = dispatch.source_index(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_source_index", result, 0);
    return result;
}
bool route_valid(const uint8_t* codec) {
    bool result = dispatch.source_valid(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_valid", result, codec[9]);
    return result;
}
bool route_init_capability(int32_t index, void* capability) {
    bool result = dispatch.init_capability(index, capability);
    if (codec_for_index(index) && logs_left(&vendor_logs)) info("vendor_sep_capability", result, index);
    return result;
}
const EncoderInterface* route_encoder(const uint8_t* codec) {
    const EncoderInterface* result = dispatch.encoder(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_encoder_interface", result != nullptr, 0);
    return result;
}
// btif_a2dp_source_setup_codec() 向通用 dispatcher 要软件编码器。
// 上面的 vendor-dispatch hook 只服务栈侧的 provider；
// 没有这条路由，我们的 codec 就没有软件会话，音频 HAL 会拒绝 A2DP 输出设备。
// 对其它所有 codec 调用原 dispatcher。
const EncoderInterface* route_generic_encoder(const uint8_t* codec) {
    const CodecPlugin* plugin = codec_for_info(codec);
    // 仅对声明需要 START 句柄修复的 codec（当前只有 L2HC）置位。
    // 隔离关闭时恢复旧行为：任意注册 codec 都置 true。
    const bool needs_fix = plugin && (plugin->needs_start_handle_fix || !kIsolateL2hcHooks);
    __atomic_store_n(&l2hc_encoder_active, needs_fix, __ATOMIC_RELAXED);
    if (plugin) {
        const EncoderInterface* result = plugin->encoder();
        if (logs_left(&vendor_logs)) info("generic_encoder", result != nullptr, plugin->index);
        return result;
    }
    using GenericEncoder = const EncoderInterface* (*)(const uint8_t*);
    return reinterpret_cast<GenericEncoder>(generic_encoder_backup)(codec);
}
// 一个新注册的 codec 在 bta_av 控制块里没有缓存 SCB 句柄，
// 于是 bta_av_do_start() 调用 AVDT_StartReq(handle=0) 得到 ERR_BAD_STATE (3)。
// 用一个活的 streaming SCB 重试，但仅在 L2HC 软件会话激活时：
// AAC/LDAC 和其它 codec 保持原有的启动行为。
using StartReq = unsigned int (*)(uint8_t*, uint8_t);
using ScbByHdl = void* (*)(uint16_t);
unsigned int route_start_req(uint8_t* handles, uint8_t count) {
    auto original = reinterpret_cast<StartReq>(start_req_backup);
    unsigned int result = original(handles, count);
    if (result == 0 || !scb_by_hdl_backup ||
        !__atomic_load_n(&l2hc_encoder_active, __ATOMIC_RELAXED)) {
        return result;
    }
    if (logs_left(&start_fix_logs)) {
        info("start_req_fail", static_cast<int>(result),
             handles && count ? static_cast<int>(handles[0]) : -1);
    }
    auto scb = reinterpret_cast<ScbByHdl>(scb_by_hdl_backup);
    for (unsigned int h = 1; h <= 96; ++h) {
        void* p = scb(static_cast<uint16_t>(h));
        if (!p) continue;
        uint8_t state = *reinterpret_cast<const uint8_t*>(
            static_cast<const uint8_t*>(p) + 0x1fe);
        if (state == 0) continue;
        uint8_t retry = static_cast<uint8_t>(h);
        unsigned int again = original(&retry, 1);
        if (logs_left(&start_fix_logs)) info("start_retry", static_cast<int>(h), static_cast<int>(again));
        if (again == 0) {
            // bta_av_do_start() 把 &p_scb->field_8e4 当作「handles」传给
            // AVDT_StartReq()，而 bta_av_data_path() 对每次 AVDT_WriteReqOpt()
            // 都读同一个字段（ldrb w0,[x27,#0x8e4]）。新注册路径把它留在 0，
            // 所以 START 必须重试，之后每次 WRITE 都用 handle=0 -> BAD_STATE(3)，
            // 把 TX 队列填满。把可用的句柄写回去能同时修复这两处。
            //
            if (handles && count) {
                handles[0] = retry;
                if (logs_left(&start_fix_logs))
                    info("handle_writeback", static_cast<int>(retry), static_cast<int>(count));
            }
            return again;
        }
    }
    return result;
}
bool route_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    return dispatch.build_header(codec, packet, frames);
}
bool route_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    return dispatch.packet_timestamp(codec, data, timestamp);
}

bool observe_init(void* codecs) {
    info("codec_init_begin", 0, 0);
    bool result = initialize_registration(codecs);
    info("codec_init_end", result, 0);
    if (result) {
        for (size_t i = 0; i < codec_count(); ++i) {
            info("codec_enabled", is_supported(codecs, codec_at(i)->index), codec_at(i)->index);
        }
    }
    return result;
}
bool observe_supports(int32_t index) {
    bool result = registration_supports(index);
    if (codec_for_index(index) && logs_left(&factory_answer_logs)) info("factory_answer", result, index);
    return result;
}
void observe_construct(void* object, int32_t index, bool source) {
    registration_construct(object, index, source);
}

struct Image {
    bool found;
    uintptr_t base;
};
int find_image(dl_phdr_info* entry, size_t, void* context) {
    if (!entry->dlpi_name || strcmp(entry->dlpi_name, kImage) != 0) return 0;
    auto* image = static_cast<Image*>(context);
    image->found = true;
    image->base = entry->dlpi_addr;
    return 1;
}
bool target_process() {
    char cmdline[64]{};
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t count = read(fd, cmdline, sizeof(cmdline) - 1);
    close(fd);
    return count > 0 && strcmp(cmdline, "com.android.bluetooth") == 0;
}

// Resolve the session trio: AIDL transport first (this device runs bluetooth-a2dp-aidl),
// fall back to the generic a2dp layer for older transports. Same signatures.
void install_session_restart(uintptr_t base) {
    if (!kSessionRestartOn) {
        info("session_restart_disabled", 0, 0);
        return;
    }
    void* setup_target = nullptr;
    void* start_target = nullptr;
    void* end_target = nullptr;
    struct Trio {
        const char* setup;
        const char* start;
        const char* end;
        int id;
    };
    const Trio trios[] = {
        {"_ZN9bluetooth5audio4aidl4a2dp11setup_codecERKNS0_4a2dp24ahal_codec_configurationE",
         "_ZN9bluetooth5audio4aidl4a2dp13start_sessionEv",
         "_ZN9bluetooth5audio4aidl4a2dp11end_sessionEv", 2},
        {"_ZN9bluetooth5audio4a2dp11setup_codecERKNS1_24ahal_codec_configurationE",
         "_ZN9bluetooth5audio4a2dp13start_sessionEv",
         "_ZN9bluetooth5audio4a2dp11end_sessionEv", 1},
    };
    bool resolved = false;
    int layer = 0;
    for (const Trio& trio : trios) {
        void* s = nullptr;
        void* st = nullptr;
        void* e = nullptr;
        SymbolQuery qs[] = {{trio.setup, &s}, {trio.start, &st}, {trio.end, &e}};
        if (resolve_symbols(kImage, base, qs, 3) == 3) {
            setup_target = s;
            start_target = st;
            end_target = e;
            layer = trio.id;
            resolved = true;
            break;
        }
    }
    if (!resolved) {
        info("session_restart_unavailable", 0, 0);
        return;
    }
    void* targets[] = {start_target, end_target, setup_target};
    void* replacements[] = {reinterpret_cast<void*>(&observe_start_session),
                            reinterpret_cast<void*>(&observe_end_session),
                            reinterpret_cast<void*>(&observe_setup_codec)};
    void** backups[] = {&start_session_backup, &end_session_backup, &setup_codec_backup};
    constexpr size_t count = 3;
    for (size_t i = 0; i < count; ++i) {
        if (hook(targets[i], replacements[i], backups[i]) != 0 || !*backups[i]) {
            for (size_t j = 0; j < i; ++j) unhook(targets[j]);
            info("session_restart_hook_failed", static_cast<int>(i), 0);
            return;
        }
    }
    info("session_restart_installed", 3, layer);
}

// provider::codec_info(index, CodecId*, uint8_t* caps, btav_a2dp_codec_config_t* cfg)
// 是栈向 codec 槽位询问其线上身份的方式。CodecInjector 通过 A2dpCodecConfig 基类
// 而不是 provider-backed 的 Ext 类注册 codec，所以标准 Ext 构造函数不会为
// 我们的槽位填这三个答案。legacy port 的 h_codec_info() 证明：
// cfg 留空会让 setup_codec() 看到 sample_rate/bits/channel = NONE 而
// 拒绝打开软件会话；栈后面复用于 SET_CONFIGURATION 的 caps 块必须带
// 一个*有效的已选配置*（rate 0x14 / bitrate 0x0F70），而不是 capability 占位符。
//
//
bool route_codec_info(int32_t index, void* codec_id, uint8_t* caps, void* cfg,
                      void* backup) {
    const auto original = reinterpret_cast<CodecInfo>(backup);
    const bool stock = original ? original(index, codec_id, caps, cfg) : false;
    const CodecPlugin* plugin = codec_for_index(index);
    if (!plugin) return stock;

    if (codec_id) {
        const uint64_t id = plugin->codec_id;
        memcpy(codec_id, &id, sizeof(id));
    }
    // capability 缓冲区在调用方栈上，共 45 字节。init_capability
    // 写入完整的 [0C][00][12字节CIE] 块，其余清零。
    if (caps) {
        memset(caps, 0, kCodecInfoSize);
        plugin->init_capability(caps);
    }
    if (cfg) {
        // btav_a2dp_codec_config_t：+8 / +12 / +16 处是 4 字节枚举。
        // 0x02 = 48 kHz、0x02 = 24 bit、0x02 = stereo（L2HC / SSC 是 24-bit）。
        //
        // 采样率必须是编码器真正跑的那个。参考抓包（华为真机 / 小米真机，
        // 都有声）里 L2HC 流是 48 kHz：RTP 时间戳步进 480、每包 413 字节。
        // 这里原先报 0x08（96 kHz），HAL 就按 96 kHz 喂 PCM，编码器也按
        // 96 kHz 配 —— 而耳机的 L2HC 解码器跑的是 48 kHz 那一档，
        // 码流时间基对不上，症状就是「连上了、有握手、没声音」。
        uint8_t* c = static_cast<uint8_t*>(cfg);
        // 采样率跟随开发者选项（经 port::note_preferred_rate 写入），与
        // codec info 的 rate 保持一致：0x02=48 kHz、0x08=96 kHz 是栈的枚举位。
        const uint32_t rate = (g_preferred_rate >= 88200) ? 0x08 : 0x02;
        const uint32_t bits = 0x02, channels = 0x02;
        memcpy(c + 8, &rate, sizeof(rate));
        memcpy(c + 12, &bits, sizeof(bits));
        memcpy(c + 16, &channels, sizeof(channels));
    }
    if (logs_left(&vendor_logs)) {
        info("codec_info_route", index, (caps ? 1 : 0) | (cfg ? 2 : 0) | (codec_id ? 4 : 0));
    }
    return true;
}
bool route_codec_info_hidl(int32_t index, void* codec_id, uint8_t* caps, void* cfg) {
    return route_codec_info(index, codec_id, caps, cfg, codec_info_hidl_backup);
}
bool route_codec_info_aidl(int32_t index, void* codec_id, uint8_t* caps, void* cfg) {
    return route_codec_info(index, codec_id, caps, cfg, codec_info_aidl_backup);
}

// A2dpCodecConfigExt::setCodecConfig() 协商出已选配置并写入 `result`；
// 那个缓冲区就是 bta_av 作为 SET_CONFIGURATION 的 Media Codec IE 发送的内容。
// 通用 Ext 实现不认识通过基类注册的 vendor codec，所以会把我们的 CIE 留空
// （一个没有 vendor 块的 8 字节 MEDIA_CODEC），对方在约 32 帧后 ABORT。
// 我们的 SEP capability 没问题 —— 这是*另一个*缓冲区。对于我们某个 codec 的
// 对方块，先跑原协商（保持栈状态），再用从那个对方构造的真实已选配置覆盖 result。
//
//
bool route_set_codec_config(void* self, const uint8_t* peer, bool is_cap, uint8_t* result) {
    const auto original = reinterpret_cast<SetCodecConfig>(set_codec_config_backup);
    const bool accepted = original ? original(self, peer, is_cap, result) : false;
    const CodecPlugin* plugin = peer ? codec_for_info(peer) : nullptr;
    if (!plugin || !plugin->make_config || !result) return accepted;
    // make_config 正好写 12 字节（vendor codec 信息元素）。
    // 把这 12 字节清零，45 字节区域的其余部分不动。
    uint8_t config[12] = {0};
    if (!plugin->make_config(self, peer, config)) return false;
    memcpy(result, config, sizeof(config));
    if (logs_left(&vendor_logs)) {
        info("set_config_result", static_cast<int>(is_cap), plugin->index);
        info("set_config_bytes", config[7], config[8]);
    }
    return true;
}

// 这版 ROM 上 Ext 类是存在的，尽管我们的 codec 通过基类注册：
// bta_av 仍然为每个 provider-backed 槽位经 A2dpCodecConfigExt::setCodecConfig
// 路由 SET_CONFIGURATION 协商。仅在符号解析成功时安装。
//
void install_set_config(uintptr_t base) {
    static const char kSymbol[] =
        "_ZN18A2dpCodecConfigExt14setCodecConfigEPKhbPh";
    void* target = nullptr;
    SymbolQuery query[] = {{kSymbol, &target}};
    resolve_symbols(kImage, base, query, 1);
    if (!target) {
        info("set_config_symbol_missing", 0, 0);
        return;
    }
    if (hook(target, reinterpret_cast<void*>(&route_set_codec_config),
             &set_codec_config_backup) == 0 &&
        set_codec_config_backup) {
        info("set_config_installed", 1, 0);
    } else {
        info("set_config_hook_failed", 0, 0);
    }
}

// 两个 provider 层在这版 ROM 上都存在；能解析到哪个就 hook 哪个。
// 每个都有自己的蹦床，保证一次调用总能到达匹配的原函数。
void install_codec_info(uintptr_t base) {
    struct Layer {
        const char* symbol;
        CodecInfo replacement;
        void** backup;
        int id;
    };
    const Layer layers[] = {
        {"_ZN9bluetooth5audio4aidl4a2dp8provider10codec_infoE23btav_a2dp_codec_index_tPNS_4a2dp7CodecIdEPhP24btav_a2dp_codec_config_t",
         &route_codec_info_aidl, &codec_info_aidl_backup, 2},
        {"_ZN9bluetooth5audio4a2dp8provider10codec_infoE23btav_a2dp_codec_index_tPNS_4a2dp7CodecIdEPhP24btav_a2dp_codec_config_t",
         &route_codec_info_hidl, &codec_info_hidl_backup, 1},
    };
    int installed = 0;
    for (const Layer& layer : layers) {
        void* target = nullptr;
        SymbolQuery query[] = {{layer.symbol, &target}};
        if (resolve_symbols(kImage, base, query, 1) != 1 || !target) continue;
        if (hook(target, reinterpret_cast<void*>(layer.replacement), layer.backup) == 0 &&
            *layer.backup) {
            ++installed;
            info("codec_info_layer", layer.id, 0);
        } else {
            if (*layer.backup) unhook(target);
        }
    }
    info("codec_info_installed", installed, 0);
}

// btif_a2dp_source_setup_codec() 用的软件编码器闸门。可选：
// 符号不存在时 codec 仍能协商，但不会打开软件 TX 会话，音频策略管理器会拒绝 A2DP 设备。
//
void install_generic_encoder(uintptr_t base) {
    void* target = nullptr;
    SymbolQuery query[] = {
        {"_Z24A2DP_GetEncoderInterfacePKh", &target},
    };
    if (resolve_symbols(kImage, base, query, 1) != 1) {
        info("generic_encoder_unavailable", 0, 0);
        return;
    }
    if (hook(target, reinterpret_cast<void*>(&route_generic_encoder),
             &generic_encoder_backup) != 0 ||
        !generic_encoder_backup) {
        if (generic_encoder_backup) unhook(target);
        info("generic_encoder_hook_failed", 0, 0);
        return;
    }
    info("generic_encoder_installed", 1, 0);
}

// 用按 mangled name 解析的符号修复 AVDTP START 句柄，
// 不涉及任何硬编码地址或版本相关偏移。
void install_start_req(uintptr_t base) {
    void* target = nullptr;
    void* scb = nullptr;
    SymbolQuery queries[] = {
        {"_Z13AVDT_StartReqPhh", &target},
        {"_Z15avdt_scb_by_hdlh", &scb},
    };
    if (resolve_symbols(kImage, base, queries, 2) != 2) {
        info("start_req_unavailable", 0, 0);
        return;
    }
    scb_by_hdl_backup = scb;
    if (hook(target, reinterpret_cast<void*>(&route_start_req), &start_req_backup) != 0 ||
        !start_req_backup) {
        if (start_req_backup) unhook(target);
        info("start_req_hook_failed", 0, 0);
        return;
    }
    info("start_req_installed", 1, 0);
}

// 对框架唯一的发包入口做观察式探测。它不改变行为：
// 原样转发调用，只记录句柄和返回码。这样能区分
// 「bta_av_data_path 根本没到发包点（ROM 队列空）」与
// 「到了但 AVDT 拒绝句柄」。
//
// 签名：bt_status_t AVDT_WriteReqOpt(uint8_t handle, BT_HDR* p_buf,
//                                    uint32_t ts, uint8_t num, uint8_t opt)
// 返回：0 = OK，3 = BAD_STATE（无效句柄 / SCB）。
using WriteReqOpt = unsigned int (*)(uint8_t, void*, uint32_t, uint8_t, uint8_t);
unsigned int route_write_req(uint8_t handle, void* packet, uint32_t timestamp,
                             uint8_t num, uint8_t opt) {
    auto original = reinterpret_cast<WriteReqOpt>(write_req_backup);
    unsigned int result = original(handle, packet, timestamp, num, opt);
    if (result == 0) {
        __atomic_fetch_add(&write_req_ok, 1UL, __ATOMIC_RELAXED);
        const uint64_t now = monotonic_ms();
        if (now != 0) __atomic_store_n(&write_req_ok_last_ms, now, __ATOMIC_RELAXED);
    } else {
        __atomic_fetch_add(&write_req_bad, 1UL, __ATOMIC_RELAXED);
    }
    unsigned long total = __atomic_fetch_add(&write_req_calls, 1UL, __ATOMIC_RELAXED) + 1;
    // 记录最初几次调用、任何失败，以及每 200 包一次的定期快照
    // （足以看出发包点到底有没有被到达）。
    if (logs_left(&write_req_logs) || result != 0 || total % 200 == 0) {
        info("write_req", static_cast<int>(handle), static_cast<int>(result));
    }
    return result;
}

void install_write_req(uintptr_t base) {
    void* target = nullptr;
    SymbolQuery queries[] = {
        {"_Z16AVDT_WriteReqOpthP6BT_HDRjhh", &target},
    };
    if (resolve_symbols(kImage, base, queries, 1) != 1) {
        info("write_req_unavailable", 0, 0);
        return;
    }
    if (hook(target, reinterpret_cast<void*>(&route_write_req), &write_req_backup) != 0 ||
        !write_req_backup) {
        if (write_req_backup) unhook(target);
        info("write_req_hook_failed", 0, 0);
        return;
    }
    info("write_req_installed", 1, 0);
}

// 本 ROM（HyperOS 4）的 BtifAvStateMachine::StateOpened::ProcessEvent 在 reconfig 完成后用
//   IsActivePeer() && bluetooth::audio::a2dp::is_aidl_enabled() && !global[0xf3492c]
// 决定是否走 MIUI 私有旁路「Reconfig done - Ignore calling startSession(), just update codec
// to audio HAL」：它只调用 setup_codec 而不重建 HAL 会话，导致 A2DP 写路径冻结（耳机无声、
// 播放器照走，播放中原地切 codec / 切采样率必现）。AOSP（华为栈也是）同位置走的是
//   btif_a2dp_source_start_session() → setup_codec → start_session → 通知框架
// 的完整恢复链（见 docs/codec-switch-fix-plan.md §4.9）。
//
// 只在 MIUI 私有分支的那一个调用点让 is_aidl_enabled() 返回 false，把 ROM 推回
// AOSP 分支，由 ROM 自己完成会话重建；其它调用点原样透传，不碰传输选择。
// 该调用点的返回地址在不同 ROM 构建里有偏移（真机日志 0x6adc4c，旧文档 0x6ada30，
// 相差 0x21c），所以安装时扫描 libbluetooth_jni 可执行段，用调用后的指令形状识别 gate：
//   bl is_aidl_enabled
//   tbz/tbnz w0, #0, ...        ; 条件 2
//   adrp x*, page
//   ldrb w*, [x*, #imm]         ; 条件 3：读全局 bool（0xf3492c）
//   tbnz/tbz w*, #0, ...
//   movz w*, #0xbae             ; 行号 2990（旧构建有，作为强匹配）
// 可用 persist.codecinjector.aidl_bypass=0 关闭以便对照。
constexpr uintptr_t kMiuiReconfigCallLrCandidates[] = {0x6ada30, 0x6adc4c};
using IsAidlEnabled = bool (*)();
bool aidl_bypass_enabled() {
    static const bool enabled = [] {
        char value[PROP_VALUE_MAX] = {0};
        const int n = __system_property_get("persist.codecinjector.aidl_bypass", value);
        return n <= 0 || value[0] != '0';
    }();
    return enabled;
}
// AArch64 指令形状判定（只用于识别 reconfig gate 调用点）。
bool insn_tbz_w0_bit0(uint32_t insn) {
    const uint32_t top = insn >> 24;
    return (top == 0x36u || top == 0x37u)
            && (insn & 0x1Fu) == 0u
            && ((insn >> 19) & 0x1Fu) == 0u;
}
bool insn_tbz_any(uint32_t insn) {
    const uint32_t top = insn >> 24;
    return top == 0x36u || top == 0x37u || top == 0xB6u || top == 0xB7u;
}
bool insn_adrp(uint32_t insn) { return (insn & 0x9F000000u) == 0x90000000u; }
bool insn_ldrb_uimm(uint32_t insn) { return (insn & 0xFFC00000u) == 0x39400000u; }
bool insn_movz_w_line(uint32_t insn) {
    return (insn & 0xFF800000u) == 0x52800000u && ((insn >> 5) & 0xFFFFu) == 0xBAEu;
}
bool matches_reconfig_gate(const uint32_t* code, bool* strong) {
    bool cond_w0 = false;
    bool adrp_ldrb_tbz = false;
    bool line_mov = false;
    for (int i = 0; i < 10; ++i) {
        const uint32_t insn = code[i];
        if (insn_tbz_w0_bit0(insn)) cond_w0 = true;
        if (i + 2 < 10 && insn_adrp(insn) && insn_ldrb_uimm(code[i + 1])
                && insn_tbz_any(code[i + 2])) {
            adrp_ldrb_tbz = true;
        }
        if (insn_movz_w_line(insn)) line_mov = true;
    }
    if (!cond_w0 || !adrp_ldrb_tbz) return false;
    *strong = line_mov;
    return true;
}
bool route_is_aidl_enabled() {
    __atomic_fetch_add(&aidl_hook_calls, 1U, __ATOMIC_RELAXED);
    const bool original = is_aidl_enabled_backup
            ? reinterpret_cast<IsAidlEnabled>(is_aidl_enabled_backup)() : true;
    if (!image_base) return original;
    const uintptr_t caller = reinterpret_cast<uintptr_t>(__builtin_return_address(0));
    bool match = false;
    const uint32_t gates = __atomic_load_n(&aidl_gate_lr_count, __ATOMIC_RELAXED);
    if (gates > 0) {
        for (uint32_t i = 0; i < gates && i < kMaxAidlGateLrs; ++i) {
            if (aidl_gate_lrs[i] == caller) {
                match = true;
                break;
            }
        }
    } else {
        for (uintptr_t offset : kMiuiReconfigCallLrCandidates) {
            if (caller == image_base + offset) {
                match = true;
                break;
            }
        }
    }
    if (!match) {
        const uint32_t n = __atomic_fetch_add(&aidl_other_calls, 1U, __ATOMIC_RELAXED) + 1;
        if (n <= 4U) {
            info("aidl_other", static_cast<int>(n),
                 static_cast<int>(caller - image_base));
        }
        return original;
    }
    if (!original || !aidl_bypass_enabled()) return original;
    const uint32_t hits = __atomic_fetch_add(&aidl_bypass_hits, 1U, __ATOMIC_RELAXED) + 1;
    if (hits <= 8U || hits % 32U == 0U) {
        info("aidl_bypass", static_cast<int>(hits), static_cast<int>(caller - image_base));
    }
    return false;
}
// 从已知候选调用点（LR-4 处的 BL 指令）直接解码 is_aidl_enabled() 目标地址。
// 这条路径不依赖符号表：ROM 剥离局部符号 / MiniDebugInfo 缺条目时仍能定位到
// 那一个函数（只 hook 它并按调用点 LR 区分，其它调用点原样透传）。
void* decode_bl_candidate(uintptr_t base, uintptr_t lr_offset) {
    if (lr_offset < 4) return nullptr;
    const uintptr_t call_site = base + lr_offset - 4;
    const uint32_t insn = *reinterpret_cast<const uint32_t*>(call_site);
    // AArch64 BL: 31..26 = 100101, imm26 << 2 是相对 call_site 的字节偏移。
    if ((insn & 0xFC000000u) != 0x94000000u) return nullptr;
    int32_t imm = static_cast<int32_t>(insn & 0x03FFFFFFu);
    if (imm & 0x02000000) imm |= static_cast<int32_t>(~0x03FFFFFFu);
    const intptr_t delta = static_cast<intptr_t>(imm) * 4;
    const uintptr_t dest = call_site + static_cast<uintptr_t>(delta);
    if (dest <= base || dest >= base + 0x08000000u) return nullptr;
    return reinterpret_cast<void*>(dest);
}
void* resolve_aidl_target_by_call(uintptr_t base) {
    for (uintptr_t offset : kMiuiReconfigCallLrCandidates) {
        void* target = decode_bl_candidate(base, offset);
        if (target) return target;
    }
    return nullptr;
}
struct AidlGateScan {
    uintptr_t target;
    uintptr_t strong[kMaxAidlGateLrs];
    size_t strong_count;
    uintptr_t weak[kMaxAidlGateLrs];
    size_t weak_count;
};
int scan_aidl_calls(dl_phdr_info* info, size_t, void* context) {
    if (!info->dlpi_name || strcmp(info->dlpi_name, kImage) != 0) return 0;
    auto* scan = static_cast<AidlGateScan*>(context);
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_LOAD || (ph.p_flags & PF_X) == 0) continue;
        const uintptr_t begin = info->dlpi_addr + ph.p_vaddr;
        const uintptr_t end = begin + ph.p_memsz;
        for (uintptr_t addr = begin; addr + 4 <= end; addr += 4) {
            const uint32_t insn = *reinterpret_cast<const uint32_t*>(addr);
            if ((insn & 0xFC000000u) != 0x94000000u) continue;
            int32_t imm = static_cast<int32_t>(insn & 0x03FFFFFFu);
            if (imm & 0x02000000) imm |= static_cast<int32_t>(~0x03FFFFFFu);
            const uintptr_t dest = addr
                    + static_cast<uintptr_t>(static_cast<intptr_t>(imm) * 4);
            if (dest != scan->target) continue;
            const uintptr_t lr = addr + 4;
            if (lr + 10 * 4 > end) break;
            bool strong = false;
            if (!matches_reconfig_gate(reinterpret_cast<const uint32_t*>(lr), &strong)) {
                continue;
            }
            if (strong) {
                if (scan->strong_count < kMaxAidlGateLrs) {
                    scan->strong[scan->strong_count++] = lr;
                }
            } else if (scan->weak_count < kMaxAidlGateLrs) {
                scan->weak[scan->weak_count++] = lr;
            }
        }
    }
    return 0;
}
void install_aidl_bypass(uintptr_t base) {
    image_base = base;
    if (!aidl_bypass_enabled()) {
        aidl_bypass_state = -1;
        info("aidl_bypass_disabled", 0, 0);
        return;
    }
    void* target = nullptr;
    SymbolQuery query[] = {
        {"_ZN9bluetooth5audio4a2dp15is_aidl_enabledEv", &target},
    };
    int via = 0;
    if (resolve_symbols(kImage, base, query, 1) == 1 && target) {
        via = 1;  // 符号表 / MiniDebugInfo
    } else {
        target = resolve_aidl_target_by_call(base);
        if (target) via = 2;  // 调用点 BL 解码
    }
    if (!target) {
        aidl_bypass_state = -2;
        info("aidl_bypass_unavailable", 0, 0);
        return;
    }
    // 定位 MIUI reconfig gate 调用点（按 ROM 自适应，不写死单一偏移）。
    AidlGateScan scan{};
    scan.target = reinterpret_cast<uintptr_t>(target);
    dl_iterate_phdr(scan_aidl_calls, &scan);
    info("aidl_gate_scan", static_cast<int>(scan.strong_count),
         static_cast<int>(scan.weak_count));
    const uintptr_t* chosen = nullptr;
    size_t gate_count = 0;
    if (scan.strong_count > 0) {
        chosen = scan.strong;
        gate_count = scan.strong_count;
    } else if (scan.weak_count > 0) {
        chosen = scan.weak;
        gate_count = scan.weak_count;
    }
    if (gate_count > kMaxAidlGateLrs) gate_count = kMaxAidlGateLrs;
    for (size_t i = 0; i < gate_count; ++i) {
        aidl_gate_lrs[i] = chosen[i];
        info("aidl_gate", static_cast<int>(i), static_cast<int>(chosen[i] - base));
    }
    if (gate_count == 0) info("aidl_gate_fallback", 2, 0);
    __atomic_store_n(&aidl_gate_lr_count, static_cast<uint32_t>(gate_count),
                     __ATOMIC_RELAXED);
    if (hook(target, reinterpret_cast<void*>(&route_is_aidl_enabled),
             &is_aidl_enabled_backup) != 0 || !is_aidl_enabled_backup) {
        if (is_aidl_enabled_backup) unhook(target);
        aidl_bypass_state = -3;
        info("aidl_bypass_hook_failed", via, 0);
        return;
    }
    aidl_bypass_state = via;
    info("aidl_bypass_installed", via,
         static_cast<int>((reinterpret_cast<uintptr_t>(target) - base) & 0xFFFF));
}

// Keeps the codecs whose encoder could be loaded.
size_t bind_codecs(const StackApi& stack) {
    const CodecPlugin* const* list = nullptr;
    size_t count = 0;
    port_codecs(&list, &count);
    const CodecPlugin* usable[kMaxCodecs];
    size_t kept = 0;
    for (size_t i = 0; i < count && kept < kMaxCodecs; ++i) {
        const bool bound = list[i]->bind(stack);
        info("codec_bound", bound, list[i]->index);
        if (bound) usable[kept++] = list[i];
    }
    set_codecs(usable, kept);
    return kept;
}

// Resolves and hooks the Bluetooth JNI image once; runs synchronously when the image is loaded, so
// the hooks are in place before JNI_OnLoad and the stack's codec initialization.
void install() {
    static bool attempted;
    if (attempted) return;
    Image image{};
    dl_iterate_phdr(find_image, &image);
    if (!image.found) return;
    attempted = true;
    void* init_target = nullptr;
    void* supports_target = nullptr;
    void* construct_target = nullptr;
    void* vendor_index_target = nullptr;
    void* vendor_valid_target = nullptr;
    void* vendor_init_target = nullptr;
    void* vendor_encoder_target = nullptr;
    void* header_target = nullptr;
    void* timestamp_target = nullptr;
    void* base_construct_target = nullptr;
    void* base_destroy_target = nullptr;
    void* sized_delete_target = nullptr;
    void* is_supported_target = nullptr;
    void* allocate_target = nullptr;
    SymbolQuery queries[] = {
        {"_ZN10A2dpCodecs4initEv", &init_target},
        {"_ZN9bluetooth5audio4a2dp8provider14supports_codecE23btav_a2dp_codec_index_t",
         &supports_target},
        {"_ZN18A2dpCodecConfigExtC1E23btav_a2dp_codec_index_tb", &construct_target},
        {"_Z27A2DP_VendorSourceCodecIndexPKh", &vendor_index_target},
        {"_Z29A2DP_IsVendorSourceCodecValidPKh", &vendor_valid_target},
        {"_Z26A2DP_VendorInitCodecConfig23btav_a2dp_codec_index_tP14AvdtpSepConfig",
         &vendor_init_target},
        {"_Z30A2DP_VendorGetEncoderInterfacePKh", &vendor_encoder_target},
        {"_Z21A2DP_BuildCodecHeaderPKhP6BT_HDRt", &header_target},
        {"_Z23A2DP_GetPacketTimestampPKhS0_Pj", &timestamp_target},
        {"_ZN15A2dpCodecConfigC2E23btav_a2dp_codec_index_tN9bluetooth4a2dp7CodecIdERKNSt3__1"
         "12basic_stringIcNS4_11char_traitsIcEENS4_9allocatorIcEEEE26btav_a2dp_codec_priority_t",
         &base_construct_target},
        {"_ZN15A2dpCodecConfigD2Ev", &base_destroy_target},
        {"_ZdlPvm", &sized_delete_target},
        {"_ZN10A2dpCodecs16isSupportedCodecE23btav_a2dp_codec_index_t", &is_supported_target},
        {"_Z10osi_mallocm", &allocate_target},
    };
    constexpr size_t kQueries = sizeof(queries) / sizeof(queries[0]);
    size_t resolved = resolve_symbols(kImage, image.base, queries, kQueries);
    for (size_t i = 0; i < kQueries; ++i)
        if (!*queries[i].address) info("symbol_missing", static_cast<int>(i), 0);
    if (resolved != kQueries) return;
    if (bind_codecs({reinterpret_cast<Allocate>(allocate_target), kImage, image.base}) == 0) {
        info("no_codecs", 0, 0);
        return;
    }
    base_construct = reinterpret_cast<BaseConstruct>(base_construct_target);
    base_destroy = reinterpret_cast<BaseDestroy>(base_destroy_target);
    sized_delete = reinterpret_cast<SizedDelete>(sized_delete_target);
    is_supported = reinterpret_cast<IsSupported>(is_supported_target);
    bind_registration({{original_init, original_supports, original_construct, construct_base},
                       destroy_base, free_object});
    void* targets[] = {supports_target,      construct_target,      vendor_index_target,
                       vendor_valid_target,  vendor_init_target,    vendor_encoder_target,
                       header_target,        timestamp_target,      init_target};
    void* replacements[] = {reinterpret_cast<void*>(&observe_supports),
                            reinterpret_cast<void*>(&observe_construct),
                            reinterpret_cast<void*>(&route_index),
                            reinterpret_cast<void*>(&route_valid),
                            reinterpret_cast<void*>(&route_init_capability),
                            reinterpret_cast<void*>(&route_encoder),
                            reinterpret_cast<void*>(&route_header),
                            reinterpret_cast<void*>(&route_timestamp),
                            reinterpret_cast<void*>(&observe_init)};
    void** backups[] = {&supports_backup, &construct_backup, &vendor_index_backup,
                        &vendor_valid_backup, &vendor_init_backup, &vendor_encoder_backup,
                        &header_backup, &timestamp_backup, &init_backup};
    for (int i = 0; i < 9; ++i) {
        int result = hook(targets[i], replacements[i], backups[i]);
        if (result != 0 || !*backups[i]) {
            if (result == 0) unhook(targets[i]);
            for (int j = i - 1; j >= 0; --j) unhook(targets[j]);
            info("hook_failed", i, 0);
            return;
        }
    }
    info("installed", 9, static_cast<int>(codec_count()));
    install_set_config(image.base);
    install_codec_info(image.base);
    install_session_restart(image.base);
    install_generic_encoder(image.base);
    install_start_req(image.base);
    install_write_req(image.base);
    install_aidl_bypass(image.base);
}
void library_loaded(const char* name, void*) {
    if (!name) return;
    size_t length = strlen(name), suffix = sizeof("libbluetooth_jni.so") - 1;
    if (length >= suffix && strcmp(name + length - suffix, "libbluetooth_jni.so") == 0) install();
}
}  // namespace

void info(const char* event, int a, int b) {
    __android_log_print(ANDROID_LOG_WARN, "CodecInjector", "stage=module event=%s pid=%d a=%d b=%d",
                        event, getpid(), a, b);
}

unsigned long write_ok_count() {
    return __atomic_load_n(&write_req_ok, __ATOMIC_RELAXED);
}

int ms_since_last_write() {
    const uint64_t at = __atomic_load_n(&write_req_ok_last_ms, __ATOMIC_RELAXED);
    if (at == 0) return 0x7fffffff;
    const uint64_t now = monotonic_ms();
    if (now == 0 || now <= at) return 0;
    const uint64_t age = now - at;
    return age > 0x7fffffffULL ? 0x7fffffff : static_cast<int>(age);
}

int aidl_bypass_status() {
    return __atomic_load_n(&aidl_bypass_state, __ATOMIC_RELAXED);
}

unsigned long aidl_bypass_calls() {
    return __atomic_load_n(&aidl_hook_calls, __ATOMIC_RELAXED);
}

bool l2hc_select_allowed() {
    return __atomic_load_n(&l2hc_select_allowed_flag, __ATOMIC_RELAXED);
}

void set_l2hc_select_allowed(bool allowed) {
    __atomic_store_n(&l2hc_select_allowed_flag, allowed, __ATOMIC_RELAXED);
}

int add_hook(void* target, void* replacement, void** backup) {
    return hook ? hook(target, replacement, backup) : -1;
}

int remove_hook(void* target) {
    return unhook ? unhook(target) : -1;
}

DolbyHalStage& spatial() { return stage; }

void note_encoder_rate(uint32_t rate) {
    encoder_rate = rate;
    // 隔离后：通用 rate 上报不再触发 HAL 会话重建（SSC/AAC-ELD 走这条）。
    // 关闭开关时恢复旧行为。L2HC 用 note_l2hc_encoder_rate() 显式置 pending。
    if (!kIsolateL2hcHooks) encoder_rate_pending = true;
}

void note_l2hc_encoder_rate(uint32_t rate) {
    encoder_rate = rate;
    encoder_rate_pending = true;
}

void note_preferred_rate(uint32_t rate) {
    g_preferred_rate = rate;
}

uint32_t preferred_rate() {
    return g_preferred_rate;
}

}  // namespace port

using NativeOnModuleLoaded = void (*)(const char*, void*);
struct NativeAPIEntries {
    uint32_t version;
    port::Hook hook_func;
    port::Unhook unhook_func;
};
extern "C" __attribute__((visibility("default"), used))
NativeOnModuleLoaded native_init(const NativeAPIEntries* api) {
    if (!port::target_process() || !api) return nullptr;
    port::hook = api->hook_func;
    port::unhook = api->unhook_func;
    port::install();  // the image may already be loaded; otherwise library_loaded() installs it
    return port::library_loaded;
}
