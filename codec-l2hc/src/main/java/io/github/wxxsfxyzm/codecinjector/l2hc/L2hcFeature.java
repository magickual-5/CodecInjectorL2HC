// 作者：LostMyMind
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.app.BroadcastOptions;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.util.Log;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface;
import io.github.wxxsfxyzm.codecinjector.core.BluetoothHost;
import io.github.wxxsfxyzm.codecinjector.core.CodecFeature;
import io.github.wxxsfxyzm.codecinjector.core.CodecInfo;
import io.github.wxxsfxyzm.codecinjector.core.NativeBridge;
import io.github.wxxsfxyzm.codecinjector.core.PortRuntime;

/**
 * 华为 L2HC：codec 本身是 native 的（codec 类型、Settings 里的 codec 列表和标签都来自
 * 核心层）。本 feature 在开发者选项里增加 L2HC 播放质量设置，并把选择传给 native
 * 编码器。不需要配套 App、头部追踪或按设备开关。
 */
public final class L2hcFeature implements CodecFeature {
    // 16 是空闲的 UNKNOWN 源槽；5 是 LC3，19=LHDC V5，20=MIHC，21..29 是 sink。
    // priority 必须与 native 侧注册槽位时用的值一致（l2hc_codec.cpp 的 1200000）：
    // 写成 CODEC_PRIORITY_HIGHEST 会让栈改走 offload 选择路径，vendor 编码器收不到
    // PCM，音频退化成普通 AAC。
    static final CodecInfo CODEC = new CodecInfo(16, 0x0000004c37027dffL, "L2HC", 1200000);
    // 2026-12-14 单变量开关：尊重耳机抢跑 SET_CONFIG 的结果，不再把非 L2HC 强切成 L2HC。
    // true（默认）= 强切关：耳机抢跑 AAC=用户关了 L2HC 开关=要 AAC；抢跑 L2HC=要 L2HC，均为预期。
    // false = 恢复旧强切基线（autoSelect conn+500 主动 setCodecConfigPreference），一键回退。
    // 只门控强切动作，不动采样率默认/纠偏、不动 priority。详见 docs/respect-peer-codec-decision.md。
    private static final boolean kRespectPeerCodec = true;
    // 2026-12-14 实验开关：false = 关闭采样率切换的 reconfig 自愈观察 + 物理重连兜底。
    // 用于验证零兜底下 48k↔96k 能否纯靠 ROM/栈自己 reconfig 成功。true 恢复现状。
    // 详见 docs/respect-peer-codec-decision.md §5.13。
    private static final boolean kRateSwitchReconnectOn = false;
    private static final String TAG = "CodecInjector";
    // 独立 App 的包名。App 通过广播控制码率/空间音效（不改 native 接口），
    // 因此蓝牙进程的广播 receiver 必须把它和 Settings 一起放进鉴权白名单。
    // getSentFromPackage() 来自 Binder 身份，包名无法伪造，放行是安全的。
    private static final String APP_PACKAGE = "io.github.wxxsfxyzm.codecinjector";
    private static volatile int qualityMode;
    private static volatile int spatialMode;
    // 当前生效的链路状态（编解码器名 / 采样率 Hz / 位深 bit），由 codec 回调更新，
    // broadcastState 原样回传给 App 做高亮与显示。
    private static volatile String currentCodecName = "";
    private static volatile int currentRateHz;
    private static volatile int currentBits;
    // 最近一次 onBluetooth 的 host，供 App 的编解码器/采样率请求直接重协商。
    private static volatile BluetoothHost hostRef;
    // 每次显式编解码器请求递增：延迟校验只看最后一次请求，避免旧请求把用户
    // 刚切回去的编解码器又改回来。
    private static volatile int codecRequestSeq;
    // 蓝牙进程内共享的 Prefs：码率与采样率偏好都从它恢复，也由它写回。
    private static volatile SharedPreferences prefs;
    // 原作者的 SSC/AELD feature 通过 Prefs 把各自的 per-codec 控制持久化在
    // device-protected 存储里，这样蓝牙进程重启不会丢掉用户选择。L2HC 的
    // 码率档位以前只在内存里，每次 registerQuality() 都回退到 0，
    // 导致进程被杀后开发者选项里的开关看起来失效。这里用同样的机制；
    // 依旧不依赖 Settings.Global，也不重协商 codec。
    private static final String PREFS_NAME = "codecinjector_l2hc";
    private static final String PREFS_FORMER = "l2hc_port";
    private static final String PREF_QUALITY = "quality_mode";
    // 独立 App 的显式目标码率（kbps，0=自适应）。与 quality_mode 分开存：
    // App 按 kbps 直接控制，不依赖显示表 mode 索引，进程重启/重连后据此恢复。
    private static final String PREF_TARGET_KBPS = "target_kbps";
    // 华为原版空间音效开关：0=关（默认，走系统 Dolby），1=开（透传给耳机端渲染）。
    private static final String PREF_SPATIAL = "spatial_mode";
    // 档位扩展到 0..4 后的一次性迁移标记。旧语义 1=640/2=320/3=192，
    // 新语义 1=960/2=640/3=320/4=192；迁移把老值 +1，保住用户原来的固定 640。
    private static final String PREF_QUALITY_MIGRATED = "quality_v2_migrated";
    // 采样率偏好（Hz）：框架无显式请求时使用。0=未设置（首次连接按耳机声明的
    // 最高档初始化）；44100/48000/88200/96000=用户在开发者选项选过，跨重连沿用。
    // 开发者选项的下拉是主控制：栈把选择写进 codec 对象，native 读取它；本偏好
    // 是跨重连的持久化兜底（仿原作者 SSC UHQ hook）。
    private static final String PREF_RATE_HZ = "rate_hz";
    // 旧 boolean 偏好（rate_96k），仅用于一次性迁移到 PREF_RATE_HZ。
    private static final String PREF_RATE_96K_LEGACY = "rate_96k";
    // 内存缓存：SharedPreferences.apply() 是异步落盘，写入后紧接着的 codec
    // callback / trySelect 可能读到旧值，把用户刚选的档又写回去（21:02 实测
    // 选48k→偏好被污染回96k）。volatile 缓存让写入对同进程其它 listener 立即可见。
    private static volatile int rateHzCache = -1;  // -1=尚未初始化
    // 质量档位的语义也变了：不再是固定的 960/640/320/192，而是*协商到的码率掩码里
    // 的第 N 档*。这副耳机只通告 {144,192,320}，所以旧档位 2（640 kbps）在新语义下
    // 会变成「第二档 = 192 kbps」，凭空掉一档。一次性重置为自适应（0）：自适应从
    // 掩码里的最高档起步，也就是这副耳机的 320 kbps。
    private static final String PREF_QUALITY_TIER_RESET = "quality_tier_reset";
    // 采样率纠偏节流：per-device 冷却时间戳 + 每次连接的最大尝试次数。
    // 耳机长时间断开后 ROM 常以默认 48k 建链（栈无显式请求），偏好却是 96k。
    // 主动写 96k preference 触发重协商把它拉回来；节流避免顽固回落时反复重协商。
    private static final Map<String, Long> rateCorrectAt = new ConcurrentHashMap<>();
    private static final Map<String, Integer> rateCorrectTries = new ConcurrentHashMap<>();
    // 运行时采样率切换重协商：记住每个设备上次协商到的 L2HC 采样率。
    // 只有"已建立基线 + 采样率真的变了"才动作，冷连接第一次看到的不算，
    // 避免把正常建链误判成切换。重协商后设置冷却，防止 preference→codec_cb
    // 再触发自己形成循环。
    private static final Map<String, Integer> lastSeenRate = new ConcurrentHashMap<>();
    private static final Map<String, Long> rateRenegoAt = new ConcurrentHashMap<>();
    // 重连后的静默期：这段时间内 codec callback 的采样率变化不触发再次重连，
    // 只把基线同步到实际协商值，避免重连过程中的瞬态造成震荡。
    private static final Map<String, Long> reconnectQuietUntil = new ConcurrentHashMap<>();
    private static final long RATE_RENEGO_COOLDOWN_MS = 4000L;
    private static final long RECONNECT_QUIET_MS = 3000L;
    // reconfig 优先：显式切采样率后先给协议栈一段自愈窗口，poll 帧输出是否恢复。
    // 实测 reconfig+session_restart 约 0.8s 恢复且切换成功，比物理重连（2-3s）更快。
    // 只有窗口内帧一直停滞（ROM 停了 PCM 线程没恢复）才降级物理重连。
    private static final long RECONFIG_OBSERVE_MS = 1800L;   // 观察窗口总长
    private static final long RECONFIG_POLL_MS = 150L;       // 轮询间隔
    private static final int RECONFIG_FRAME_ALIVE_MS = 120;  // 距上帧 <=120ms 视为在出帧
    // 编解码器切换（App 触发的 L2HC ↔ AAC）：写完 preference 后等这么久再复核是否真的
    // 落到目标 codec 且写路径仍在发包；没达成（自愈 hook 未命中 / 流仍冻结）就物理重连再试一次。
    private static final long CODEC_SWITCH_VERIFY_MS = 1500L;
    // 成功 AVDT 发包距今 <= 该值视为「正在播放」。切换前用它判断流是否本来活着；
    // 切换后要求最后一次成功写入足够新，才能判定流真的恢复了。
    private static final int STREAM_ACTIVE_GAP_MS = 500;
    private static final int STREAM_ALIVE_AFTER_SWITCH_MS = 800;
    // 正在观察 reconfig 是否自愈的设备（避免重复投递观察任务）。
    private static final java.util.Set<String> reconfigObserving =
            ConcurrentHashMap.newKeySet();
    // 等待物理重连的设备：断连事件后 700ms 自动回连；若断连事件没来 1800ms 兜底。
    // 本 ROM 上原地重协商 codec（尤其 AAC↔L2HC、96k→48k）可能冻结 A2DP 写路径，
    // 物理断连重连是唯一确定能恢复 PCM/起流的路径（见 docs/codec-switch-fix-plan.md）。
    private static final Map<String, Reconnect> reconnectPending = new ConcurrentHashMap<>();
    // 已连接设备集合（供重连重试判断是否还需要继续 connect）。
    private static final java.util.Set<String> connectedAddrs = ConcurrentHashMap.newKeySet();
    // codec 切换复核失败、等待回连后重新下发偏好的请求（按设备地址）。
    private static final Map<String, CodecSwitch> reapplyOnReconnect = new ConcurrentHashMap<>();
    // 当前手机端 Dolby 阶段是否启用（仅 L2HC 下且空间音效开启时为 true），用于去重日志。
    private static volatile String engineLoggedKey = "";

    /** 一次编解码器切换的目标与复核轮数。 */
    private static final class CodecSwitch {
        final boolean wantAac;
        final int rateHz;
        boolean wasActive;
        long writesAtStart;
        int attempts;

        CodecSwitch(boolean wantAac, int rateHz, boolean wasActive, long writesAtStart) {
            this.wantAac = wantAac;
            this.rateHz = rateHz;
            this.wasActive = wasActive;
            this.writesAtStart = writesAtStart;
        }
    }

    /** 一次物理重连的状态：断连后自动回连并有限重试。 */
    private static final class Reconnect {
        final BluetoothDevice device;
        final String reason;
        boolean disconnectSeen;
        int connectAttempts;

        Reconnect(BluetoothDevice device, String reason) {
            this.device = device;
            this.reason = reason;
        }
    }

    @Override public CodecInfo codec() {
        return CODEC;
    }

    /**
     * 独立 App 读取耳机 43/89 四元数头姿后，通过 PoseLink 把 yaw/pitch 送进蓝牙进程的
     * Dolby 空间阶段（L2HC 下头部追踪来自耳机 IMU）。
     */
    @Override public java.util.List<String> poseSources() {
        return java.util.List.of(APP_PACKAGE);
    }

    @Override public void onSettings(XposedInterface xposed, ClassLoader loader) {
        try {
            L2hcSettingsQualityBridge.install(xposed, loader);
        } catch (Throwable error) {
            Log.e("CodecInjectorSettings", "stage=l2hc_settings_quality error=" + error);
        }
    }

    private static void log(String message) {
        Log.w(TAG, message);
    }

    @Override public void onBluetooth(BluetoothHost host) {
        registerQuality(host);
        // 最小改动：每次连接确定性地选中 L2HC。ROM 通常会自己选它（优先级最高），
        // 但 Echo1 时序可能抖动，导致对方只提供 AAC（selectable= AAC）。
        // auto_select 是安全兜底：只在 L2HC 已在 selectable 列表里时才动作，
        // 且使用标准的 preference API。重要：绝不要重新启用 L2hcOutputFix ——
        // 它的重连会拆掉健康的 AVDTP 链路，已被证实是 CID 0x0001 / 回落到 AAC
        // 的元凶。
        //
        // 「选中 L2HC」写框架层偏好（与 main 一致），让 MIUI 设置显示 L2HC。
        // 写偏好必须用 BluetoothHost.codecConfig()：补齐 codecType、priority 用
        // 槽位值 1200000，否则 MIUI 认不出 codec / 栈走 offload，会外放或退化 AAC。
        registerAutoSelect(host);
        if (kRateSwitchReconnectOn) registerRateSwitchReconnect(host);
    }

    /**
     * 运行时切采样率（开发者选项 48k↔96k）会让 framework 下发
     * setCodecConfigPreference → 栈 reconfig(suspend=true)，本 ROM 的 reconfig
     * 完成后只 "update codec to audio HAL" 不恢复 PCM 采集线程 → 无声。
     * 已实测：在当前连接上重协商 codec preference 会再次触发同一 reconfig，
     * 同样无声，此路不通。唯一能绕开的是物理断开再回连——让目标采样率在
     * 新连接的初始协商阶段生效，根本不进入 reconfig 路径。
     *
     * 严格门控（避免误杀 / 震荡 / 干扰自动选码）：
     *  - 事件设备必须是当前 active device，且当前 codec 必须是我方 L2HC；
     *    多设备连接时其它设备的任何 codec 事件都不触发（只断触发的这一台）；
     *  - 只认用户显式速率请求（native kUser+8：2=48k / 8=96k）且协商采样率
     *    真的变了；排除纠偏 / ROM 默认回落；
     *  - 单次触发：置 pending 后立刻从基线移除 + 冷却，callback 风暴不再进入；
     *  - 断连由连接状态机驱动回连，不在 codec 回调里同步操作；
     *  - 不触碰 registerAutoSelect 的任何逻辑，重连后自动选码照常运行。
     */
    private static void registerRateSwitchReconnect(BluetoothHost host) {
        // 正在等待回连的设备地址（断连后用它精确回连，绝不误伤其它设备）。
        final java.util.Set<String> pendingReconnect = ConcurrentHashMap.newKeySet();
        log("stage=l2hc_rate_switch_reconn a2dp=" + host.describeA2dpMethods());

        host.addCodecListener((device, status) -> {
            if (device == null || status == null) return;
            BluetoothCodecConfig current = status.getCodecConfig();
            if (current == null || !CODEC.matches(current)) return;
            final String addr = device.getAddress();
            if (pendingReconnect.contains(addr)) return;

            // 必须是当前 active 的 L2HC 设备：多设备时其它耳机切码率/采样率
            // 一律不触发，也绝不会去断其它设备。
            BluetoothDevice active = null;
            try { active = host.activeDevice(); } catch (Throwable ignored) {}
            if (active == null || !addr.equals(active.getAddress())) return;

            int rate = current.getSampleRate();
            Integer prev = lastSeenRate.get(addr);
            if (prev == null) {
                lastSeenRate.put(addr, rate);
                log("stage=l2hc_rate baseline addr=" + addr + " rate=" + rate);
                return;
            }
            if (prev == rate) return;
            long now = System.currentTimeMillis();
            // 只认用户显式速率请求，排除纠偏 / 默认回落。
            int request = L2hcNative.nativeLastRateRequest();
            boolean explicit = request == 2 || request == 8;
            Long quiet = reconnectQuietUntil.get(addr);
            if (quiet != null && now < quiet && !explicit) {
                // 重连静默期 + 无显式请求 = 重连瞬态，只同步基线不动作。
                // 但有显式请求时说明是用户在静默期内真实又切了一次，必须处理，
                // 否则那次 reconfig 会无声（17:04:48 失败）。
                lastSeenRate.put(addr, rate);
                log("stage=l2hc_rate reconnect_quiet addr=" + addr + " rate=" + rate);
                return;
            }
            lastSeenRate.put(addr, rate);  // 更新基线到新值

            Long last = rateRenegoAt.get(addr);
            // 冷却只对非显式请求生效；用户主动切换（explicit）必须每次都处理，
            // 否则快速连切时后一次被冷却吞掉 → reconfig 无声。
            if (!explicit && last != null && now - last < RATE_RENEGO_COOLDOWN_MS) {
                log("stage=l2hc_rate switch_cooldown addr=" + addr + " rate=" + rate
                        + " request=" + request);
                return;
            }
            if (!explicit) {
                log("stage=l2hc_rate switch_ignore_no_request addr=" + addr
                        + " rate=" + rate + " request=" + request);
                return;
            }
            // 先把偏好同步到用户刚选的速率：无论走 reconfig 自愈还是物理重连，
            // 都要让 native/autoSelect 按用户刚选的速率建链。
            // 关键：用本次协商到的实际 rate（current.getSampleRate），不用
            // nativeLastRateRequest —— 后者是上次协商留下的旧值，切 48k 时它还
            // 停在上一次的 8(96k)，会把用户刚选的 48k 偏好污染回 96k。
            // request 只用于确认"是用户主动切"（explicit），不用于取值。
            int wantHz = highestRateHz(rate);
            if (wantHz == 0) wantHz = rateHzFromRequest(request);  // 兜底
            setRatePreference(wantHz);
            log("stage=l2hc_rate switch_pref_updated addr=" + addr + " hz=" + wantHz
                    + " rate=0x" + Integer.toHexString(rate) + " req=" + request);

            rateRenegoAt.put(addr, now);
            if (!reconfigObserving.add(addr)) return;  // 已在观察窗口内
            log("stage=l2hc_rate switch_observe_start addr=" + addr + " from=" + prev
                    + " to=" + rate + " request=" + request);
            final BluetoothDevice target = device;

            // reconfig 优先：poll 帧输出。只要验收窗口内出现持续出帧，就判定
            // reconfig 自愈成功，跳过物理重连（更快、无断连感）。只有帧一直停滞
            // 才降级到物理断连重连这条更慢但更彻底的兜底路径。
            final long[] aliveStreak = {0};
            final int[] polls = {0};
            final int maxPolls = (int) (RECONFIG_OBSERVE_MS / RECONFIG_POLL_MS);
            Runnable observe = new Runnable() {
                @Override public void run() {
                    if (!reconfigObserving.contains(addr)) return;  // 已被其它路径清理
                    int since = 0;
                    try { since = L2hcNative.nativeMsSinceLastFrame(); }
                    catch (Throwable ignored) { since = 0x7fffffff; }
                    // 设备可能已断开：这时未曾出帧，交给连接监听处理，不再观察。
                    if (since <= RECONFIG_FRAME_ALIVE_MS) {
                        aliveStreak[0]++;
                    } else {
                        aliveStreak[0] = 0;
                    }
                    polls[0]++;
                    // 连续若干次都在出帧 → reconfig 自愈成功。
                    if (aliveStreak[0] >= 3) {
                        reconfigObserving.remove(addr);
                        reconnectQuietUntil.put(addr,
                                System.currentTimeMillis() + RECONNECT_QUIET_MS);
                        log("stage=l2hc_rate switch_reconfig_ok addr=" + addr
                                + " polls=" + polls[0] + " skip_physical_reconnect=1");
                        return;
                    }
                    if (polls[0] >= maxPolls) {
                        // 超时仍无帧 → 帧停滞，降级物理重连。
                        reconfigObserving.remove(addr);
                        log("stage=l2hc_rate switch_reconfig_stalled addr=" + addr
                                + " polls=" + polls[0] + " last_frame_age_ms=" + since
                                + " fallback=physical_reconnect");
                        pendingReconnect.add(addr);
                        try {
                            host.disconnectA2dp(target);
                            log("stage=l2hc_rate reconnect_disconnect_sent addr=" + addr);
                        } catch (Throwable error) {
                            // 断连失败：清 pending，回退到不动作，绝不重试造成震荡。
                            pendingReconnect.remove(addr);
                            log("stage=l2hc_rate reconnect_disconnect_error=" + error);
                        }
                        return;
                    }
                    host.handler.postDelayed(this, RECONFIG_POLL_MS);
                }
            };
            host.handler.postDelayed(observe, RECONFIG_POLL_MS);
        });

        host.addConnectionListener((device, state) -> {
            if (device == null) return;
            final String addr = device.getAddress();
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                // 断连后清基线：重连后重建，避免把连接瞬态当切换。
                // 注意不清 rateRenegoAt（冷却），避免重连瞬态立刻二次触发。
                lastSeenRate.remove(addr);
                // 观察窗口内设备断开：清掉观察标记，避免残留挡住下次切换。
                reconfigObserving.remove(addr);
                if (pendingReconnect.contains(addr)) {
                    log("stage=l2hc_rate reconnect_disconnected addr=" + addr);
                    // 延迟回连，给栈一点时间完成断开清理。
                    host.handler.postDelayed(() -> {
                        try {
                            // 用目标速率预设基线：重连后 codec callback 可能迟到，
                            // 若等它来记基线，用户在 callback 前再切采样率就会被
                            // 当成冷连接而漏掉。目标速率 = 断连时已写入的偏好。
                            int prefHz = savedRateHz();
                            int targetRate = sampleRateBit(prefHz);
                            lastSeenRate.put(addr, targetRate);
                            reconnectQuietUntil.put(addr,
                                    System.currentTimeMillis() + RECONNECT_QUIET_MS);
                            log("stage=l2hc_rate reconnect_baseline_set addr=" + addr
                                    + " rate=" + targetRate);
                            host.connectA2dp(device);
                            log("stage=l2hc_rate reconnect_connect_sent addr=" + addr);
                        } catch (Throwable error) {
                            log("stage=l2hc_rate reconnect_connect_error=" + error);
                        } finally {
                            pendingReconnect.remove(addr);
                        }
                    }, 800);
                }
                return;
            }
            if (state != BluetoothProfile.STATE_CONNECTED) return;
            // 冷连接后 codec 协商稳定（Echo1 需几百毫秒）再预设基线。
            // 否则"开机后第一次切采样率"会和基线建立撞车：切换值被当成基线
            // 吞掉，检测不到变化 → 不重连 → 无声（17:00:12 第一次异常）。
            // 只在 L2HC 已成为 current codec 时记，避免记到 AAC 的速率。
            host.handler.postDelayed(() -> {
                try {
                    BluetoothCodecStatus st = host.codecStatus(device);
                    BluetoothCodecConfig cfg = st == null ? null : st.getCodecConfig();
                    if (cfg == null || !CODEC.matches(cfg)) return;
                    if (lastSeenRate.containsKey(addr)) return;  // 已有基线不覆盖
                    int r = cfg.getSampleRate();
                    lastSeenRate.put(addr, r);
                    log("stage=l2hc_rate conn_baseline_set addr=" + addr + " rate=" + r);
                } catch (Throwable ignored) {}
            }, 2000);
        });
        log("stage=l2hc_rate_switch_reconn installed=1");
    }

    /**
     * 每次连接后确定性地选中 L2HC，作为 Echo1 时序抖动的兜底。使用标准
     * setCodecConfigPreference API，且只在 L2HC 已经可选时才动作，所以对方从不提供
     * L2HC 时它是空操作。不重连：重连已被证实会破坏 AVDTP 链路。
     *
     * 需要两个触发器，因为冷启动是一场竞态：ROM 在 Connecting 那一刻选中 AAC，
     * 那时 selectable 只有 AAC；L2HC 要到几百毫秒后 Echo1 交换完成才出现。
     * (1) codec-status 回调对每次协商更新立即反应。
     * (2) 连接时的兜底在 CONNECTED 后主动重查几次 codecStatus，这样即使
     *     之后没有回调，迟到的 L2HC 能力也不会被漏掉。每次检查都重新读取
     *     *实时*状态，而不是信任可能过期的回调快照。
     *     每设备短冷却避免回调风暴形成循环。
     *
     */
    private static void registerAutoSelect(BluetoothHost host) {
        Map<String, Long> lastSelect = new ConcurrentHashMap<>();
        int[] checks = {0};

        // trySelect 重新读取实时状态，因此两个触发器都能安全地调用它。
        class Selector {
            void trySelect(BluetoothDevice device, String reason) {
                if (device == null) return;
                try {
                    BluetoothCodecStatus status = host.codecStatus(device);
                    if (status == null) return;
                    final boolean sel = isSelectable(status, CODEC);
                    final boolean cur = isCurrentCodec(status, CODEC);
                    if (checks[0]++ < 80)
                        log("stage=l2hc_autosel_check reason=" + reason + " sel=" + sel
                                + " cur=" + cur + " addr=" + device.getAddress());
                    // 栈还没准备好（L2HC 不可选 / 强制 SBC 还在）时不动作。
                    if (!sel || !hasMandatory(status)) return;
                    int prefHz = savedRateHz();
                    final boolean firstTime = prefHz == 0;
                    if (firstTime) {
                        // 首次无用户偏好：按耳机声明的最高档设默认并持久化，
                        // 之后一直用这个值（用户改过偏好后 savedRateHz 非 0）。
                        int peerMax = peerMaxRateHz(status);
                        int defaultHz = peerMax != 0 ? peerMax : 48000;  // 兜底 48k
                        setRatePreference(defaultHz);
                        log("stage=l2hc_rate first_default addr=" + device.getAddress()
                                + " hz=" + defaultHz + " peer_max=" + peerMax);
                    }
                    final String addr = device.getAddress();
                    final long now = System.currentTimeMillis();
                    final Long prev = lastSelect.get(addr);
                    if (prev != null && now - prev < 1500L) return;
                    lastSelect.put(addr, now);
                    final BluetoothCodecStatus live = status;
                    host.handler.post(() -> {
                        try {
                            if (!cur && !kRespectPeerCodec) {
                                // 旧强切基线（kRespectPeerCodec=false）：主动把 L2HC 选为 current codec。
                                // 采样率完全交给 switch/纠偏/首次默认，避免与用户切换竞态——
                                // autoSelect 写采样率曾导致切48k被写回96k（21:13 实测）。
                                // 按 AOSP 恒写框架偏好让 MIUI 显示 L2HC，采样率用偏好值。
                                int selectedBit = sampleRateBit(savedRateHz());
                                BluetoothCodecConfig selected = null;
                                for (BluetoothCodecConfig candidate : live.getCodecsSelectableCapabilities()) {
                                    if (CODEC.matches(candidate)) { selected = candidate; break; }
                                }
                                if (selected != null) {
                                    final int prio = preferPriority(live, selected);
                                    host.setCodecConfigPreference(device, BluetoothHost.codecConfig(
                                            selected, selectedBit, prio));
                                    log("stage=l2hc_auto_select_prio prio=" + prio);
                                } else host.selectCodec(device, CODEC.index);
                                log("stage=l2hc_auto_select addr=" + addr
                                        + " index=" + CODEC.index + " reason=" + reason
                                        + " select_codec_only=1");
                            } else if (!cur && kRespectPeerCodec) {
                                // 尊重耳机抢跑结果：当前非 L2HC（用户关了 L2HC 开关），不强切。
                                // 记一条与强切打点同格式的日志，便于回放脚本区分"本可强切但被尊重跳过"。
                                log("stage=l2hc_auto_select addr=" + addr
                                        + " index=" + CODEC.index + " reason=" + reason
                                        + " respect_peer=1");
                            }
                            // cur=true（已是 L2HC）：采样率不归 autoSelect 管，直接返回。
                            // 采样率不符由 registerQuality 的纠偏逻辑处理，它有完整的
                            // 节流/防震荡门控，且不与用户切换的 codec callback 抢写。
                        } catch (Throwable error) {
                            log("stage=l2hc_auto_select error=" + error);
                        }
                    });
                } catch (Throwable error) {
                    log("stage=l2hc_autosel_error reason=" + reason + " error=" + error);
                }
            }
        }
        final Selector selector = new Selector();

        // (1) 对任何 codec 配置变化立即反应。
        host.addCodecListener((device, status) -> {
            if (status == null) return;
            selector.trySelect(device, "codec_cb");
        });

        // (2) 冷启动兜底：CONNECTED 后 Echo1 需要几百毫秒才能让
        //     耳机上报 L2HC。轮询几次，确保迟到的能力一定被处理。
        host.addConnectionListener((device, state) -> {
            if (device == null) return;
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                // 新连接重新给采样率纠偏机会（每连接最多 3 次）。
                rateCorrectTries.remove(device.getAddress());
                rateCorrectAt.remove(device.getAddress());
                return;
            }
            if (state != BluetoothProfile.STATE_CONNECTED) return;
            for (final int delay : new int[]{500, 1500, 3500}) {
                host.handler.postDelayed(
                        () -> selector.trySelect(device, "conn+" + delay), delay);
            }
        });
        log("stage=l2hc_auto_select installed=1 respect_peer=" + kRespectPeerCodec);
    }

    private static boolean isCurrentCodec(BluetoothCodecStatus status, CodecInfo codec) {
        try {
            BluetoothCodecConfig current = status.getCodecConfig();
            return current != null && codec.matches(current);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isSelectable(BluetoothCodecStatus status, CodecInfo codec) {
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (codec.matches(candidate)) return true;
        }
        return false;
    }

    /** 在强制的 SBC codec 变为可选之前，栈会拒绝 preference。 */
    private static boolean hasMandatory(BluetoothCodecStatus status) {
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (candidate.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC) return true;
        }
        return false;
    }

    /** 在开发者选项里选中的码率档位；持久化以便进程重启后保留。 */
    /**
     * 显示表实际条目数（含自适应项）。档位数随耳机声明的码率+超频档变化，
     * mode 的合法范围必须是动态的：写死 <=4 会把 mode=5（960 超频档）钳成 0，
     * 表现为「选 960 变自适应」。还没起流时表为空，返回 1（只有自适应）。
     */
    private static int displayEntryCount() {
        int[] pairs = L2hcNative.nativeDisplayEntries();
        int n = pairs != null ? pairs.length / 2 : 0;
        return n > 0 ? n : 1;
    }

    private static int clampMode(int candidate) {
        int max = displayEntryCount() - 1;
        return candidate >= 0 && candidate <= max ? candidate : 0;
    }

    /**
     * 目标 kbps → 显示表 mode 索引。显示表是 [role, kbps] 对，第 0 项恒为自适应；
     * 从索引 1 起找 kbps 完全相等的档位。找不到（该档还没进表/起流）返回 0=自适应，
     * 永不越界。独立 App 用它把「320/640/960」翻译成 setQualityMode 的档位。
     */
    private static int modeForKbps(int kbps) {
        if (kbps <= 0) return 0;
        int[] pairs = L2hcNative.nativeDisplayEntries();
        if (pairs == null) return 0;
        // 先找固定档（跳过第 0 项自适应：它与声明最高档同值，抢到它会把
        // 用户选的固定 320 变成自适应，遇拥塞还会自动降档）。
        for (int i = 3; i < pairs.length; i += 2) {
            if (pairs[i] == kbps) return i / 2;
        }
        // 再退回看自适应项（仅当该码率只出现在第 0 项）。
        if (pairs.length > 1 && pairs[1] == kbps) return 0;
        return 0;
    }

    /**
     * 独立 App 的码率控制：直接按 kbps 下发到 native（nativeSetTargetKbps），
     * 不再经过「显示表 -> mode 索引」：显示表只在起流时构建，未起流或重连窗口内
     * 表为空，按 mode 映射会把 640/960 算成 0（自适应=320），表现就是选什么都锁死 320。
     */
    private static void applyKbps(Context context, int kbps, SharedPreferences prefs) {
        final int target = kbps > 0 ? kbps : 0;
        L2hcNative.nativeSetTargetKbps(target);
        qualityMode = modeForKbps(target);  // 仅用于回显 / 兼容旧字段
        if (prefs != null) {
            prefs.edit().putInt(PREF_TARGET_KBPS, target)
                    .putInt(PREF_QUALITY, qualityMode).apply();
        }
        log("stage=l2hc_kbps requested=" + target + " mode=" + qualityMode);
        broadcastState(context);
    }

    private static void setQualityMode(Context context, int mode, SharedPreferences prefs) {
        qualityMode = clampMode(mode);
        L2hcNative.nativeSetQualityMode(qualityMode);
        if (prefs != null) prefs.edit().putInt(PREF_QUALITY, qualityMode).apply();
        log("stage=l2hc_quality applied=" + qualityMode + " persisted=" + (prefs != null));
        broadcastState(context);
    }

    /** 把一次 codec 协商结果同步到静态字段，broadcastState 用它回显当前链路。 */
    private static void updateLinkState(BluetoothCodecConfig config) {
        if (config == null) return;
        if (CODEC.matches(config)) {
            currentCodecName = "L2HC";
        } else {
            int type = config.getCodecType();
            if (type == BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC) currentCodecName = "AAC";
            else if (type == BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC) currentCodecName = "SBC";
            else currentCodecName = "0x" + Integer.toHexString(type);
        }
        currentRateHz = highestRateHz(config.getSampleRate());
        int bits = config.getBitsPerSample();
        if ((bits & BluetoothCodecConfig.BITS_PER_SAMPLE_32) != 0) currentBits = 32;
        else if ((bits & BluetoothCodecConfig.BITS_PER_SAMPLE_24) != 0) currentBits = 24;
        else if ((bits & BluetoothCodecConfig.BITS_PER_SAMPLE_16) != 0) currentBits = 16;
        else currentBits = 0;
        syncSpatialEngine();
    }

    /** 当前链路是不是 AAC（华为原版「独立空间音频」只在 AAC 链路上由耳机端固件渲染）。 */
    private static boolean isAacCodec(String name) {
        return "AAC".equalsIgnoreCase(name);
    }

    /**
     * 按实际协商出的编解码器决定空间音效由哪一端渲染：
     *  - AAC：华为原版（耳机端渲染 + 耳机 IMU 头部跟踪）。手机端 Dolby 阶段必须关闭，
     *    否则会与耳机固件二次空间化；
     *  - 非 AAC（L2HC 等）：手机端 Dolby 阶段承接（头部跟踪时头姿由 App 从耳机 43/89
     *    经 PoseLink 送进来）。
     * 与 {@link #applySpatial} / {@link #updateLinkState} 一起保证切换 codec 时引擎同步。
     */
    private static void syncSpatialEngine() {
        final int mode = spatialMode;
        final boolean phone = mode != 0 && !isAacCodec(currentCodecName);
        final int stageMode = phone ? mode : 0;
        final String engine = mode == 0 ? "off" : (phone ? "phone_dolby" : "huawei_native");
        final String key = engine + "|" + mode + "|" + currentCodecName;
        if (key.equals(engineLoggedKey)) return;
        engineLoggedKey = key;
        L2hcNative.nativeSetSpatialMode(stageMode);
        NativeBridge.setSpatial(phone);
        log("stage=l2hc_spatial engine=" + engine + " mode=" + mode
                + " stage_mode=" + stageMode + " codec=" + currentCodecName);
    }

    private static BluetoothCodecConfig findSelectable(BluetoothCodecStatus status, int codecType) {
        if (status == null) return null;
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (candidate.getCodecType() == codecType) return candidate;
        }
        return null;
    }

    private static BluetoothCodecConfig findSelectableL2hc(BluetoothCodecStatus status) {
        if (status == null) return null;
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (CODEC.matches(candidate)) return candidate;
        }
        return null;
    }

    /**
     * 目标 codec 偏好要用的优先级：必须严格高于当前所有 selectable codec 的优先级
     * （含 L2HC 注入槽位 1200000）。栈按优先级选 codec；AAC 默认只有 1000~2001，
     * setCodecConfigPreference 会把它规格化为 HIGHEST(1000000)，仍低于 L2HC 的
     * 1200000，导致请求切 AAC 后栈仍选回 L2HC（真机日志 reached=false codec=L2HC）。
     */
    private static int preferPriority(BluetoothCodecStatus status, BluetoothCodecConfig candidate) {
        int max = Math.max(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST, 1200000);
        if (candidate != null) max = Math.max(max, candidate.getCodecPriority());
        if (status != null) {
            for (BluetoothCodecConfig c : status.getCodecsSelectableCapabilities()) {
                if (c != null) max = Math.max(max, c.getCodecPriority());
            }
        }
        return max + 1;
    }

    /** AAC 候选里挑一个它声明支持的采样率位（单个位，优先 48 kHz，其次 44.1 kHz）。 */
    private static int aacSampleRate(BluetoothCodecConfig candidate) {
        int rates = candidate.getSampleRate();
        if ((rates & BluetoothCodecConfig.SAMPLE_RATE_48000) != 0) {
            return BluetoothCodecConfig.SAMPLE_RATE_48000;
        }
        if ((rates & BluetoothCodecConfig.SAMPLE_RATE_44100) != 0) {
            return BluetoothCodecConfig.SAMPLE_RATE_44100;
        }
        if ((rates & BluetoothCodecConfig.SAMPLE_RATE_96000) != 0) {
            return BluetoothCodecConfig.SAMPLE_RATE_96000;
        }
        if ((rates & BluetoothCodecConfig.SAMPLE_RATE_88200) != 0) {
            return BluetoothCodecConfig.SAMPLE_RATE_88200;
        }
        return BluetoothCodecConfig.SAMPLE_RATE_48000;
    }

    /**
     * App 请求切换编解码器（"l2hc" / "aac"）。
     *
     * 2026-12-21：空间音效改为「华为原版（耳机端渲染 + 耳机 IMU 头部跟踪）」，而华为固件的
     * 独立空间音频只在 AAC 链路上生效，所以 AAC 必须能切过去：
     *   1. 原地 setCodecConfigPreference（标准框架路径）；
     *   2. 1.6 秒后复核是否落到目标 codec，且原本在播放时仍处于播放（isA2dpPlaying）；
     *   3. 复核失败 = 自愈 hook 未命中 / 流仍冻结 → 物理断开重连，在新连接上再下发一次
     *      偏好（最多 2 轮，避免反复重连）。
     * 安全网：core 的 is_aidl_enabled() 调用点 hook 会把 MIUI 的「Ignore calling
     * startSession()」旁路推回 AOSP 的 start_session() 恢复链（docs/codec-switch-fix-plan.md
     * §4.9.5(a)），正常情况下第 1 步即可原地自愈，不需要断连。
     */
    private static void applyCodecRequest(Context context, String codec) {
        BluetoothHost host = hostRef;
        if (host == null) return;
        final boolean wantAac = "aac".equalsIgnoreCase(codec);
        final boolean wantL2hc = "l2hc".equalsIgnoreCase(codec);
        if (!wantAac && !wantL2hc) {
            log("stage=l2hc_codec ignore_unknown=" + codec);
            broadcastState(context);
            return;
        }
        ++codecRequestSeq;
        final String target = wantAac ? "AAC" : "L2HC";
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null) {
                log("stage=l2hc_codec no_active_device target=" + target);
                broadcastState(context);
                return;
            }
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current != null) updateLinkState(current);
            final boolean already = wantAac
                    ? (current != null && current.getCodecType()
                            == BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC)
                    : (current != null && CODEC.matches(current));
            if (already) {
                setL2hcSelectable(!wantAac);
                log("stage=l2hc_codec already=" + target);
                broadcastState(context);
                return;
            }
            final String addr = device.getAddress();
            final BluetoothCodecConfig candidate;
            final int rateMask;
            final int rateHz;
            if (wantAac) {
                candidate = findSelectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC);
                rateMask = candidate != null ? aacSampleRate(candidate)
                        : BluetoothCodecConfig.SAMPLE_RATE_48000;
                rateHz = highestRateHz(rateMask);
            } else {
                int saved = savedRateHz();
                rateHz = saved != 0 ? saved : 48000;
                setRatePreference(rateHz);
                candidate = findSelectableL2hc(status);
                rateMask = sampleRateBit(rateHz);
            }
            if (candidate == null) {
                log("stage=l2hc_codec switch target=" + target
                        + " not_selectable=1 hz=" + rateHz);
                if (wantL2hc) requestReconnect(host, device, "codec_l2hc_no_candidate");
                broadcastState(context);
                return;
            }
            // 切之前记录流是否本来在发包：切完后用 AVDT 成功写计数/最近写时间判定
            // 写路径是否真的恢复（不再依赖 isA2dpPlaying，ROM 冻结时它仍可能报 true）。
            final boolean wasActive = streamActiveNow(host, device);
            final long writesAtStart = writeCountSafe();
            final int priority = preferPriority(status, candidate);
            setL2hcSelectable(!wantAac);
            host.setCodecConfigPreference(device,
                    BluetoothHost.codecConfig(candidate, rateMask, priority));
            log("stage=l2hc_codec switch target=" + target + " via=inplace hz=" + rateHz
                    + " prio=" + priority + aidlDiag()
                    + " was_active=" + wasActive + " addr=" + addr);
            verifyCodecSwitch(host, device,
                    new CodecSwitch(wantAac, rateHz, wasActive, writesAtStart),
                    CODEC_SWITCH_VERIFY_MS);
        } catch (Throwable error) {
            log("stage=l2hc_codec error=" + error);
        }
        broadcastState(context);
    }

    /** 成功 AVDT 发包计数（任意 codec 通用）；native 不可用时返回 -1。 */
    private static long writeCountSafe() {
        try {
            return L2hcNative.nativeWriteReqCount();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /** 控制 L2HC 是否参与 codec 选择（false=请求 AAC 时让栈能选到 AAC）。 */
    private static void setL2hcSelectable(boolean allowed) {
        try {
            L2hcNative.nativeSetL2hcSelectable(allowed);
        } catch (Throwable ignored) {
        }
    }

    /** aidl bypass 诊断串：state=安装状态 calls=hook 被调用次数。 */
    private static String aidlDiag() {
        try {
            return " aidl_state=" + L2hcNative.nativeAidlBypassState()
                    + " aidl_calls=" + L2hcNative.nativeAidlHookCalls();
        } catch (Throwable ignored) {
            return " aidl_state=? aidl_calls=?";
        }
    }

    /** 距最近一次成功 AVDT 发包的毫秒数；native 不可用时返回 -1。 */
    private static int lastWriteAgeSafe() {
        try {
            return L2hcNative.nativeMsSinceLastWrite();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** 当前是否真的在发包（播放中）。优先用 native AVDT 写时间，兜底才看 isA2dpPlaying。 */
    private static boolean streamActiveNow(BluetoothHost host, BluetoothDevice device) {
        final int age = lastWriteAgeSafe();
        if (age >= 0) return age <= STREAM_ACTIVE_GAP_MS;
        try {
            final Boolean playing = host.a2dpPlaying(device);
            return playing == null || playing;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 延迟复核一次 codec 切换结果；未达成或写路径冻结则自动物理重连并在新连接上再试一轮。 */
    private static void verifyCodecSwitch(final BluetoothHost host, final BluetoothDevice device,
                                          final CodecSwitch pending, final long delayMs) {
        host.handler.postDelayed(() -> {
            try {
                final String target = pending.wantAac ? "AAC" : "L2HC";
                final String addr = device.getAddress();
                BluetoothCodecStatus status = host.codecStatus(device);
                BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
                if (current != null) updateLinkState(current);
                final boolean reached = pending.wantAac
                        ? (current != null && current.getCodecType()
                                == BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC)
                        : (current != null && CODEC.matches(current));
                final long writesNow = writeCountSafe();
                final int writeAge = lastWriteAgeSafe();
                final long writesDelta = writesNow >= 0 && pending.writesAtStart >= 0
                        ? writesNow - pending.writesAtStart : -1L;
                boolean streamOk = true;
                if (pending.wasActive) {
                    if (writesNow >= 0 && pending.writesAtStart >= 0 && writeAge >= 0) {
                        // 写路径恢复 = 本窗口内有新的成功发包，且最后一包足够新。
                        streamOk = writesDelta > 0 && writeAge <= STREAM_ALIVE_AFTER_SWITCH_MS;
                    } else {
                        final Boolean playing = pending.wantAac
                                ? host.a2dpPlaying(device) : null;
                        streamOk = playing == null || playing;
                    }
                }
                if (reached && streamOk) {
                    reapplyOnReconnect.remove(addr);
                    log("stage=l2hc_codec switch target=" + target + " result=ok codec="
                            + currentCodecName + " was_active=" + pending.wasActive
                            + " writes_delta=" + writesDelta + " last_write_age=" + writeAge);
                    broadcastState(host.context);
                    return;
                }
                ++pending.attempts;
                log("stage=l2hc_codec switch target=" + target
                        + " result=verify_failed codec=" + currentCodecName
                        + " reached=" + reached + " was_active=" + pending.wasActive
                        + " writes_delta=" + writesDelta + " last_write_age=" + writeAge
                        + " attempt=" + pending.attempts);
                if (pending.attempts == 1) {
                    // 自愈 hook 没命中或流仍冻结：自动物理重连，新连接上重新下发偏好。
                    reapplyOnReconnect.put(addr, pending);
                    requestReconnect(host, device, pending.wantAac
                            ? "codec_aac_fallback" : "codec_l2hc_fallback");
                } else {
                    reapplyOnReconnect.remove(addr);
                    log("stage=l2hc_codec switch target=" + target + " give_up=1");
                }
            } catch (Throwable error) {
                log("stage=l2hc_codec verify_error=" + error);
            }
        }, delayMs);
    }

    /** 物理重连后的新连接上重新下发一次目标 codec 的偏好（最多一轮）。 */
    private static void reapplyCodecPreference(BluetoothHost host, BluetoothDevice device,
                                               CodecSwitch pending, String reason) {
        try {
            final String target = pending.wantAac ? "AAC" : "L2HC";
            final String addr = device.getAddress();
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current != null) updateLinkState(current);
            final boolean already = pending.wantAac
                    ? (current != null && current.getCodecType()
                            == BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC)
                    : (current != null && CODEC.matches(current));
            if (already) {
                reapplyOnReconnect.remove(addr);
                setL2hcSelectable(!pending.wantAac);
                log("stage=l2hc_codec reapply target=" + target + " already=1 reason=" + reason);
                broadcastState(host.context);
                return;
            }
            final BluetoothCodecConfig candidate;
            final int rateMask;
            if (pending.wantAac) {
                candidate = findSelectable(status, BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC);
                rateMask = candidate != null ? aacSampleRate(candidate)
                        : BluetoothCodecConfig.SAMPLE_RATE_48000;
            } else {
                candidate = findSelectableL2hc(status);
                rateMask = sampleRateBit(pending.rateHz);
            }
            if (candidate == null) {
                reapplyOnReconnect.remove(addr);
                log("stage=l2hc_codec reapply target=" + target + " not_selectable=1 reason=" + reason);
                return;
            }
            pending.wasActive = streamActiveNow(host, device);
            pending.writesAtStart = writeCountSafe();
            final int priority = preferPriority(status, candidate);
            setL2hcSelectable(!pending.wantAac);
            host.setCodecConfigPreference(device,
                    BluetoothHost.codecConfig(candidate, rateMask, priority));
            log("stage=l2hc_codec reapply target=" + target + " via=inplace hz=" + pending.rateHz
                    + " prio=" + priority + aidlDiag()
                    + " was_active=" + pending.wasActive + " reason=" + reason);
            // 新连接上同样复核一次；再失败就放弃（attempts=2 → give_up）。
            verifyCodecSwitch(host, device, pending, CODEC_SWITCH_VERIFY_MS);
        } catch (Throwable error) {
            log("stage=l2hc_codec reapply_error=" + error);
            reapplyOnReconnect.remove(device.getAddress());
        }
    }

    /** 断开再回连该设备（异步），恢复无声音频或让新 codec/采样率走冷启动协商。 */
    private static void requestReconnect(BluetoothHost host, BluetoothDevice device,
                                         String reason) {
        final String addr = device.getAddress();
        final Reconnect state = new Reconnect(device, reason);
        reconnectPending.put(addr, state);
        connectedAddrs.remove(addr);
        try {
            host.disconnectA2dp(device);
            log("stage=l2hc_reconnect disconnect_sent reason=" + reason + " addr=" + addr);
        } catch (Throwable error) {
            log("stage=l2hc_reconnect disconnect_error reason=" + reason + " error=" + error);
        }
        // 兜底：若断连事件没来（或设备已断开）1.8 秒后直接开始回连尝试。
        host.handler.postDelayed(() -> {
            if (reconnectPending.get(addr) != state || state.disconnectSeen) return;
            log("stage=l2hc_reconnect disconnect_event_missing reason=" + reason + " addr=" + addr);
            scheduleConnectAttempt(host, state, 0L);
        }, 1800L);
    }

    /** 回连尝试：失败/未连上时最多重试 4 次，避免一次 connect 被栈拒绝就永久卡死。 */
    private static void scheduleConnectAttempt(BluetoothHost host, final Reconnect state,
                                               long delayMs) {
        final String addr = state.device.getAddress();
        if (reconnectPending.get(addr) != state) return;
        if (state.connectAttempts >= 4) {
            reconnectPending.remove(addr, state);
            log("stage=l2hc_reconnect connect_give_up reason=" + state.reason + " addr=" + addr);
            return;
        }
        ++state.connectAttempts;
        final int attempt = state.connectAttempts;
        host.handler.postDelayed(() -> {
            if (reconnectPending.get(addr) != state) return;
            try {
                host.connectA2dp(state.device);
                log("stage=l2hc_reconnect connect_sent reason=" + state.reason
                        + " attempt=" + attempt + " addr=" + addr);
            } catch (Throwable error) {
                log("stage=l2hc_reconnect connect_error reason=" + state.reason
                        + " attempt=" + attempt + " error=" + error);
            }
            // 2.3 秒后仍未连上则继续下一次尝试（连接可能在断开清理窗口内被栈拒绝）。
            host.handler.postDelayed(() -> {
                if (reconnectPending.get(addr) != state) return;
                if (connectedAddrs.contains(addr)) return;
                scheduleConnectAttempt(host, state, 0L);
            }, 2300L);
        }, delayMs);
    }

    /**
     * App 请求切换 L2HC 采样率（等同开发者选项的「采样率」下拉）：写 native 偏好 + Prefs，
     * 若当前正是 L2HC 连接则用 setCodecConfigPreference 带目标采样率触发重协商
     * （与开发者选项同路径：框架 reconfig + native session_restart 让 port rate 跟随）。
     */
    private static void applyRateRequest(Context context, int rateHz) {
        if (rateHz != 44100 && rateHz != 48000 && rateHz != 88200 && rateHz != 96000) {
            log("stage=l2hc_rate ui_set_invalid=" + rateHz);
            broadcastState(context);
            return;
        }
        setRatePreference(rateHz);
        BluetoothHost host = hostRef;
        if (host == null) {
            broadcastState(context);
            return;
        }
        try {
            BluetoothDevice device = host.activeDevice();
            if (device == null) {
                log("stage=l2hc_rate ui_set hz=" + rateHz + " no_active_device=1");
                broadcastState(context);
                return;
            }
            BluetoothCodecStatus status = host.codecStatus(device);
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current != null) updateLinkState(current);
            if (current == null || !CODEC.matches(current)) {
                // 当前不是 L2HC（例如 AAC 下开空间音效）：只保存偏好，切回 L2HC 时生效。
                log("stage=l2hc_rate ui_set hz=" + rateHz + " stored_only=1 codec="
                        + currentCodecName);
                broadcastState(context);
                return;
            }
            if (highestRateHz(current.getSampleRate()) == rateHz) {
                log("stage=l2hc_rate ui_set hz=" + rateHz + " already=1");
                broadcastState(context);
                return;
            }
            BluetoothCodecConfig candidate = findSelectableL2hc(status);
            if (candidate == null) {
                log("stage=l2hc_rate ui_set hz=" + rateHz + " no_candidate=1");
                broadcastState(context);
                return;
            }
            setL2hcSelectable(true);
            host.setCodecConfigPreference(device, BluetoothHost.codecConfig(
                    candidate, sampleRateBit(rateHz), preferPriority(status, candidate)));
            log("stage=l2hc_rate ui_set hz=" + rateHz + " addr=" + device.getAddress());
        } catch (Throwable error) {
            log("stage=l2hc_rate ui_set_error=" + error);
        }
        broadcastState(context);
    }

    /** 把当前档位 + 显示档位表（role/kbps 对）发给 Settings 与独立 App，供两处 UI 回显。 */
    private static void broadcastState(Context context) {
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        // 状态查询顺便刷新一次当前链路：蓝牙进程刚启动还没有 codec 回调时也能回显。
        if (currentCodecName.isEmpty() && hostRef != null) {
            try {
                BluetoothDevice active = hostRef.activeDevice();
                if (active != null) {
                    BluetoothCodecStatus st = hostRef.codecStatus(active);
                    if (st != null) updateLinkState(st.getCodecConfig());
                }
            } catch (Throwable ignored) {
            }
        }
        int[] ladder = L2hcNative.nativeDisplayEntries();
        // 实际生效码率与请求档位分开上报：选了 960 但 vendor 拒绝配置时，
        // 界面必须如实显示仍在 320，而不是假装「已生效」。
        int actualKbps = L2hcNative.nativeActiveBitrateKbps();
        // so 内部读回码率：诊断 so 是否真的接受了高码率。包在 try 里，
        // 老版 native 库没有这个符号时抛 UnsatisfiedLinkError，不影响主状态回发。
        int readbackKbps;
        try {
            readbackKbps = L2hcNative.nativeReadbackBitrateKbps();
        } catch (Throwable ignored) {
            readbackKbps = 0;
        }
        // 距上一帧的毫秒数：让界面能区分「已配置码率但没在播放」与「正在以该码率出帧」。
        // 单看码率数字无法判断是否在推流，用户明确需要这个信号。
        int lastFrameMs;
        try {
            lastFrameMs = L2hcNative.nativeMsSinceLastFrame();
        } catch (Throwable ignored) {
            lastFrameMs = Integer.MAX_VALUE;  // native 不可用时按「从未出帧」处理
        }
        // 显式目标码率（0=自适应）：App 用它回显「已请求」，
        // 与 actualKbps 区分开，能直接看出请求与生效是否一致。
        int targetKbps;
        try {
            targetKbps = L2hcNative.nativeTargetKbps();
        } catch (Throwable ignored) {
            targetKbps = 0;
        }
        // 最近一帧的封包形状：让界面确认高码率帧是完整交给栈，还是被自己切片。
        int frameBytes = 0;
        int packetCount = 0;
        int fragmentCount = 0;
        try {
            frameBytes = L2hcNative.nativeLastFrameBytes();
            packetCount = L2hcNative.nativeLastPacketCount();
            fragmentCount = L2hcNative.nativeLastFragmentCount();
        } catch (Throwable ignored) {
            // 老版 native 库没有这些符号时按「未知」处理，不影响主状态回发。
        }
        // 显式发给两个包（Settings 开发者选项 + 独立 App），不用隐式广播，
        // 免得被后台广播限制或同名 action 的第三方 receiver 误收。
        for (String target : new String[] {PortRuntime.SETTINGS, APP_PACKAGE}) {
            Intent state = new Intent(L2hcSettingsQualityBridge.ACTION_STATE)
                    .setPackage(target)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_MODE, qualityMode)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_LADDER, ladder)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_ACTUAL_KBPS, actualKbps)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_TARGET_KBPS, targetKbps)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_READBACK_KBPS, readbackKbps)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_LAST_FRAME_MS, lastFrameMs)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_FRAME_BYTES, frameBytes)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_PACKET_COUNT, packetCount)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_FRAGMENT_COUNT, fragmentCount)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_CURRENT_CODEC, currentCodecName)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_CURRENT_RATE_HZ, currentRateHz)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_CURRENT_BITS, currentBits);
            context.sendBroadcast(state, null, options.toBundle());
            Intent spatial = new Intent(L2hcSettingsQualityBridge.ACTION_SPATIAL_STATE)
                    .setPackage(target)
                    .putExtra(L2hcSettingsQualityBridge.EXTRA_SPATIAL, spatialMode);
            context.sendBroadcast(spatial, null, options.toBundle());
        }
    }

    /** 应用空间音效模式（0=关 / 1=头部跟踪 / 2=固定）：持久化并广播回 Settings/App 回显。
     * 渲染端由当前 codec 决定（见 {@link #syncSpatialEngine()}）：AAC 下交给华为原版耳机端
     * （App 通过 SPP 写 0x18），L2HC 下由编码前的手机端 Dolby 阶段承接。 */
    private static void applySpatial(Context context, int mode) {
        spatialMode = (mode >= 0 && mode <= 2) ? mode : 0;
        SharedPreferences current = prefs;
        if (current != null) current.edit().putInt(PREF_SPATIAL, spatialMode).apply();
        syncSpatialEngine();
        log("stage=l2hc_spatial applied=" + spatialMode + " codec=" + currentCodecName);
        broadcastState(context);
    }

    /**
     * 采样率偏好：系统开发者选项的下拉是主控制；我们把实际协商出的
     * L2HC 采样率写回 Prefs，蓝牙进程重启或耳机重连后用它做兜底。
     */
    private static void setRatePreference(int rateHz) {
        rateHzCache = rateHz;  // 立即可见，堵住 apply() 异步窗口
        L2hcNative.nativeSetRateHz(rateHz);
        SharedPreferences current = prefs;
        if (current != null) current.edit().putInt(PREF_RATE_HZ, rateHz).apply();
        log("stage=l2hc_rate applied_hz=" + rateHz + " persisted=" + (current != null));
    }

    /** 读取采样率偏好（Hz）；0=未设置。优先用内存缓存，堵住 apply() 异步窗口。 */
    private static int savedRateHz() {
        if (rateHzCache >= 0) return rateHzCache;
        SharedPreferences current = prefs;
        int hz = current != null ? current.getInt(PREF_RATE_HZ, 0) : 0;
        // 一次性迁移：旧 boolean 偏好 rate_96k → Hz。迁移后不再读旧键。
        if (hz == 0 && current != null && current.contains(PREF_RATE_96K_LEGACY)) {
            hz = current.getBoolean(PREF_RATE_96K_LEGACY, false) ? 96000 : 48000;
            current.edit().putInt(PREF_RATE_HZ, hz)
                    .remove(PREF_RATE_96K_LEGACY).apply();
            rateHzCache = hz;  // 迁移结果立即进缓存
            log("stage=l2hc_rate migrated_legacy=" + hz);
        }
        return hz;
    }

    /** AOSP SAMPLE_RATE 位(1/2/4/8) → 编码器 Hz；其它值返回 0（无请求）。 */
    private static int rateHzFromRequest(int request) {
        switch (request) {
            case 1: return 44100;
            case 2: return 48000;
            case 4: return 88200;
            case 8: return 96000;
            default: return 0;
        }
    }

    /** 编码器 Hz → AOSP SAMPLE_RATE 位；未设置/未知回落 48k 位。 */
    private static int sampleRateBit(int hz) {
        switch (hz) {
            case 44100: return BluetoothCodecConfig.SAMPLE_RATE_44100;
            case 48000: return BluetoothCodecConfig.SAMPLE_RATE_48000;
            case 88200: return BluetoothCodecConfig.SAMPLE_RATE_88200;
            case 96000: return BluetoothCodecConfig.SAMPLE_RATE_96000;
            default: return BluetoothCodecConfig.SAMPLE_RATE_48000;
        }
    }

    /** AOSP SAMPLE_RATE 位组合 → 最高档 Hz；无支持位返回 0。 */
    private static int highestRateHz(int rateBits) {
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_96000) != 0) return 96000;
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_88200) != 0) return 88200;
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_48000) != 0) return 48000;
        if ((rateBits & BluetoothCodecConfig.SAMPLE_RATE_44100) != 0) return 44100;
        return 0;
    }

    /** 从 selectable 的 L2HC candidate 取耳机声明的最高采样率 Hz。 */
    private static int peerMaxRateHz(BluetoothCodecStatus status) {
        int max = 0;
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (!CODEC.matches(candidate)) continue;
            int hz = highestRateHz(candidate.getSampleRate());
            if (hz > max) max = hz;
        }
        return max;
    }

    /**
     * 主动把当前 L2HC 连接重协商到 96 kHz：从 selectable 里找到 L2HC 配置，
     * 以最高优先级写一个 96 kHz 的 preference，触发栈重协商（与 autoSelect
     * 同款 API，不动 AVDTP 链路）。用于偏好是 96k、但耳机长期断开重连后 ROM
     * 以默认 48k 建链的纠偏。返回是否真的发出了 preference。
     */
    private static boolean forceRateHz(BluetoothHost host, BluetoothDevice device,
                                       BluetoothCodecStatus status, int hz) {
        if (status == null || hz == 0) return false;
        try {
            // 恒写框架层偏好（与 main 一致），触发栈重协商到目标 Hz。
            for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
                if (!CODEC.matches(candidate)) continue;
                setL2hcSelectable(true);
                host.setCodecConfigPreference(device, BluetoothHost.codecConfig(
                        candidate, sampleRateBit(hz), preferPriority(status, candidate)));
                return true;
            }
        } catch (Throwable error) {
            log("stage=l2hc_rate force_hz_error=" + error);
        }
        return false;
    }

    private static void registerQuality(BluetoothHost host) {
        hostRef = host;
        // Echo1 audio-SDP 握手默认开启：没有它耳机永远不会提供 L2HC，
        // 协商就回落到 AAC。
        L2hcNative.nativeSetEchoEnabled(true);
        // 原作者风格的持久化（与 SSC UHQ、AELD 用同样的 Prefs/device-protected
        // 存储）：恢复上次选中的码率档位，而不是每次蓝牙重启都强制为 0。
        prefs = io.github.wxxsfxyzm.codecinjector.core.Prefs.open(
                host.context.createDeviceProtectedStorageContext(), PREFS_NAME, PREFS_FORMER);
        final SharedPreferences restored = prefs;
        int saved = restored.getInt(PREF_QUALITY, 0);
        // 一次性迁移老档位：v1 语义 1=640/2=320/3=192 → v2 语义 1=960/2=640/3=320/4=192。
        // 老值 1..3 整体 +1（0 自适应不变），保住用户原来选的固定 640 不被误读成 960。
        if (!restored.getBoolean(PREF_QUALITY_MIGRATED, false)) {
            int migrated = (saved >= 1 && saved <= 3) ? saved + 1 : saved;
            restored.edit().putInt(PREF_QUALITY, migrated)
                    .putBoolean(PREF_QUALITY_MIGRATED, true).apply();
            log("stage=l2hc_quality migrated=" + saved + "->" + migrated);
            saved = migrated;
        }
        // 恢复时可能还没起流（显示表为空），不能用 displayEntryCount 钳制，
        // 否则持久化的高档位(如 960=5)会被清成 0。信任保存值，native 侧
        // set_quality_mode 有自己的容量钳制兜底。
        qualityMode = saved >= 0 ? saved : 0;
        if (!restored.getBoolean(PREF_QUALITY_TIER_RESET, false)) {
            // 档位语义从「固定 kbps」改成「掩码里的第 N 档」。旧值直接沿用会
            // 凭空掉档（旧 2 = 640 kbps，新语义 = 第二档 = 192 kbps），
            // 所以重置为自适应：从掩码最高档起步。
            restored.edit().putBoolean(PREF_QUALITY_TIER_RESET, true)
                    .putInt(PREF_QUALITY, 0).apply();
            log("stage=l2hc_quality tier_reset=" + qualityMode + "->0");
            qualityMode = 0;
        }
        L2hcNative.nativeSetQualityMode(qualityMode);
        log("stage=l2hc_quality restored=" + qualityMode);
        log("stage=l2hc_aidl_probe" + aidlDiag());
        // 独立 App 的显式目标码率优先于档位表：必须在 setQualityMode 之后再设，
        // 因为 set_quality_mode() 会清掉目标码率（切回按表驱动）。
        int savedTarget = restored.getInt(PREF_TARGET_KBPS, 0);
        if (savedTarget > 0) {
            L2hcNative.nativeSetTargetKbps(savedTarget);
            log("stage=l2hc_target_kbps restored=" + savedTarget);
        }
        // 华为原版空间音效：恢复上次选择并写入 native。native 侧 install() 也
        // 从 persist 属性读过一次，这里用 Prefs 的值覆盖，保证界面与持久一致。
        int restoredSpatial = restored.getInt(PREF_SPATIAL, 0);
        spatialMode = (restoredSpatial >= 0 && restoredSpatial <= 2) ? restoredSpatial : 0;
        // 引擎按当前 codec 自动选择：AAC=华为原版（耳机端），L2HC=手机端 Dolby。
        log("stage=l2hc_spatial restored=" + spatialMode);
        syncSpatialEngine();
        // 物理重连应答：主动断开后（恢复音频 / codec 切换兜底）自动把设备连回来，
        // 若一次 connect 未成功则有限次重试，不要求用户再点「重连音频链路」。
        host.addConnectionListener((device, state) -> {
            if (device == null) return;
            final String addr = device.getAddress();
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                connectedAddrs.remove(addr);
                final Reconnect pending = reconnectPending.get(addr);
                if (pending != null) {
                    pending.disconnectSeen = true;
                    log("stage=l2hc_reconnect disconnected reason=" + pending.reason
                            + " addr=" + addr);
                    scheduleConnectAttempt(host, pending, 700L);
                }
                return;
            }
            if (state == BluetoothProfile.STATE_CONNECTED) {
                connectedAddrs.add(addr);
                final Reconnect done = reconnectPending.remove(addr);
                if (done != null) {
                    log("stage=l2hc_reconnect reconnected reason=" + done.reason
                            + " attempts=" + done.connectAttempts + " addr=" + addr);
                }
                // codec 切换复核失败后走物理重连：新连接建立再补发一次偏好。
                final CodecSwitch pending = reapplyOnReconnect.get(addr);
                if (pending != null) {
                    host.handler.postDelayed(() -> {
                        CodecSwitch waiting = reapplyOnReconnect.get(addr);
                        if (waiting != null) reapplyCodecPreference(host, device, waiting, "reconnect");
                    }, 1200L);
                }
            }
        });
        // 采样率偏好（Hz）。系统下拉的每连接请求在 native 层优先，本值只在框架
        // 没有显式请求速率时生效。0=未设置 → trySelect 首次连接按耳机声明最高档
        // 初始化；非 0=用户设定，跨重连一直沿用。
        int rateHz = savedRateHz();
        L2hcNative.nativeSetRateHz(rateHz);
        log("stage=l2hc_rate restored_hz=" + rateHz);

        // 系统下拉本身不会为动态注入的 L2HC 跨连接保存选择：栈在重连时把
        // selectable 的 48|96 掩码写回 kUser，native 只能回落到默认值。
        // 这里观察真正协商出来的 L2HC 采样率，把用户最后一次选择落到 Prefs。
        // 延迟 1 秒重读：协商途中可能出现瞬时 48k，不能把它当成用户选择。
        final Runnable[] rateTask = new Runnable[1];
        rateTask[0] = () -> {
            try {
                BluetoothDevice device = host.activeDevice();
                if (device == null) return;
                BluetoothCodecStatus status = host.codecStatus(device);
                BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
                if (current == null || !CODEC.matches(current)) return;
                int rate = current.getSampleRate();
                int chosenHz = highestRateHz(rate);
                // 只有栈收到用户显式速率请求时才写回偏好（1/2/4/8 = 4 档）。
                // 请求 0（无请求）或 10(48|96 掩码)时，当前协商值不是用户下拉
                // 主动选的，不能写回——否则非用户的协商瞬态会污染持久化偏好。
                // 以 native 在协商路径记录的值为准确实反映栈写入。
                int request = L2hcNative.nativeLastRateRequest();
                int requestedHz = rateHzFromRequest(request);
                boolean explicitRequest = requestedHz != 0;
                final String addr = device.getAddress();
                int preferHz = savedRateHz();
                log("stage=l2hc_rate observe request=" + request + " rate=" + rate
                        + " chosen_hz=" + chosenHz + " prefer_hz=" + preferHz
                        + " write=" + explicitRequest);

                if (explicitRequest) {
                    Integer tries = rateCorrectTries.get(addr);
                    // 若本连接发起过纠偏（tries>0），这个显式请求是我们写 preference
                    // 导致的，不是用户选择：纠偏成功就清状态，失败也绝不写回，
                    // 避免把持久化偏好污染成 ROM 默认值。
                    if (tries != null && tries > 0) {
                        if (chosenHz == requestedHz) {
                            rateCorrectTries.remove(addr);
                            log("stage=l2hc_rate corrected_ok hz=" + requestedHz);
                        }
                        return;
                    }
                    // 用户真实选择：写回偏好（尊重用户的任意档）。
                    rateCorrectTries.remove(addr);
                    if (chosenHz != preferHz) setRatePreference(requestedHz);
                    return;
                }

                // 无显式请求：当前采样率来自 ROM 默认或我们自己的偏好。
                // 偏好档与当前不符（典型：ROM 以默认低档建链）= 需要纠偏。
                if (preferHz != 0 && chosenHz != preferHz) {
                    long now = System.currentTimeMillis();
                    Long last = rateCorrectAt.get(addr);
                    Integer tries = rateCorrectTries.get(addr);
                    int n = tries == null ? 0 : tries;
                    if (n < 3 && (last == null || now - last > 8000L)) {
                        if (forceRateHz(host, device, status, preferHz)) {
                            rateCorrectAt.put(addr, now);
                            rateCorrectTries.put(addr, n + 1);
                            log("stage=l2hc_rate correct_hz try=" + (n + 1)
                                    + " hz=" + preferHz + " request=" + request + " rate=" + rate);
                        } else {
                            log("stage=l2hc_rate correct_no_candidate request=" + request);
                        }
                    } else if (n >= 3) {
                        log("stage=l2hc_rate correct_exhausted tries=" + n);
                    }
                }
            } catch (Throwable error) {
                log("stage=l2hc_rate persist_error=" + error);
            }
        };
        host.addCodecListener((device, status) -> {
            BluetoothCodecConfig current = status == null ? null : status.getCodecConfig();
            if (current == null) return;
            updateLinkState(current);
            if (!CODEC.matches(current)) {
                // AAC/其它 codec 的变化也要回传：App 用 current_codec 判断
                // 「空间音效请求的 AAC 是否已生效」并高亮当前编解码器/采样率。
                broadcastState(host.context);
                return;
            }
            // 协商完成后把真实阶梯同步给 Settings，让开发者选项显示真实 kbps。
            broadcastState(host.context);
            if (rateTask[0] != null) host.handler.removeCallbacks(rateTask[0]);
            host.handler.postDelayed(rateTask[0], 1000);
        });

        IntentFilter filter = new IntentFilter();
        filter.addAction(L2hcSettingsQualityBridge.ACTION_SET);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_KBPS_SET);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_QUERY);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_SPATIAL_SET);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_SPATIAL_QUERY);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_CODEC_SET);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_RATE_SET);
        filter.addAction(L2hcSettingsQualityBridge.ACTION_AUDIO_RECOVER);
        host.context.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                // Settings（开发者选项）和独立 App 都可控制；其余拒绝。
                String sender = getSentFromPackage();
                if (!PortRuntime.SETTINGS.equals(sender) && !APP_PACKAGE.equals(sender)) {
                    log("stage=l2hc_control rejected_sender=" + sender);
                    return;
                }
                String action = intent.getAction();
                if (L2hcSettingsQualityBridge.ACTION_SPATIAL_SET.equals(action)) {
                    applySpatial(ctx, intent.getIntExtra(
                            L2hcSettingsQualityBridge.EXTRA_SPATIAL, 0));
                    return;
                }
                if (L2hcSettingsQualityBridge.ACTION_SPATIAL_QUERY.equals(action)) {
                    broadcastState(ctx);  // 回发当前空间状态供 Settings 回显
                    return;
                }
                if (L2hcSettingsQualityBridge.ACTION_KBPS_SET.equals(action)) {
                    int kbps = intent.getIntExtra(L2hcSettingsQualityBridge.EXTRA_KBPS, 0);
                    // 直接按 kbps 下发，不再经「显示表 -> mode 索引」间接映射。
                    applyKbps(ctx, kbps, prefs);
                    return;
                }
                if (L2hcSettingsQualityBridge.ACTION_CODEC_SET.equals(action)) {
                    applyCodecRequest(ctx,
                            intent.getStringExtra(L2hcSettingsQualityBridge.EXTRA_CODEC));
                    return;
                }
                if (L2hcSettingsQualityBridge.ACTION_AUDIO_RECOVER.equals(action)) {
                    BluetoothHost host = hostRef;
                    if (host != null) {
                        try {
                            BluetoothDevice device = host.activeDevice();
                            if (device != null) {
                                requestReconnect(host, device, "app_recover");
                            } else {
                                log("stage=l2hc_recover no_active_device");
                            }
                        } catch (Throwable error) {
                            log("stage=l2hc_recover error=" + error);
                        }
                    }
                    broadcastState(ctx);
                    return;
                }
                if (L2hcSettingsQualityBridge.ACTION_RATE_SET.equals(action)) {
                    applyRateRequest(ctx,
                            intent.getIntExtra(L2hcSettingsQualityBridge.EXTRA_RATE_HZ, 0));
                    return;
                }
                if (L2hcSettingsQualityBridge.ACTION_QUERY.equals(action)) {
                    // 纯状态回发：App 会每秒轮询一次以刷新「实际码率/推流状态」。
                    // 绝不能走 setQualityMode——那会反复 vendor_configure 编码器导致卡顿。
                    broadcastState(ctx);
                    return;
                }
                int mode = L2hcSettingsQualityBridge.ACTION_SET.equals(action)
                        ? intent.getIntExtra(L2hcSettingsQualityBridge.EXTRA_MODE, 0) : qualityMode;
                setQualityMode(ctx, mode, prefs);
            }
        }, filter, null, host.handler, Context.RECEIVER_EXPORTED);
    }
}
