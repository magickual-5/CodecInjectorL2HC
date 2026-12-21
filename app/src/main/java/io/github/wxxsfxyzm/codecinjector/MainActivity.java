// 作者：WorkBuddy
package io.github.wxxsfxyzm.codecinjector;

import android.Manifest;
import android.app.Activity;
import android.app.BroadcastOptions;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Button;
import android.widget.TextView;
import io.github.wxxsfxyzm.codecinjector.spatial.HuaweiSpatial;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 独立控制 App：一个页面里切换 L2HC 码率、链路采样率/位深（等同开发者选项）与空间音效，
 * 并实时显示「请求值」「实际生效值」「是否真的在推流」「封包形状」。
 *
 * <p>空间音效方案（2026-12-21 起，华为原生优先）：
 *   - 「华为原版」（耳机端渲染 + 耳机 IMU 头部跟踪）：华为 FreeClip 2 等机型的独立空间音频由
 *     耳机固件渲染，只在 AAC 链路上生效。点头部跟踪/固定时，蓝牙进程用标准
 *     setCodecConfigPreference 把链路切到 AAC（core 的 is_aidl_enabled() 调用点 hook 会把
 *     MIUI 的「Ignore calling startSession()」旁路推回 AOSP 恢复链，原地切换自愈；失败时
 *     蓝牙进程自动物理重连一次兜底），然后 App 经 SPP 写 0x18=1/2 + 场景 0x18/0x03 并回读。
 *     此时手机端 Dolby 阶段关闭，避免二次渲染。
 *   - 「L2HC 回退」（手机端 Dolby 渲染）：用户点 320/640/960 码率档或手动选 L2HC 时，链路切回
 *     L2HC；若空间音效仍开着，自动改由编码前的手机端 Dolby 阶段渲染，头姿来自耳机 43/89
 *     四元数（经 PoseLink 送入蓝牙进程）。
 *   - 关闭：写耳机 0x18=0、停手机端阶段；若当时在 AAC 则切回 L2HC。
 *
 * <p>所有发往蓝牙进程的广播都必须 setShareIdentityEnabled(true)，否则蓝牙进程
 * 用 getSentFromPackage() 鉴权时会拒绝。
 */
public final class MainActivity extends Activity {
    private static final String ACTION_PREFIX = "io.github.wxxsfxyzm.codecinjector.action.";
    private static final String ACTION_KBPS_SET = ACTION_PREFIX + "L2HC_KBPS_SET";
    private static final String ACTION_QUERY = ACTION_PREFIX + "L2HC_QUALITY_QUERY";
    private static final String ACTION_STATE = ACTION_PREFIX + "L2HC_QUALITY_STATE";
    private static final String ACTION_SPATIAL_SET = ACTION_PREFIX + "L2HC_SPATIAL_SET";
    private static final String ACTION_CODEC_SET = ACTION_PREFIX + "L2HC_CODEC_SET";
    private static final String ACTION_RATE_SET = ACTION_PREFIX + "L2HC_RATE_SET";
    private static final String ACTION_AUDIO_RECOVER = ACTION_PREFIX + "L2HC_AUDIO_RECOVER";
    private static final String EXTRA_KBPS = "kbps";
    private static final String EXTRA_MODE = "mode";
    private static final String EXTRA_LADDER = "ladder";
    private static final String EXTRA_ACTUAL_KBPS = "actual_kbps";
    private static final String EXTRA_TARGET_KBPS = "target_kbps";
    private static final String EXTRA_READBACK_KBPS = "readback_kbps";
    private static final String EXTRA_LAST_FRAME_MS = "last_frame_ms";
    private static final String EXTRA_FRAME_BYTES = "frame_bytes";
    private static final String EXTRA_PACKET_COUNT = "packet_count";
    private static final String EXTRA_FRAGMENT_COUNT = "fragment_count";
    private static final String EXTRA_SPATIAL = "spatial";
    private static final String EXTRA_CODEC = "codec";
    private static final String EXTRA_RATE_HZ = "rate_hz";
    private static final String EXTRA_CURRENT_CODEC = "current_codec";
    private static final String EXTRA_CURRENT_RATE_HZ = "current_rate_hz";
    private static final String EXTRA_CURRENT_BITS = "current_bits";
    private static final String BLUETOOTH_PACKAGE = "com.android.bluetooth";
    private static final long POLL_INTERVAL_MS = 1000L;
    // L2HC 手机端渲染：头姿流 2.5 秒没样本就重发 43/88 使能（间隔 4 秒）。
    private static final long SPATIAL_WATCH_GAP_MS = 4000L;
    private static final long SPATIAL_APPLY_MIN_GAP_MS = 3000L;
    // 两次 SDK 耳机写入之间至少间隔 800ms，避免状态回传抖动触发密集 SPP 连接。
    private static final long SPATIAL_APPLY_THROTTLE_MS = 800L;
    // AAC 华为原版：每 8 秒核一次耳机回读的模式，被耳机重置就重写。
    private static final long NATIVE_CHECK_GAP_MS = 8000L;
    // codec 切换完成后等音频流稳定再写耳机 SPP（起流瞬间耳机固件会重置空间模式）。
    private static final long SPATIAL_CODEC_SETTLE_MS = 1500L;
    // 等 AAC 链路生效的最长时间；超时后不再空等，交给引擎回退/用户重试。
    private static final long AAC_WAIT_TIMEOUT_MS = 6000L;

    private static final String PREFS = "codecinjector_app";
    private static final String PREF_KBPS = "bitrate_kbps";
    private static final String PREF_SPATIAL = "spatial_mode";
    private static final String PREF_SCENE = "spatial_scene";
    private static final String PREF_CODEC = "codec_name";
    private static final String PREF_RATE_HZ = "sample_rate_hz";
    // 本次是否「为了华为原版空间音效」偏好 AAC：点空间模式时置 true，点码率/L2HC 时置 false。
    private static final String PREF_PREFER_AAC = "spatial_prefer_aac";
    private static final int REQ_BT = 1;

    private static final String CODEC_L2HC = "l2hc";
    private static final String CODEC_AAC = "aac";
    private static final int[] RATE_VALUES = {44100, 48000, 88200, 96000};

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final int[] kbpsValues = {0, 320, 640, 960};
    private final int[] spatialValues = {
            HuaweiSpatial.MODE_OFF,
            HuaweiSpatial.MODE_HEAD_TRACKING,
            HuaweiSpatial.MODE_FIXED};
    private final int[] sceneValues = {
            HuaweiSpatial.SCENE_DEFAULT,
            HuaweiSpatial.SCENE_THEATER,
            HuaweiSpatial.SCENE_CINEMA,
            HuaweiSpatial.SCENE_CONCERT};

    private SharedPreferences prefs;
    private TextView deviceName;
    private TextView requestedBitrate;
    private TextView actualBitrate;
    private TextView readbackBitrate;
    private TextView streamingState;
    private TextView frameShape;
    private TextView ladderView;
    private TextView status;
    private TextView bitrateNote;
    private TextView spatialResult;
    private TextView spatialEngine;
    private TextView headMotion;
    private TextView linkState;
    private Button audioRecover;
    private Button[] bitrateButtons;
    private Button[] spatialButtons;
    private Button[] sceneButtons;
    private Button[] codecButtons;
    private Button[] rateButtons;
    private Button[] bitsButtons;

    private int selectedKbps;
    private int selectedSpatial;
    private int selectedScene;
    private int selectedRateHz = 96000;
    private int actualKbps;
    private int readbackKbps;
    private int frameBytes;
    private int packetCount;
    private int fragmentCount;
    private int lastFrameMs = Integer.MAX_VALUE;
    private boolean stateReceived;
    // 用户在本次 Activity 生命周期内是否主动点过码率。点过之后就不再让
    // 状态回传覆盖选择——否则蓝牙进程的旧 mode 会把刚选的 640/960 显示覆盖成 320。
    private boolean userPickedBitrate;
    private int[] ladder = new int[0];
    private BluetoothDevice headset;
    private BroadcastReceiver receiver;
    private boolean receiverRegistered;
    private Runnable pollRunnable;
    // 当前实际链路状态（由蓝牙进程状态广播回传）。
    private String currentCodec = "";
    private int currentRateHz;
    private int currentBits;
    private boolean spatialApplyBusy;
    private long lastSpatialApplyAtMs;
    private long lastSpatialWatchAtMs;
    private long lastNativeCheckAtMs;
    private boolean nativeCheckBusy;
    // 已成功下发给耳机的配置键："codec|mode|scene|engine"，状态变化时自动重配。
    private String appliedSpatialKey = "";
    private String pendingSpatialKey;
    // 用户当前是否希望链路为 AAC（华为原版空间音效）；点码率档/L2HC 会清除。
    private boolean preferAac;
    private boolean aacRequestInFlight;
    private int autoAacAttempts;
    private long lastCodecRequestAtMs;
    // 最近一次看到链路 codec 变化的时间，用于延迟 SPP 写入，避免起流抖动冲掉耳机设置。
    private long lastCodecChangeAtMs;
    private Runnable spatialSettleRunnable;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        selectedKbps = prefs.getInt(PREF_KBPS, 0);
        selectedSpatial = prefs.getInt(PREF_SPATIAL, HuaweiSpatial.MODE_OFF);
        if (selectedSpatial < HuaweiSpatial.MODE_OFF
                || selectedSpatial > HuaweiSpatial.MODE_FIXED) {
            selectedSpatial = HuaweiSpatial.MODE_OFF;
        }
        selectedScene = prefs.getInt(PREF_SCENE, HuaweiSpatial.SCENE_DEFAULT);
        if (selectedScene < HuaweiSpatial.SCENE_DEFAULT
                || selectedScene > HuaweiSpatial.SCENE_CONCERT) {
            selectedScene = HuaweiSpatial.SCENE_DEFAULT;
        }
        preferAac = prefs.getBoolean(PREF_PREFER_AAC,
                selectedSpatial != HuaweiSpatial.MODE_OFF);
        prefs.edit().putString(PREF_CODEC, CODEC_L2HC).apply();
        selectedRateHz = prefs.getInt(PREF_RATE_HZ, 96000);

        deviceName = findViewById(R.id.device_name);
        requestedBitrate = findViewById(R.id.requested_bitrate);
        actualBitrate = findViewById(R.id.actual_bitrate);
        readbackBitrate = findViewById(R.id.readback_bitrate);
        streamingState = findViewById(R.id.streaming_state);
        frameShape = findViewById(R.id.frame_shape);
        ladderView = findViewById(R.id.ladder);
        status = findViewById(R.id.status);
        bitrateNote = findViewById(R.id.bitrate_note);
        spatialResult = findViewById(R.id.spatial_result);
        spatialEngine = findViewById(R.id.spatial_engine);
        headMotion = findViewById(R.id.head_motion);
        linkState = findViewById(R.id.link_state);
        audioRecover = findViewById(R.id.audio_recover);

        bitrateButtons = new Button[] {
                findViewById(R.id.bitrate_adaptive),
                findViewById(R.id.bitrate_320),
                findViewById(R.id.bitrate_640),
                findViewById(R.id.bitrate_960)};
        spatialButtons = new Button[] {
                findViewById(R.id.spatial_off),
                findViewById(R.id.spatial_head),
                findViewById(R.id.spatial_fixed)};
        sceneButtons = new Button[] {
                findViewById(R.id.scene_default),
                findViewById(R.id.scene_theater),
                findViewById(R.id.scene_cinema),
                findViewById(R.id.scene_concert)};
        codecButtons = new Button[] {
                findViewById(R.id.codec_l2hc),
                findViewById(R.id.codec_aac)};
        rateButtons = new Button[] {
                findViewById(R.id.rate_44100),
                findViewById(R.id.rate_48000),
                findViewById(R.id.rate_88200),
                findViewById(R.id.rate_96000)};
        bitsButtons = new Button[] {
                findViewById(R.id.bits_16),
                findViewById(R.id.bits_24),
                findViewById(R.id.bits_32)};

        for (int i = 0; i < bitrateButtons.length; ++i) {
            final int target = kbpsValues[i];
            bitrateButtons[i].setOnClickListener(v -> setBitrate(target));
        }
        for (int i = 0; i < spatialButtons.length; ++i) {
            final int mode = spatialValues[i];
            spatialButtons[i].setOnClickListener(v -> setSpatial(mode));
        }
        for (int i = 0; i < sceneButtons.length; ++i) {
            final int scene = sceneValues[i];
            sceneButtons[i].setOnClickListener(v -> setScene(scene));
        }
        codecButtons[0].setOnClickListener(v -> setCodecChoice(CODEC_L2HC));
        codecButtons[1].setOnClickListener(v -> setCodecChoice(CODEC_AAC));
        for (int i = 0; i < rateButtons.length; ++i) {
            final int hz = RATE_VALUES[i];
            rateButtons[i].setOnClickListener(v -> setRateChoice(hz));
        }
        for (int i = 0; i < bitsButtons.length; ++i) {
            final int bits = i == 0 ? 16 : (i == 1 ? 24 : 32);
            bitsButtons[i].setOnClickListener(v -> {
                // L2HC 协议与 native 编码器固定 24-bit（CIE 位深码固定 BPS24），
                // 16/32-bit 只作为开发者选项的完整对照展示，点击时说明限制。
                status.setText(bits == 24
                        ? "位深：24-bit（当前生效）"
                        : getString(R.string.bits_fixed_note));
                render();
            });
        }
        audioRecover.setOnClickListener(v -> recoverAudioLink());
        findViewById(R.id.spatial_refresh).setOnClickListener(v -> refreshSpatialState());

        render();
        requestBluetoothIfNeeded();
    }

    /**
     * 发往蓝牙进程的广播统一走这里：必须共享调用方身份，否则蓝牙进程
     * getSentFromPackage() 拿到 null，鉴权失败直接丢弃。
     */
    private void sendToBluetooth(Intent intent) {
        intent.setPackage(BLUETOOTH_PACKAGE);
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        sendBroadcast(intent, null, options.toBundle());
    }

    private void sendCodecRequest(String codec) {
        sendToBluetooth(new Intent(ACTION_CODEC_SET).putExtra(EXTRA_CODEC, codec));
    }

    /** 统一入口：记录最近一次 codec 请求时间与是否在途，供状态接收器做重连后补切。 */
    private void requestCodec(String codec) {
        lastCodecRequestAtMs = System.currentTimeMillis();
        aacRequestInFlight = CODEC_AAC.equalsIgnoreCase(codec);
        sendCodecRequest(codec);
    }

    private void setPreferAac(boolean value) {
        if (preferAac == value) return;
        preferAac = value;
        prefs.edit().putBoolean(PREF_PREFER_AAC, value).apply();
    }

    private static boolean isAac(String codec) {
        return CODEC_AAC.equalsIgnoreCase(codec);
    }

    /** 当前链路应使用的空间渲染引擎：off / native（耳机端）/ phone（手机端 Dolby）。 */
    private String currentEngineKey() {
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) return "off";
        return isAac(currentCodec) ? "native" : "phone";
    }

    private void setCodecChoice(String codec) {
        appliedSpatialKey = "";
        if (CODEC_L2HC.equals(codec)) {
            if (CODEC_L2HC.equalsIgnoreCase(currentCodec)) {
                status.setText("当前已是 L2HC 链路");
                render();
                return;
            }
            setPreferAac(false);
            autoAacAttempts = 0;
            requestCodec(CODEC_L2HC);
            status.setText("已请求切到 L2HC（恢复 320/640/960 高码率）；"
                    + "空间音效若开着将回落为手机端 Dolby 渲染");
        } else if (CODEC_AAC.equals(codec)) {
            if (isAac(currentCodec)) {
                status.setText("当前已是 AAC 链路");
                render();
                return;
            }
            setPreferAac(selectedSpatial != HuaweiSpatial.MODE_OFF);
            autoAacAttempts = 0;
            requestCodec(CODEC_AAC);
            status.setText("已请求切到 AAC；华为原版空间音效（耳机端渲染）需要 AAC 链路");
        }
        render();
        maybeApplySpatial();
    }

    private void recoverAudioLink() {
        sendToBluetooth(new Intent(ACTION_AUDIO_RECOVER));
        status.setText("已请求重连音频链路（断开支路后自动回连，约 2~3 秒）；"
                + "无声时用来重建 A2DP 流");
    }

    private void setRateChoice(int hz) {
        selectedRateHz = hz;
        prefs.edit().putInt(PREF_RATE_HZ, hz).apply();
        render();
        sendToBluetooth(new Intent(ACTION_RATE_SET).putExtra(EXTRA_RATE_HZ, hz));
        status.setText(getString(R.string.rate_sent_note) + "（" + rateLabel(hz) + "）");
        // 立即拉一次状态，让用户尽快看到是否生效。
        sendToBluetooth(new Intent(ACTION_QUERY));
    }

    private void setBitrate(int kbps) {
        selectedKbps = kbps;
        userPickedBitrate = true;
        prefs.edit().putInt(PREF_KBPS, kbps).apply();
        render();
        sendToBluetooth(new Intent(ACTION_KBPS_SET).putExtra(EXTRA_KBPS, kbps));
        if (isAac(currentCodec)) {
            // 码率档位是 L2HC 编码器的参数：从 AAC 切回 L2HC；空间音效仍开时自动改用手机端 Dolby。
            appliedSpatialKey = "";
            setPreferAac(false);
            autoAacAttempts = 0;
            requestCodec(CODEC_L2HC);
            status.setText("码率请求已发送：" + kbpsLabel(kbps) + "；正在自动切回 L2HC"
                    + (selectedSpatial != HuaweiSpatial.MODE_OFF
                            ? "（空间音效改由手机端 Dolby 渲染）" : "")
                    + "，通常约 1 秒内完成");
            maybeApplySpatial();
        } else {
            status.setText("码率请求已发送：" + kbpsLabel(kbps)
                    + "；生效值见上方「实际码率 / 推流状态」");
        }
        // 立即拉一次状态，让用户尽快看到是否生效。
        sendToBluetooth(new Intent(ACTION_QUERY));
        // 注意：不在这里自动重发空间音效 SPP 命令。切码率时打开 SPP 会话
        // 会干扰耳机音频链路（实测会让选择失效/回落到 320）。
    }

    private void setSpatial(int mode) {
        selectedSpatial = mode;
        prefs.edit().putInt(PREF_SPATIAL, mode).apply();
        appliedSpatialKey = "";
        lastSpatialWatchAtMs = 0L;
        render();
        sendToBluetooth(new Intent(ACTION_SPATIAL_SET).putExtra(EXTRA_SPATIAL, mode));
        if (mode != HuaweiSpatial.MODE_OFF) {
            setPreferAac(true);
            autoAacAttempts = 0;
            if (!isAac(currentCodec)) {
                // 华为原版独立空间音频只在 AAC 上由耳机端渲染：先把链路切到 AAC。
                requestCodec(CODEC_AAC);
                status.setText("已请求切到 AAC 以启用华为原版空间音效（耳机端渲染 + 耳机 IMU 头部跟踪）；"
                        + "切换自动完成，通常约 1 秒");
            } else {
                status.setText("已开启华为原版空间音效（" + HuaweiSpatial.label(mode)
                        + " · 耳机端渲染）；正在写入耳机 0x18…");
            }
        } else {
            setPreferAac(false);
            autoAacAttempts = 0;
            if (isAac(currentCodec)) {
                requestCodec(CODEC_L2HC);
                status.setText("已关闭空间音效；正在切回 L2HC 链路（恢复 320/640/960 高码率）…");
            } else {
                status.setText("已关闭空间音效（手机端 Dolby 阶段已停，耳机端空间模式归零）");
            }
        }
        maybeApplySpatial();
    }

    private void setScene(int scene) {
        selectedScene = (scene >= HuaweiSpatial.SCENE_DEFAULT
                && scene <= HuaweiSpatial.SCENE_CONCERT) ? scene : HuaweiSpatial.SCENE_DEFAULT;
        prefs.edit().putInt(PREF_SCENE, selectedScene).apply();
        appliedSpatialKey = "";
        render();
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) {
            status.setText("场景音效需先开启头部跟踪 / 固定；已保存选择：" + HuaweiSpatial.sceneLabel(selectedScene));
            return;
        }
        maybeApplySpatial();
        status.setText("场景音效：" + HuaweiSpatial.sceneLabel(selectedScene)
                + "（华为原版耳机端渲染时生效）");
    }

    /**
     * 按「当前链路 + 已选空间模式/场景」把配置写到正确的端：
     *  - AAC + 模式开 → 华为原版：SPP 写 0x18=1/2 + 场景 0x18/0x03 并回读；
     *  - L2HC + 模式开 → 手机端 Dolby：写耳机 0x18=0，头部跟踪时开 43/88 头姿流；
     *  - 关闭 → 写耳机 0x18=0、停手机端阶段。
     * 用配置键去重；失败不记键，下次状态广播/点击会重试。
     */
    private void maybeApplySpatial() {
        if (headset == null) refreshDevice();
        final BluetoothDevice device = headset;
        if (currentCodec == null || currentCodec.isEmpty()) return;
        if (device == null) {
            spatialResult.setText("未找到已配对的华为耳机；无法写入耳机空间模式");
            return;
        }
        final int mode = selectedSpatial;
        final int scene = selectedScene;
        final String engine = currentEngineKey();
        final String key = currentCodec + "|" + mode + "|" + scene + "|" + engine;
        if (key.equals(appliedSpatialKey)) return;
        final long now = System.currentTimeMillis();
        if (preferAac && mode != HuaweiSpatial.MODE_OFF && !isAac(currentCodec)
                && now - lastCodecRequestAtMs < AAC_WAIT_TIMEOUT_MS) {
            // 正在等链路切到 AAC：先不要写手机端 0x18=0 或开 SPP，避免切换期间
            // 打断重协商 / 耳机在起流瞬间把刚写的设置清掉。
            spatialResult.setText("正在切换到 AAC（华为原版空间音效需要 AAC 链路）…");
            return;
        }
        if (lastCodecChangeAtMs > 0 && now - lastCodecChangeAtMs < SPATIAL_CODEC_SETTLE_MS) {
            // 刚发生 codec 切换：等流稳定后再写耳机，避免起流阶段写入被耳机重置。
            if (spatialSettleRunnable == null) spatialSettleRunnable = this::maybeApplySpatial;
            handler.removeCallbacks(spatialSettleRunnable);
            handler.postDelayed(spatialSettleRunnable,
                    SPATIAL_CODEC_SETTLE_MS - (now - lastCodecChangeAtMs) + 50L);
            return;
        }
        if (spatialApplyBusy) {
            pendingSpatialKey = key;
            return;
        }
        if (now - lastSpatialApplyAtMs < SPATIAL_APPLY_THROTTLE_MS) {
            pendingSpatialKey = key;
            handler.postDelayed(this::maybeApplySpatial, SPATIAL_APPLY_THROTTLE_MS + 100L);
            return;
        }
        appliedSpatialKey = key;
        spatialApplyBusy = true;
        lastSpatialApplyAtMs = now;
        spatialResult.setText("native".equals(engine)
                ? "正在写入华为原版空间模式（" + HuaweiSpatial.label(mode)
                        + " / 场景：" + HuaweiSpatial.sceneLabel(scene) + "，耳机端渲染）…"
                : ("phone".equals(engine)
                        ? "正在配置 L2HC 手机端 Dolby 渲染（" + HuaweiSpatial.label(mode) + "）…"
                        : "正在关闭耳机端空间模式与手机端渲染…"));
        executor.execute(() -> {
            final HuaweiSpatial.Result result = "native".equals(engine)
                    ? HuaweiSpatial.configureNative(device, mode, scene)
                    : HuaweiSpatial.configurePhoneRenderer(device, mode);
            runOnUiThread(() -> {
                spatialApplyBusy = false;
                lastSpatialApplyAtMs = System.currentTimeMillis();
                // 失败也记键，避免每秒状态广播触发 SPP 重试风暴；用户点击、链路切换或
                // AAC 看门狗查询到模式不一致时会清键重试。
                if (!result.written) {
                    Log.w("CodecInjectorSpatial", "stage=spatial event=apply_failed engine=" + engine
                            + " mode=" + mode + " detail=" + result.detail);
                }
                if (selectedSpatial == mode && engine.equals(currentEngineKey())) {
                    if (result.written) {
                        if ("native".equals(engine)) {
                            spatialResult.setText("华为原版空间音效："
                                    + HuaweiSpatial.label(mode)
                                    + " · 场景：" + HuaweiSpatial.sceneLabel(scene)
                                    + (result.confirmed
                                            ? "（耳机回读确认 mode=" + result.reportedMode + "）"
                                            : "（耳机未回读确认：" + result.detail + "）"));
                            status.setText("空间音效生效中（华为原版 · 耳机端渲染 · AAC 链路）");
                        } else if ("phone".equals(engine)) {
                            spatialResult.setText("手机端 Dolby 渲染已开启："
                                    + HuaweiSpatial.label(mode)
                                    + (mode == HuaweiSpatial.MODE_HEAD_TRACKING
                                            ? "（头姿来自耳机 IMU 43/89，经 PoseLink 送入渲染阶段）"
                                            : "（固定声场，不使用头姿）")
                                    + (result.confirmed ? "" : "（耳机 0x18 未确认归零：" + result.detail + "）"));
                            status.setText("空间音效生效中（L2HC · 手机端 Dolby 渲染）");
                        } else {
                            spatialResult.setText("空间音效已关闭（手机端渲染停止，耳机端空间模式归零）");
                            status.setText("空间音效已关闭");
                        }
                    } else {
                        spatialResult.setText("耳机空间配置未完成（" + result.detail + "）；"
                                + ("native".equals(engine)
                                        ? "华为原版需要耳机回读确认，可重试或点重连音频链路"
                                        : "手机端渲染开关已下发，头部跟踪需要耳机头姿流"));
                    }
                }
                updateHeadMotionText();
                render();
                if (pendingSpatialKey != null) {
                    String next = pendingSpatialKey;
                    pendingSpatialKey = null;
                    if (!next.equals(appliedSpatialKey)) maybeApplySpatial();
                }
            });
        });
    }

    /** 实时显示头姿 / 原生引擎状态：AAC 下华为原版由耳机自行跟踪，L2HC 下显示 43/89 读数。 */
    private void updateHeadMotionText() {
        if (headMotion == null) return;
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) {
            headMotion.setText("空间音效已关闭");
            return;
        }
        if (isAac(currentCodec)) {
            headMotion.setText(selectedSpatial == HuaweiSpatial.MODE_HEAD_TRACKING
                    ? "华为原版头部跟踪：耳机 IMU 在耳机端实时跟踪并渲染，手机端不再转发头姿"
                    : "华为原版固定声场：声场固定在正前方（耳机端渲染，不使用头姿）");
            return;
        }
        if (selectedSpatial != HuaweiSpatial.MODE_HEAD_TRACKING) {
            headMotion.setText("手机端 Dolby 固定声场不使用头姿（当前 L2HC 链路；华为原版渲染需 AAC）");
            return;
        }
        long age = HuaweiSpatial.poseAgeMs();
        int ack = HuaweiSpatial.poseSwitchAck();
        if (age == Long.MAX_VALUE) {
            String why;
            if (ack == -1) why = "等待耳机接受头姿流请求…";
            else if (ack == 1) why = "耳机拒绝（TWS 左右耳链路断开）";
            else if (ack == 2) why = "耳机拒绝（本机不是当前播放设备，先在手机上播放音频）";
            else why = "尚未收到耳机头动数据（请先播放音频）";
            headMotion.setText("手机端渲染 · 耳机头姿读数：" + why);
            return;
        }
        headMotion.setText(String.format(Locale.ROOT,
                "手机端渲染 · 耳机头姿读数：yaw %+.1f° · pitch %+.1f°（%d ms 前，序号 %d）→ 驱动 Dolby 渲染阶段",
                HuaweiSpatial.poseYawDeg(), HuaweiSpatial.posePitchDeg(), age,
                HuaweiSpatial.poseSeq()));
    }

    /**
     * 周期看门狗：
     *  - L2HC 手机端渲染 + 头部跟踪：2.5 秒收不到 43/89 就重新发 43/88 使能；
     *  - AAC 华为原版：每 8 秒查询一次耳机回报的模式，被重置（例如耳机入盒/重连）就重写。
     */
    private void spatialWatchdog() {
        updateHeadMotionText();
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) return;
        if (currentCodec == null || currentCodec.isEmpty()) return;
        if (spatialApplyBusy || nativeCheckBusy || executor.isShutdown()) return;
        final BluetoothDevice device = headset;
        if (device == null) return;
        final long now = System.currentTimeMillis();
        if (isAac(currentCodec)) {
            if (now - lastNativeCheckAtMs < NATIVE_CHECK_GAP_MS) return;
            if (now - lastSpatialApplyAtMs < SPATIAL_APPLY_MIN_GAP_MS) return;
            lastNativeCheckAtMs = now;
            nativeCheckBusy = true;
            final int wantMode = selectedSpatial;
            executor.execute(() -> {
                final HuaweiSpatial.Result result = HuaweiSpatial.query(device);
                runOnUiThread(() -> {
                    nativeCheckBusy = false;
                    if (selectedSpatial != wantMode || !isAac(currentCodec)) return;
                    if (result.ok() && result.reportedMode != wantMode) {
                        appliedSpatialKey = "";
                        maybeApplySpatial();
                    }
                });
            });
            return;
        }
        if (selectedSpatial != HuaweiSpatial.MODE_HEAD_TRACKING) return;
        if (now - lastSpatialWatchAtMs < SPATIAL_WATCH_GAP_MS) return;
        if (now - lastSpatialApplyAtMs < SPATIAL_APPLY_MIN_GAP_MS) return;
        if (HuaweiSpatial.poseAgeMs() <= 2500) return;
        lastSpatialWatchAtMs = now;
        executor.execute(() -> HuaweiSpatial.requestPoseStream(device, true));
    }

    private void refreshSpatialState() {
        final BluetoothDevice device = headset;
        if (device == null) {
            spatialResult.setText("未找到已配对的华为耳机");
            return;
        }
        spatialResult.setText("正在读取耳机当前状态…");
        executor.execute(() -> {
            final HuaweiSpatial.Result result = HuaweiSpatial.query(device);
            runOnUiThread(() -> {
                if (result.ok()) {
                    spatialResult.setText("耳机回报空间模式："
                            + HuaweiSpatial.label(result.reportedMode)
                            + " · 当前引擎：" + engineShortName());
                } else {
                    spatialResult.setText("未读到耳机状态（" + result.detail + "）");
                }
                updateHeadMotionText();
            });
        });
    }

    private String engineShortName() {
        String engine = currentEngineKey();
        if ("native".equals(engine)) return "华为原版（耳机端渲染）";
        if ("phone".equals(engine)) return "手机端 Dolby（L2HC 回落）";
        return "关闭";
    }

    private void render() {
        for (int i = 0; i < bitrateButtons.length; ++i) {
            bitrateButtons[i].setSelected(kbpsValues[i] == selectedKbps);
        }
        for (int i = 0; i < spatialButtons.length; ++i) {
            spatialButtons[i].setSelected(spatialValues[i] == selectedSpatial);
        }
        for (int i = 0; i < sceneButtons.length; ++i) {
            sceneButtons[i].setSelected(sceneValues[i] == selectedScene);
        }
        codecButtons[0].setSelected(!isAac(currentCodec));
        codecButtons[1].setSelected(isAac(currentCodec));
        for (int i = 0; i < rateButtons.length; ++i) {
            rateButtons[i].setSelected(RATE_VALUES[i] == selectedRateHz);
        }
        // L2HC 固定 24-bit；AAC 下位深由系统决定，界面仍标 24-bit 作为 L2HC 目标值。
        bitsButtons[0].setSelected(false);
        bitsButtons[1].setSelected(true);
        bitsButtons[2].setSelected(false);

        if (spatialEngine != null) spatialEngine.setText(engineSummary());
        requestedBitrate.setText(kbpsLabel(selectedKbps));
        ladderView.setText(ladderText());
        renderStreaming();
        renderLink();

        boolean declared = true;
        if (selectedKbps > 0 && ladder.length > 1) {
            declared = false;
            for (int i = 1; i < ladder.length; ++i) {
                if (ladder[i] == selectedKbps) declared = true;
            }
        }
        bitrateNote.setText(declared
                ? "当前档位在耳机声明范围内；如实际码率不一致，请检查 vendor 配置是否接受该档。"
                : "所选档位不在耳机声明范围内（超频）。耳机可能拒绝配置或静音，请以「实际码率」为准。");
    }

    private String engineSummary() {
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) return "空间音效引擎：关闭";
        if (currentCodec == null || currentCodec.isEmpty()) {
            return "空间音效引擎：等待链路状态…";
        }
        if (isAac(currentCodec)) {
            return "空间音效引擎：华为原版（耳机端固件渲染 + 耳机 IMU 头部跟踪）· 链路 AAC";
        }
        return "空间音效引擎：手机端 Dolby（L2HC 链路回退；华为原版需要 AAC）· 链路 "
                + (currentCodec.isEmpty() ? "未知" : currentCodec);
    }

    /** 当前链路一行：编解码器 · 采样率 · 位深（实际协商结果，不是请求值）。 */
    private void renderLink() {
        if (currentCodec == null || currentCodec.isEmpty()) {
            linkState.setText(R.string.link_state);
            return;
        }
        StringBuilder out = new StringBuilder("当前链路：").append(currentCodec);
        if (currentRateHz > 0) out.append(" · ").append(rateLabel(currentRateHz));
        if (currentBits > 0) out.append(" · ").append(currentBits).append("-bit");
        if (selectedSpatial != HuaweiSpatial.MODE_OFF) {
            out.append(isAac(currentCodec)
                    ? "（空间音效：华为原版 · 耳机端渲染）"
                    : "（空间音效：L2HC 手机端 Dolby 渲染）");
        }
        if (CODEC_L2HC.equalsIgnoreCase(currentCodec) && selectedRateHz > 0
                && currentRateHz > 0 && currentRateHz != selectedRateHz) {
            out.append("（已选 ").append(rateLabel(selectedRateHz)).append("，待重协商）");
        }
        linkState.setText(out.toString());
    }

    /** 把「实际码率」「是否真的在出帧」「封包形状」一起呈现，让码率是否生效可判断。 */
    private void renderStreaming() {
        if (!stateReceived) {
            actualBitrate.setText("未同步");
            actualBitrate.setTextColor(0xFFFF8A65);
            streamingState.setText("等待蓝牙进程响应 — 请确认 LSPosed 模块已启用、"
                    + "作用域包含蓝牙，并已重新连接耳机");
            streamingState.setTextColor(0xFFFF8A65);
            frameShape.setText(R.string.frame_shape_unknown);
            frameShape.setTextColor(0xFF8B96A8);
            return;
        }
        actualBitrate.setText(actualKbps > 0 ? actualKbps + " kbps" : "0 kbps");
        actualBitrate.setTextColor(0xFF64B5FF);

        // so 内部读回码率：与请求/实际并列，直接看出 so 有没有接受高码率。
        if (readbackKbps > 0) {
            readbackBitrate.setText(readbackKbps + " kbps");
            if (selectedKbps > 0 && readbackKbps < selectedKbps) {
                readbackBitrate.setTextColor(0xFFFF8A65);
            } else {
                readbackBitrate.setTextColor(0xFFB8C2D2);
            }
        } else {
            readbackBitrate.setText("无读回");
            readbackBitrate.setTextColor(0xFF8B96A8);
        }

        // 封包形状：驱动层一帧只交一个 BT_HDR（packetCount 恒为 1），
        // 超过 stream_mtu 时由栈切成 fragmentCount 个 AVDTP 分片，
        // 每片开头的 L2HC 头（首片 0x01 / 续片 0x00）已由 native 预置。
        if (frameBytes > 0) {
            String shape = "帧形状：" + frameBytes + " B / " + packetCount + " 包"
                    + (fragmentCount > 0 ? " · 栈分 " + fragmentCount + " 片（每片带头）" : "")
                    + (packetCount == 1 ? "，正确" : "，异常：被自己切片");
            frameShape.setText(shape);
            frameShape.setTextColor(packetCount == 1 ? 0xFF69C07A : 0xFFFF8A65);
        } else {
            frameShape.setText(R.string.frame_shape_unknown);
            frameShape.setTextColor(0xFF8B96A8);
        }

        if (lastFrameMs == Integer.MAX_VALUE) {
            streamingState.setText("尚未出帧 — 编码器已连接但没有音频帧输出（未开始播放？）");
            streamingState.setTextColor(0xFFFFB74D);
        } else if (lastFrameMs <= 600) {
            streamingState.setText("正在推流 · " + lastFrameMs + " ms 前出帧");
            streamingState.setTextColor(0xFF69C07A);
        } else if (lastFrameMs < 5000) {
            streamingState.setText("推流变慢 · " + (lastFrameMs / 1000.0) + " s 前出帧");
            streamingState.setTextColor(0xFFFFB74D);
        } else {
            streamingState.setText("已停止推流 · " + (lastFrameMs / 1000) + " s 未出帧");
            streamingState.setTextColor(0xFFFF8A65);
        }
    }

    private String ladderText() {
        List<String> parts = new ArrayList<>();
        for (int i = 1; i < ladder.length; ++i) parts.add(ladder[i] + "k");
        return parts.isEmpty() ? "连接后显示" : String.join(" · ", parts);
    }

    private static String kbpsLabel(int kbps) {
        return kbps == 0 ? "自适应" : kbps + " kbps";
    }

    private static String rateLabel(int hz) {
        switch (hz) {
            case 44100: return "44.1 kHz";
            case 48000: return "48.0 kHz";
            case 88200: return "88.2 kHz";
            case 96000: return "96.0 kHz";
            default: return hz > 0 ? (hz / 1000.0) + " kHz" : "未知采样率";
        }
    }

    private void refreshDevice() {
        headset = HuaweiSpatial.findHeadset(BluetoothAdapter.getDefaultAdapter());
        deviceName.setText(headset == null
                ? getString(R.string.device_unknown)
                : (headset.getName() + "  ·  " + headset.getAddress()));
    }

    private void requestBluetoothIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[] {Manifest.permission.BLUETOOTH_CONNECT}, REQ_BT);
                return;
            }
        }
        refreshDevice();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                                     int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT) refreshDevice();
    }

    @Override protected void onStart() {
        super.onStart();
        registerReceiver();
        startPolling();
        pushSavedState();
    }

    /**
     * 回到前台时把已保存的空间模式 / 采样率重新同步给蓝牙进程；不发送任何 codec 切换。
     * 蓝牙进程比较当前状态后对已一致项直接跳过，不会重复触发重协商。
     */
    private void pushSavedState() {
        sendToBluetooth(new Intent(ACTION_SPATIAL_SET).putExtra(EXTRA_SPATIAL, selectedSpatial));
        if (selectedRateHz > 0) {
            sendToBluetooth(new Intent(ACTION_RATE_SET).putExtra(EXTRA_RATE_HZ, selectedRateHz));
        }
        lastSpatialWatchAtMs = 0L;
        lastNativeCheckAtMs = 0L;
        if (selectedSpatial != HuaweiSpatial.MODE_OFF) {
            // 空间音效开着回到前台：重新下发一次耳机配置（防 Activity 重建/耳机重置）。
            appliedSpatialKey = "";
            maybeApplySpatial();
        }
    }

    @Override protected void onStop() {
        super.onStop();
        stopPolling();
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        // 刻意不在 onStop 断开 SPP：L2HC 头部跟踪的 43/89 头姿流绑在这条会话上，
        // 退到后台切去音乐 App 播放时仍需持续把头姿送进 Dolby 阶段；华为原版配置
        // 写完即释放会话，不依赖前台。
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    /** 前台每秒拉一次状态，让「实际码率/推流状态」接近实时。 */
    private void startPolling() {
        stopPolling();
        pollRunnable = new Runnable() {
            @Override public void run() {
                sendToBluetooth(new Intent(ACTION_QUERY));
                spatialWatchdog();
                handler.postDelayed(this, POLL_INTERVAL_MS);
            }
        };
        handler.post(pollRunnable);
    }

    private void stopPolling() {
        if (pollRunnable != null) {
            handler.removeCallbacks(pollRunnable);
            pollRunnable = null;
        }
    }

    private void registerReceiver() {
        if (receiverRegistered) return;
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                String action = intent.getAction();
                if (ACTION_STATE.equals(action) && intent.hasExtra(EXTRA_LADDER)) {
                    int[] received = intent.getIntArrayExtra(EXTRA_LADDER);
                    if (received != null) ladder = received;
                    actualKbps = intent.getIntExtra(EXTRA_ACTUAL_KBPS, 0);
                    readbackKbps = intent.getIntExtra(EXTRA_READBACK_KBPS, 0);
                    frameBytes = intent.getIntExtra(EXTRA_FRAME_BYTES, 0);
                    packetCount = intent.getIntExtra(EXTRA_PACKET_COUNT, 0);
                    fragmentCount = intent.getIntExtra(EXTRA_FRAGMENT_COUNT, 0);
                    lastFrameMs = intent.getIntExtra(EXTRA_LAST_FRAME_MS, Integer.MAX_VALUE);
                    String codec = intent.getStringExtra(EXTRA_CURRENT_CODEC);
                    if (codec != null && !codec.equalsIgnoreCase(currentCodec)) {
                        // codec 变了（L2HC ↔ AAC）：记录时间，SPP 写入延后到流稳定之后。
                        lastCodecChangeAtMs = System.currentTimeMillis();
                        currentCodec = codec;
                    }
                    currentRateHz = intent.getIntExtra(EXTRA_CURRENT_RATE_HZ, 0);
                    currentBits = intent.getIntExtra(EXTRA_CURRENT_BITS, 0);
                    stateReceived = true;
                    // 只在用户尚未主动选档时，用蓝牙进程的 mode 初始化回显。
                    if (!userPickedBitrate) {
                        int target = intent.getIntExtra(EXTRA_TARGET_KBPS, 0);
                        int mode = intent.getIntExtra(EXTRA_MODE, 0);
                        int kbps = target > 0 ? target : kbpsAt(ladder, mode);
                        if (kbps > 0 && kbps != selectedKbps) {
                            selectedKbps = kbps;
                            prefs.edit().putInt(PREF_KBPS, kbps).apply();
                        }
                    }
                    render();
                    final long now = System.currentTimeMillis();
                    if (isAac(currentCodec)) {
                        aacRequestInFlight = false;
                        autoAacAttempts = 0;
                    } else if (CODEC_L2HC.equalsIgnoreCase(currentCodec)) {
                        if (aacRequestInFlight && now - lastCodecRequestAtMs > 4000L) {
                            aacRequestInFlight = false;
                        }
                        // 耳机重连后可能又回到 L2HC：若用户偏好华为原版空间音效（开启空间模式时
                        // 默认如此），自动补切 AAC 一次（每次连接最多 2 次，间隔 6 秒）。
                        if (selectedSpatial != HuaweiSpatial.MODE_OFF && preferAac
                                && !aacRequestInFlight && autoAacAttempts < 2
                                && now - lastCodecRequestAtMs > 6000L) {
                            ++autoAacAttempts;
                            requestCodec(CODEC_AAC);
                        }
                    }
                    // 链路 codec 变化（L2HC ↔ AAC）或首次拿到链路状态时，按引擎重配耳机/手机渲染。
                    maybeApplySpatial();
                    updateHeadMotionText();
                }
                // SPATIAL_STATE 仅用于确认蓝牙进程在线，不覆盖用户的操作反馈文案。
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_STATE);
        registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        receiverRegistered = true;
    }

    /** ladder 是 [role,kbps] 对，mode 索引对应第 mode 对的 kbps。 */
    private static int kbpsAt(int[] values, int mode) {
        if (values == null) return 0;
        int index = mode * 2 + 1;
        return index < values.length ? values[index] : 0;
    }
}
