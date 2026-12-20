// 作者：LostMyMind
package io.github.wxxsfxyzm.codecinjector.l2hc;

import android.app.BroadcastOptions;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecType;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 开发者选项里的两个 L2HC 项：
 *   1. 「播放质量」——码率档位，直接显示 kbps 数值（320/640/960 一目了然），
 *      选择经广播传到蓝牙进程，只改编码器码率，绝不重协商 codec。
 *   2. 「华为原版空间音效」——开关（关 / 头部跟踪）。蓝牙进程按当前链路 codec
 *      决定渲染端：AAC 下交给华为耳机端原版（App 经 SPP 写 0x18），L2HC 下回落到
 *      手机端 Dolby 阶段；本项自身不重协商 codec。
 */
final class L2hcSettingsQualityBridge {
    static final String ACTION_SET = "io.github.wxxsfxyzm.codecinjector.action.L2HC_QUALITY_SET";
    static final String ACTION_QUERY = "io.github.wxxsfxyzm.codecinjector.action.L2HC_QUALITY_QUERY";
    static final String ACTION_STATE = "io.github.wxxsfxyzm.codecinjector.action.L2HC_QUALITY_STATE";
    static final String EXTRA_MODE = "mode";
    // 独立 App 用目标 kbps 选码率（320/640/960），由蓝牙进程查显示表映射成 mode，
    // App 不必解析动态 ladder。0 = 自适应。
    static final String ACTION_KBPS_SET =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_KBPS_SET";
    static final String EXTRA_KBPS = "kbps";
    // 蓝牙进程发来的显示档位表：扁平 [role, kbps, role, kbps, ...]。
    static final String EXTRA_LADDER = "ladder";
    // 编码器实际在跑的码率（kbps，0=还没起流）。界面用它区分「已请求」和「已生效」。
    static final String EXTRA_ACTUAL_KBPS = "actual_kbps";
    // 显式目标码率（kbps，0=自适应）：App 按 kbps 直接控制，不依赖 mode 索引。
    static final String EXTRA_TARGET_KBPS = "target_kbps";
    // 编码器 so 内部 GetParam 读回的码率（诊断用，0=无读回）。
    // 请求/实际/读回三者并列，才能判断 so 到底有没有接受高码率。
    static final String EXTRA_READBACK_KBPS = "readback_kbps";
    // 距最近一帧实际输出的毫秒数。界面用它判断「是否真的在推流」，
    // 单看码率数字无法区分「已配置但没播放」与「正在以该码率出帧」。
    // 0x7fffffff（INT_MAX）= 从未出帧；0..500 = 正在出帧。
    static final String EXTRA_LAST_FRAME_MS = "last_frame_ms";
    // 最近一帧的封包诊断：压缩长度(B) 与交给栈的媒体包数(1=一帧一包)。
    // 640/960 断续时用它判断帧是不是被自己切片了。
    static final String EXTRA_FRAME_BYTES = "frame_bytes";
    static final String EXTRA_PACKET_COUNT = "packet_count";
    // 最近一帧按 stream_mtu 切出的 AVDTP 分片数（每片自带 L2HC payload 头）。
    static final String EXTRA_FRAGMENT_COUNT = "fragment_count";
    // 蓝牙进程 -> 独立 App：codec 重协商/起流后，让 App 重发一次空间音效 SPP 命令。
    // 华为耳机会在音频流重配时把空间模式重置，只靠点按钮时发一次会被冲掉。
    static final String ACTION_SPATIAL_REASSERT =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_SPATIAL_REASSERT";
    // 空间音效模式：0=关，1=头部跟踪，2=固定（L2HC 下由手机端 Dolby 阶段渲染，
    // 头姿由耳机 IMU 经 43/89 提供；耳机端 0x18 保持关闭）。
    static final String ACTION_SPATIAL_SET =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_SPATIAL_SET";
    static final String ACTION_SPATIAL_QUERY =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_SPATIAL_QUERY";
    static final String ACTION_SPATIAL_STATE =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_SPATIAL_STATE";
    static final String EXTRA_SPATIAL = "spatial";
    // 独立 App 把开发者选项里的「蓝牙音频编解码器 / 采样率 / 位深」搬到界面：
    // ACTION_CODEC_SET 选择编解码器（"l2hc" / "aac"），ACTION_RATE_SET 选择采样率（Hz）。
    // 蓝牙进程用标准 setCodecConfigPreference 重协商，与开发者选项走同一条框架路径。
    static final String ACTION_CODEC_SET =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_CODEC_SET";
    static final String ACTION_RATE_SET =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_RATE_SET";
    // 恢复音频：本 ROM 原地重协商 codec 可能冻结 A2DP 写路径（耳机无声、手机照播），
    // 这里触发一次物理断开+回连重建流。App 的「重连音频链路」按钮使用。
    static final String ACTION_AUDIO_RECOVER =
            "io.github.wxxsfxyzm.codecinjector.action.L2HC_AUDIO_RECOVER";
    static final String EXTRA_CODEC = "codec";
    static final String EXTRA_RATE_HZ = "rate_hz";
    // 状态回传里带上当前实际协商结果，供 App 高亮与显示。
    static final String EXTRA_CURRENT_CODEC = "current_codec";       // "L2HC"/"AAC"/...
    static final String EXTRA_CURRENT_RATE_HZ = "current_rate_hz";   // 0=未知
    static final String EXTRA_CURRENT_BITS = "current_bits";         // 0=未知，16/24/32

    // role 与 native 的 DisplayRole 对齐。
    private static final int ROLE_ADAPTIVE = 0;
    private static final int ROLE_CONNECTION = 1;
    private static final int ROLE_BALANCED = 2;
    private static final int ROLE_QUALITY = 3;
    private static final int ROLE_OVERCLOCK = 4;
    private static final String TAG = "CodecInjectorSettings";
    private static final String KEY = "bluetooth_a2dp_l2hc_bitrate_mode";
    private static final String SPATIAL_KEY = "bluetooth_a2dp_l2hc_spatial";
    private static final String SSC_KEY = "bluetooth_a2dp_ssc_bitrate_mode";
    private static final String LDAC_KEY = "bluetooth_select_a2dp_ldac_playback_quality";
    private static final String CATEGORY_KEY = "debug_networking_category";
    private static final String CODEC_CONTROLLER =
            "com.android.settings.development.BluetoothAudioCodecPreferenceController";
    private static final String CONTROLLER_BASE =
            "com.android.settings.development.AbstractBluetoothA2dpPreferenceController";
    private static final String DROPDOWN =
            "com.android.settingslib.miuisettings.preference.miuix.DropDownPreference";
    private static final long L2HC_CODEC_ID = 0x0000004c37027dffL;

    private static Object preference;
    private static Object spatialPreference;
    private static int mode;
    private static int spatialMode;  // 0=关 1=开
    private static boolean l2hc;
    private static boolean receiverRegistered;
    // 从蓝牙进程收到的显示档位表：[role, kbps] 对；为空时只显示兜底文案。
    private static int[] displayPairs = new int[0];

    private L2hcSettingsQualityBridge() {
    }

    static void install(XposedInterface xposed, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> controllerClass = Class.forName(CODEC_CONTROLLER, false, loader);
        Class<?> baseClass = Class.forName(CONTROLLER_BASE, false, loader);
        Class<?> screenClass = Class.forName("androidx.preference.PreferenceScreen", false, loader);
        Method display = baseClass.getDeclaredMethod("displayPreference", screenClass);
        Method currentIndex = controllerClass.getDeclaredMethod(
                "getCurrentA2dpSettingIndex", BluetoothCodecConfig.class);
        xposed.hook(display).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (controllerClass.isInstance(chain.getThisObject())) {
                        schedule(chain.getArg(0), loader, 0);
                    }
                    return result;
                });
        xposed.hook(currentIndex).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    BluetoothCodecConfig config = (BluetoothCodecConfig) chain.getArg(0);
                    BluetoothCodecType type = config == null ? null : config.getExtendedCodecType();
                    l2hc = type != null && type.getCodecId() == L2HC_CODEC_ID;
                    refresh();
                    return result;
                });
        Log.w(TAG, "stage=l2hc_settings_quality event=installed");
    }

    private static void schedule(Object screen, ClassLoader loader, int attempt) {
        // SSC 质量桥先安装（features 列表里 SscFeature 在 L2hcFeature 之前），
        // 且用 postDelayed(0)。把首次尝试延后一个 loop 轮次，让 SSC 先
        // 找到锚点并算好 order；随后在下方读取它的 order。
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                ensure(screen, loader);
            } catch (Throwable error) {
                if (attempt < 5) schedule(screen, loader, attempt + 1);
                else Log.e(TAG, "stage=l2hc_settings_quality event=insert_failed error=" + error);
            }
        }, 50);
    }

    private static void ensure(Object screen, ClassLoader loader) throws ReflectiveOperationException {
        Method find = screen.getClass().getMethod("findPreference", CharSequence.class);
        Context context = (Context) screen.getClass().getMethod("getContext").invoke(screen);
        registerReceiver(context);

        // 以 SSC 项已算好的 order 为锚点，紧跟其后；从不改动兄弟项的 order。
        Object ssc = find.invoke(screen, SSC_KEY);
        Object ldac = find.invoke(screen, LDAC_KEY);
        Object group = find.invoke(screen, CATEGORY_KEY);
        if (ldac == null || group == null) throw new IllegalStateException("anchor_missing");
        Object anchor = ssc != null ? ssc : ldac;
        int order = ((Number) anchor.getClass().getMethod("getOrder").invoke(anchor)).intValue() + 1;
        Class<?> preferenceClass = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> dropdown = Class.forName(DROPDOWN, false, loader);

        // 1) 播放质量下拉。
        Object quality = find.invoke(screen, KEY);
        if (quality == null) {
            quality = dropdown.getConstructor(Context.class).newInstance(context);
            Class<?> c = quality.getClass();
            c.getMethod("setKey", String.class).invoke(quality, KEY);
            c.getMethod("setTitle", CharSequence.class)
                    .invoke(quality, "蓝牙音频 L2HC 编解码器：播放质量");
            c.getMethod("setPersistent", boolean.class).invoke(quality, false);
            c.getMethod("setEntryValues", CharSequence[].class)
                    .invoke(quality, (Object) new CharSequence[] {"0", "1", "2", "3", "4"});
            group.getClass().getMethod("addPreference", preferenceClass).invoke(group, quality);
            Log.w(TAG, "stage=l2hc_settings_quality event=inserted");
        }
        quality.getClass().getMethod("setOrder", int.class).invoke(quality, order);
        bindQuality(quality, loader);

        // 2) 华为原版空间音效开关，紧跟播放质量项之后。
        Object spatial = find.invoke(screen, SPATIAL_KEY);
        if (spatial == null) {
            spatial = dropdown.getConstructor(Context.class).newInstance(context);
            Class<?> c = spatial.getClass();
            c.getMethod("setKey", String.class).invoke(spatial, SPATIAL_KEY);
            c.getMethod("setTitle", CharSequence.class).invoke(spatial, "华为原版空间音效");
            c.getMethod("setEntryValues", CharSequence[].class)
                    .invoke(spatial, (Object) new CharSequence[] {"0", "1"});
            group.getClass().getMethod("addPreference", preferenceClass).invoke(group, spatial);
            Log.w(TAG, "stage=l2hc_settings_spatial event=inserted");
        }
        spatial.getClass().getMethod("setOrder", int.class).invoke(spatial, order + 1);
        bindSpatial(spatial, loader);

        // 让刚插入的项立即拿到蓝牙进程的当前状态。
        send(quality, new Intent(ACTION_QUERY));
        send(spatial, new Intent(ACTION_SPATIAL_QUERY));
    }

    private static void bindQuality(Object target, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> listenerClass = Class.forName(
                "androidx.preference.Preference$OnPreferenceChangeListener", false, loader);
        Object listener = Proxy.newProxyInstance(loader, new Class<?>[] {listenerClass},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "onPreferenceChange":
                            if (!l2hc) return false;
                            int selected = Integer.parseInt(String.valueOf(args[1]));
                            send(target, new Intent(ACTION_SET).putExtra(EXTRA_MODE, selected));
                            mode = selected;
                            refresh();
                            return true;
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "L2hcQualityListener";
                        default:
                            return null;
                    }
                });
        target.getClass().getMethod("setOnPreferenceChangeListener", listenerClass)
                .invoke(target, listener);
        preference = target;
        refresh();
    }

    private static void bindSpatial(Object target, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> listenerClass = Class.forName(
                "androidx.preference.Preference$OnPreferenceChangeListener", false, loader);
        Object listener = Proxy.newProxyInstance(loader, new Class<?>[] {listenerClass},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "onPreferenceChange":
                            if (!l2hc) return false;
                            int selected = Integer.parseInt(String.valueOf(args[1]));
                            send(target, new Intent(ACTION_SPATIAL_SET)
                                    .putExtra(EXTRA_SPATIAL, selected));
                            spatialMode = selected;
                            refreshSpatial();
                            return true;
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "L2hcSpatialListener";
                        default:
                            return null;
                    }
                });
        target.getClass().getMethod("setOnPreferenceChangeListener", listenerClass)
                .invoke(target, listener);
        spatialPreference = target;
        refreshSpatial();
    }

    private static void registerReceiver(Context context) {
        if (receiverRegistered) return;
        receiverRegistered = true;
        IntentFilter filter = new IntentFilter(ACTION_STATE);
        filter.addAction(ACTION_SPATIAL_STATE);
        context.getApplicationContext().registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (!"com.android.bluetooth".equals(getSentFromPackage())) return;
                if (intent.hasExtra(EXTRA_SPATIAL)) {
                    spatialMode = intent.getIntExtra(EXTRA_SPATIAL, 0);
                    refreshSpatial();
                }
                if (intent.hasExtra(EXTRA_MODE)) {
                    mode = intent.getIntExtra(EXTRA_MODE, 0);
                    int[] received = intent.getIntArrayExtra(EXTRA_LADDER);
                    if (received != null) displayPairs = received;
                    refresh();
                }
            }
        }, filter, null, new Handler(Looper.getMainLooper()),
                Context.RECEIVER_EXPORTED);
    }

    private static void send(Object target, Intent intent) throws ReflectiveOperationException {
        Context context = (Context) target.getClass().getMethod("getContext").invoke(target);
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        context.sendBroadcast(intent.setPackage("com.android.bluetooth"), null, options.toBundle());
    }

    /** 档位标签直接用 kbps 数值，让用户清楚看到 320/640/960 三档。 */
    private static String roleLabel(int role, int kbps) {
        if (role == ROLE_ADAPTIVE) {
            return "自适应（最高 " + (kbps > 0 ? kbps + " kbps" : "可用码率") + "）";
        }
        String name;
        switch (role) {
            case ROLE_CONNECTION: name = "偏重连接质量"; break;
            case ROLE_BALANCED: name = "兼顾音频和连接质量"; break;
            case ROLE_QUALITY: name = "偏重音频质量"; break;
            case ROLE_OVERCLOCK: name = "超频档位"; break;
            default: name = "音质档位"; break;
        }
        return "固定 " + kbps + " kbps（" + name + "）";
    }

    private static CharSequence[] entries() {
        // 显示表来自蓝牙进程：[role, kbps] 对，已按码率升序去重。
        // 第一项恒为自适应，其后是耳机声明档 + 320/640/960 中未声明的超频档。
        // 还没起流（表为空）时只显示一个自适应兜底，避免空下拉。
        int pairs = displayPairs.length / 2;
        if (pairs == 0) {
            return new CharSequence[]{"自适应（连接后显示可用码率档位）"};
        }
        CharSequence[] out = new CharSequence[pairs];
        for (int i = 0; i < pairs; ++i) {
            out[i] = roleLabel(displayPairs[i * 2], displayPairs[i * 2 + 1]);
        }
        return out;
    }

    private static void refresh() {
        Object target = preference;
        if (target == null) return;
        try {
            Class<?> c = target.getClass();
            CharSequence[] entries = entries();
            // 档位数随耳机变化，entryValues 必须同步生成 0..N-1。
            CharSequence[] values = new CharSequence[entries.length];
            for (int i = 0; i < entries.length; ++i) values[i] = Integer.toString(i);
            c.getMethod("setEntryValues", CharSequence[].class).invoke(target, (Object) values);
            c.getMethod("setEntries", CharSequence[].class).invoke(target, (Object) entries);
            c.getMethod("setEnabled", boolean.class).invoke(target, l2hc);
            int safeMode = mode >= 0 && mode < entries.length ? mode : 0;
            c.getMethod("setValue", String.class).invoke(target, Integer.toString(safeMode));
            c.getMethod("setSummary", CharSequence.class)
                    .invoke(target, l2hc ? entries[safeMode] : "仅在使用 L2HC 时可用");
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=l2hc_settings_quality event=refresh_failed error=" + error);
        }
    }

    private static void refreshSpatial() {
        Object target = spatialPreference;
        if (target == null) return;
        try {
            Class<?> c = target.getClass();
            CharSequence[] entries = new CharSequence[] {
                    "关闭（不使用空间音效）", "开启（头部跟踪；独立 App 负责切 AAC 并写耳机）"};
            CharSequence[] values = new CharSequence[] {"0", "1"};
            c.getMethod("setEntries", CharSequence[].class).invoke(target, (Object) entries);
            c.getMethod("setEntryValues", CharSequence[].class).invoke(target, (Object) values);
            c.getMethod("setEnabled", boolean.class).invoke(target, l2hc);
            int safe = spatialMode == 1 ? 1 : 0;
            c.getMethod("setValue", String.class).invoke(target, Integer.toString(safe));
            c.getMethod("setSummary", CharSequence.class)
                    .invoke(target, l2hc ? entries[safe] : "仅在使用 L2HC 时可用");
        } catch (ReflectiveOperationException error) {
            Log.e(TAG, "stage=l2hc_settings_spatial event=refresh_failed error=" + error);
        }
    }
}
