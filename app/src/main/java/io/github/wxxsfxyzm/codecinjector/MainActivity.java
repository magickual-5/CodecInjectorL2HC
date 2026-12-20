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
import android.widget.Button;
import android.widget.TextView;
import io.github.wxxsfxyzm.codecinjector.spatial.HuaweiSpatial;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 独立控制 App：一个页面里切换 L2HC 码率、链路编码格式（编解码器 / 采样率 / 位深，
 * 等同开发者选项里的蓝牙编解码器各项）与华为原版空间音效，并实时显示「请求值」
 * 「实际生效值」「是否真的在推流」「封包形状」，避免界面显示成功但实际没生效。
 *
 * <p>两个关键约定：
 * <ul>
 *   <li>所有发往蓝牙进程的广播都必须 setShareIdentityEnabled(true)，否则蓝牙进程
 *       用 getSentFromPackage() 鉴权时会拒绝，导致控制与状态查询全部失效。</li>
 *   <li>华为耳机的「独立空间音频」由耳机端渲染，但固件只允许在 AAC 下启用
 *       （官方说明：开启空间音频后音频编解码被自动设为 AAC 且无法修改）。
 *       所以开启空间音效时 App 先切到 AAC，等链路确认、且音频流稳定（延迟 1.8 s）
 *       后再下发 SPP 命令；此后在 AAC 下由看门狗周期性回读核对，被重置就重写。
 *       关闭空间音效后恢复用户选择的编解码器（默认 L2HC）并释放 SPP 会话。</li>
 * </ul>
 */
public final class MainActivity extends Activity {
    private static final String ACTION_PREFIX = "io.github.wxxsfxyzm.codecinjector.action.";
    private static final String ACTION_KBPS_SET = ACTION_PREFIX + "L2HC_KBPS_SET";
    private static final String ACTION_QUERY = ACTION_PREFIX + "L2HC_QUALITY_QUERY";
    private static final String ACTION_STATE = ACTION_PREFIX + "L2HC_QUALITY_STATE";
    private static final String ACTION_SPATIAL_SET = ACTION_PREFIX + "L2HC_SPATIAL_SET";
    private static final String ACTION_CODEC_SET = ACTION_PREFIX + "L2HC_CODEC_SET";
    private static final String ACTION_RATE_SET = ACTION_PREFIX + "L2HC_RATE_SET";
    private static final String EXTRA_KBPS = "kbps";
    private static final String EXTRA_MODE = "mode";
    private static final String EXTRA_LADDER = "ladder";
    private static final String EXTRA_ACTUAL_KBPS = "actual_kbps";
    private static final String EXTRA_TARGET_KBPS = "target_kbps";
    private static final String EXTRA_READBACK_KBPS = "readback_kbps";
    private static final String EXTRA_LAST_FRAME_MS = "last_frame_ms";
    private static final String EXTRA_FRAME_BYTES = "frame_bytes";
    private static final String EXTRA_PACKET_COUNT = "packet_count";
    private static final String EXTRA_SPATIAL = "spatial";
    private static final String EXTRA_CODEC = "codec";
    private static final String EXTRA_RATE_HZ = "rate_hz";
    private static final String EXTRA_CURRENT_CODEC = "current_codec";
    private static final String EXTRA_CURRENT_RATE_HZ = "current_rate_hz";
    private static final String EXTRA_CURRENT_BITS = "current_bits";
    private static final String BLUETOOTH_PACKAGE = "com.android.bluetooth";
    private static final long POLL_INTERVAL_MS = 1000L;
    // 切到 AAC 后等待链路确认的最长时间；超时说明没切过去，此时绝不写 SPP（写了也不生效）。
    private static final long SPATIAL_AAC_TIMEOUT_MS = 6000L;
    // AAC 确认后再等音频流稳定才写 SPP：刚重协商完 A2DP 流正在重建，
    // 太早写的空间模式会被耳机在起流时重置（「自动切 AAC 后头部追踪无效」的元凶）。
    private static final long SPATIAL_AFTER_AAC_DELAY_MS = 1800L;
    // 空间音效看门狗：AAC 下周期性核对耳机模式，被重置就重写；只在 AAC 下做，
    // 不再碰 L2HC 高码率（L2HC 下常驻 SPP 会干扰码率锁定）。
    private static final long SPATIAL_WATCH_GAP_MS = 4000L;
    private static final long SPATIAL_APPLY_MIN_GAP_MS = 3000L;

    private static final String PREFS = "codecinjector_app";
    private static final String PREF_KBPS = "bitrate_kbps";
    private static final String PREF_SPATIAL = "spatial_mode";
    private static final String PREF_CODEC = "codec_name";
    private static final String PREF_RATE_HZ = "sample_rate_hz";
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
    private TextView headMotion;
    private TextView linkState;
    private Button[] bitrateButtons;
    private Button[] spatialButtons;
    private Button[] codecButtons;
    private Button[] rateButtons;
    private Button[] bitsButtons;

    private int selectedKbps;
    private int selectedSpatial;
    private String selectedCodec = CODEC_L2HC;
    private int selectedRateHz = 96000;
    private int actualKbps;
    private int readbackKbps;
    private int frameBytes;
    private int packetCount;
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
    // 已点空间音效、正在等链路切到 AAC 后再下发 SPP 的模式；-1=无。
    private int pendingSpatialMode = HuaweiSpatial.MODE_UNKNOWN;
    // 已确认 AAC、等待「流稳定后再写 SPP」的延迟任务。
    private Runnable scheduledSpatialApply;
    private boolean spatialApplyBusy;
    private long lastSpatialApplyAtMs;
    private long lastSpatialWatchAtMs;
    private long lastPoseRequestAtMs;
    private final Runnable spatialTimeoutRunnable = new Runnable() {
        @Override public void run() {
            if (pendingSpatialMode == HuaweiSpatial.MODE_UNKNOWN) return;
            final int mode = pendingSpatialMode;
            pendingSpatialMode = HuaweiSpatial.MODE_UNKNOWN;
            if (isCurrentAac()) {
                scheduleSpatialApply(mode, 0);
                return;
            }
            // 没切到 AAC 就绝不写 SPP：L2HC 下命令会被回读确认却不生效，还会误导用户。
            final String now = currentCodec == null || currentCodec.isEmpty()
                    ? "未知" : currentCodec;
            spatialResult.setText("未能确认链路切到 AAC（当前：" + now
                    + "），空间音效命令未写入；请重试，或先在上方「链路格式」手动点 AAC 再选空间音效");
            status.setText("空间音效未生效：链路不是 AAC");
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        selectedKbps = prefs.getInt(PREF_KBPS, 0);
        selectedSpatial = prefs.getInt(PREF_SPATIAL, HuaweiSpatial.MODE_OFF);
        String savedCodec = prefs.getString(PREF_CODEC, CODEC_L2HC);
        selectedCodec = CODEC_AAC.equals(savedCodec) ? CODEC_AAC : CODEC_L2HC;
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
        headMotion = findViewById(R.id.head_motion);
        linkState = findViewById(R.id.link_state);

        bitrateButtons = new Button[] {
                findViewById(R.id.bitrate_adaptive),
                findViewById(R.id.bitrate_320),
                findViewById(R.id.bitrate_640),
                findViewById(R.id.bitrate_960)};
        spatialButtons = new Button[] {
                findViewById(R.id.spatial_off),
                findViewById(R.id.spatial_head),
                findViewById(R.id.spatial_fixed)};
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
        findViewById(R.id.spatial_refresh).setOnClickListener(v -> refreshSpatialState());

        render();
        requestBluetoothIfNeeded();
    }

    /**
     * 发往蓝牙进程的广播统一走这里：必须共享调用方身份，否则蓝牙进程
     * getSentFromPackage() 拿到 null，鉴权失败直接丢弃（这是之前所有控制失效的根因）。
     */
    private void sendToBluetooth(Intent intent) {
        intent.setPackage(BLUETOOTH_PACKAGE);
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        sendBroadcast(intent, null, options.toBundle());
    }

    private String effectiveCodec() {
        // 耳机端独立空间音效只在 AAC 下被固件启用。
        return selectedSpatial != HuaweiSpatial.MODE_OFF ? CODEC_AAC : selectedCodec;
    }

    private void sendCodecRequest(String codec) {
        sendToBluetooth(new Intent(ACTION_CODEC_SET).putExtra(EXTRA_CODEC, codec));
    }

    private void setCodecChoice(String codec) {
        selectedCodec = codec;
        prefs.edit().putString(PREF_CODEC, codec).apply();
        if (CODEC_L2HC.equals(codec) && selectedSpatial != HuaweiSpatial.MODE_OFF) {
            // 要 L2HC 就必须先关掉空间音效（它锁 AAC）；setSpatial 会用新的 selectedCodec。
            setSpatial(HuaweiSpatial.MODE_OFF);
            return;
        }
        render();
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) sendCodecRequest(codec);
        status.setText(getString(R.string.codec_sent_note) + "（" + codecLabel(codec) + "）");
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
        status.setText("码率请求已发送：" + kbpsLabel(kbps)
                + "；生效值见上方「实际码率 / 推流状态」");
        // 立即拉一次状态，让用户尽快看到是否生效。
        sendToBluetooth(new Intent(ACTION_QUERY));
        // 注意：不在这里自动重发空间音效 SPP 命令。切码率时立刻打开 SPP 会话
        // 会干扰耳机音频链路（实测会让选择失效/回落到 320），空间音效只在
        // 用户点空间按钮时写入一次即可。
    }

    private boolean isCurrentAac() {
        return CODEC_AAC.equalsIgnoreCase(currentCodec);
    }

    private void cancelScheduledSpatialApply() {
        if (scheduledSpatialApply != null) {
            handler.removeCallbacks(scheduledSpatialApply);
            scheduledSpatialApply = null;
        }
    }

    /**
     * AAC 确认后延迟写入 SPP：刚重协商完 A2DP 流正处于重建/起流阶段，耳机固件会在
     * 起流时重置空间模式，立即写入会被冲掉；等流稳定再写才生效。
     * 延迟窗口内链路若又变回 L2HC，则回到「等待 AAC」而不是硬写。
     */
    private void scheduleSpatialApply(final int mode, long delayMs) {
        cancelScheduledSpatialApply();
        scheduledSpatialApply = new Runnable() {
            @Override public void run() {
                scheduledSpatialApply = null;
                if (selectedSpatial != mode) return;
                if (mode != HuaweiSpatial.MODE_OFF && !isCurrentAac()) {
                    pendingSpatialMode = mode;
                    handler.removeCallbacks(spatialTimeoutRunnable);
                    handler.postDelayed(spatialTimeoutRunnable, SPATIAL_AAC_TIMEOUT_MS);
                    return;
                }
                applySpatialToEarbuds(mode);
            }
        };
        handler.postDelayed(scheduledSpatialApply, Math.max(0L, delayMs));
    }

    private void setSpatial(int mode) {
        selectedSpatial = mode;
        prefs.edit().putInt(PREF_SPATIAL, mode).apply();
        handler.removeCallbacks(spatialTimeoutRunnable);
        cancelScheduledSpatialApply();
        render();
        // 通知 native 让路：非关闭时关掉本模块 Dolby，避免二次处理。
        sendToBluetooth(new Intent(ACTION_SPATIAL_SET)
                .putExtra(EXTRA_SPATIAL, mode == HuaweiSpatial.MODE_OFF ? 0 : 1));

        if (mode == HuaweiSpatial.MODE_OFF) {
            pendingSpatialMode = HuaweiSpatial.MODE_UNKNOWN;
            // 关闭空间音效后恢复用户选的编解码器（默认 L2HC）。
            sendCodecRequest(effectiveCodec());
            applySpatialToEarbuds(HuaweiSpatial.MODE_OFF);
            return;
        }
        // 开启空间音效：耳机端渲染固件只在 AAC 下启用，先切 AAC。
        sendCodecRequest(CODEC_AAC);
        if (isCurrentAac()) {
            pendingSpatialMode = HuaweiSpatial.MODE_UNKNOWN;
            spatialResult.setText("链路已是 AAC：等待音频流稳定后写入「"
                    + HuaweiSpatial.label(mode) + "」…");
            scheduleSpatialApply(mode, SPATIAL_AFTER_AAC_DELAY_MS);
        } else {
            pendingSpatialMode = mode;
            spatialResult.setText("正在切换到 AAC（耳机端空间音效仅在 AAC 下生效），确认并等流稳定后写入「"
                    + HuaweiSpatial.label(mode) + "」…");
            handler.postDelayed(spatialTimeoutRunnable, SPATIAL_AAC_TIMEOUT_MS);
        }
        status.setText("空间音效需要通过 AAC 链路下发；确认 AAC 后会自动写入耳机");
    }

    /** 通过 SPP 向耳机写入空间模式并回读确认（在后台线程执行）。 */
    private void applySpatialToEarbuds(final int mode) {
        final BluetoothDevice device = headset;
        if (device == null) {
            spatialResult.setText("未找到已配对的华为耳机，无法下发 SPP 命令");
            return;
        }
        if (spatialApplyBusy || executor.isShutdown()) return;  // 上一次尚未结束/页面已销毁
        spatialApplyBusy = true;
        lastSpatialApplyAtMs = System.currentTimeMillis();
        spatialResult.setText("正在写入 " + HuaweiSpatial.label(mode) + " 并读取耳机确认…");
        executor.execute(() -> {
            final HuaweiSpatial.Result result = HuaweiSpatial.apply(device, mode);
            if (mode == HuaweiSpatial.MODE_OFF) {
                // 关闭空间音效后释放 SPP 会话：常驻 SPP 会干扰 L2HC 码率锁定。
                HuaweiSpatial.drop(device);
            }
            runOnUiThread(() -> {
                spatialApplyBusy = false;
                lastSpatialApplyAtMs = System.currentTimeMillis();
                if (selectedSpatial != mode) {
                    // 写入期间用户又换了选择：丢弃这次结果，按最新选择重来。
                    if (selectedSpatial != HuaweiSpatial.MODE_OFF && isCurrentAac()) {
                        scheduleSpatialApply(selectedSpatial, 500L);
                    }
                    return;
                }
                if (result.ok()) {
                    spatialResult.setText("耳机已确认：" + HuaweiSpatial.label(result.reportedMode)
                            + (mode == HuaweiSpatial.MODE_HEAD_TRACKING
                            ? "（AAC 链路 · 头动读数见下方）" : ""));
                    status.setText("空间音效写入并回读成功");
                } else if (result.written && result.reportedMode != HuaweiSpatial.MODE_UNKNOWN) {
                    spatialResult.setText("耳机当前是「" + HuaweiSpatial.label(result.reportedMode)
                            + "」，与请求的「" + HuaweiSpatial.label(mode) + "」不一致");
                    status.setText("写入已发出，但耳机状态未切换到目标值");
                } else {
                    spatialResult.setText("写入失败或耳机未回读确认（" + result.detail + "）"
                            + "；请确认耳机支持独立空间音频并已开启 SPP 控制");
                    status.setText("空间音效未确认生效");
                }
                updateHeadMotionText();
            });
        });
    }

    /** 实时显示耳机 43/89 头姿读数：证明耳机 IMU 是否在跟踪，也能看出流是否被拒。 */
    private void updateHeadMotionText() {
        if (headMotion == null) return;
        if (selectedSpatial != HuaweiSpatial.MODE_HEAD_TRACKING) {
            headMotion.setText("耳机头动读数：仅「头部跟踪」模式开启时显示");
            return;
        }
        long age = HuaweiSpatial.poseAgeMs();
        int ack = HuaweiSpatial.poseSwitchAck();
        if (age == Long.MAX_VALUE) {
            String why;
            if (ack == -1) why = "等待耳机接受头姿流请求…";
            else if (ack == 1) why = "耳机拒绝（TWS 左右耳链路断开）";
            else if (ack == 2) why = "耳机拒绝（本机不是当前播放设备，先在手机上播放音频）";
            else why = "尚未收到耳机头动数据";
            headMotion.setText("耳机头动读数：" + why);
            return;
        }
        headMotion.setText(String.format(Locale.ROOT,
                "耳机头动读数：yaw %+.1f° · pitch %+.1f°（%d ms 前，序号 %d）",
                HuaweiSpatial.poseYawDeg(), HuaweiSpatial.posePitchDeg(), age,
                HuaweiSpatial.poseSeq()));
    }

    /**
     * 空间音效看门狗：仅在前台、AAC 链路、空间音效开启时运行。周期性回读耳机模式，
     * 被重置/写丢就重写；头部跟踪时若头姿流停了也重新使能。L2HC 下绝不打开 SPP。
     */
    private void spatialWatchdog() {
        updateHeadMotionText();
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) return;
        if (!isCurrentAac()) return;
        if (spatialApplyBusy || scheduledSpatialApply != null
                || pendingSpatialMode != HuaweiSpatial.MODE_UNKNOWN) return;
        final long now = System.currentTimeMillis();
        if (now - lastSpatialWatchAtMs < SPATIAL_WATCH_GAP_MS) return;
        if (now - lastSpatialApplyAtMs < SPATIAL_APPLY_MIN_GAP_MS) return;
        final BluetoothDevice device = headset;
        if (device == null || executor.isShutdown()) return;
        lastSpatialWatchAtMs = now;
        final int want = selectedSpatial;
        executor.execute(() -> {
            final HuaweiSpatial.Result q = HuaweiSpatial.query(device);
            if (q.ok() && q.reportedMode == want) {
                if (want == HuaweiSpatial.MODE_HEAD_TRACKING
                        && HuaweiSpatial.poseAgeMs() > 2500
                        && System.currentTimeMillis() - lastPoseRequestAtMs > 3000) {
                    lastPoseRequestAtMs = System.currentTimeMillis();
                    HuaweiSpatial.requestPoseStream(device, true);
                }
                return;
            }
            runOnUiThread(() -> {
                if (selectedSpatial == want && isCurrentAac() && !spatialApplyBusy) {
                    applySpatialToEarbuds(want);
                }
            });
        });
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
                    spatialResult.setText("耳机当前：" + HuaweiSpatial.label(result.reportedMode));
                } else {
                    spatialResult.setText("未读到耳机状态（" + result.detail + "）");
                }
                updateHeadMotionText();
            });
        });
    }

    private void render() {
        for (int i = 0; i < bitrateButtons.length; ++i) {
            bitrateButtons[i].setSelected(kbpsValues[i] == selectedKbps);
        }
        for (int i = 0; i < spatialButtons.length; ++i) {
            spatialButtons[i].setSelected(spatialValues[i] == selectedSpatial);
        }
        String effective = effectiveCodec();
        codecButtons[0].setSelected(CODEC_L2HC.equals(effective));
        codecButtons[1].setSelected(CODEC_AAC.equals(effective));
        for (int i = 0; i < rateButtons.length; ++i) {
            rateButtons[i].setSelected(RATE_VALUES[i] == selectedRateHz);
        }
        // L2HC 固定 24-bit；AAC 下位深由系统决定，界面仍标 24-bit 作为 L2HC 目标值。
        bitsButtons[0].setSelected(false);
        bitsButtons[1].setSelected(true);
        bitsButtons[2].setSelected(false);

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

    /** 当前链路一行：编解码器 · 采样率 · 位深（实际协商结果，不是请求值）。 */
    private void renderLink() {
        if (currentCodec == null || currentCodec.isEmpty()) {
            linkState.setText(R.string.link_state);
            return;
        }
        StringBuilder out = new StringBuilder("当前链路：").append(currentCodec);
        if (currentRateHz > 0) out.append(" · ").append(rateLabel(currentRateHz));
        if (currentBits > 0) out.append(" · ").append(currentBits).append("-bit");
        if (CODEC_L2HC.equals(currentCodec) && selectedRateHz > 0
                && currentRateHz > 0 && currentRateHz != selectedRateHz) {
            out.append("（已选 ").append(rateLabel(selectedRateHz)).append("，待重协商）");
        }
        if (selectedSpatial != HuaweiSpatial.MODE_OFF && !CODEC_AAC.equals(currentCodec)) {
            out.append("（空间音效需 AAC）");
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

        // 封包形状：一帧一包才是正确的（由栈做 RTP 兼容分片）。
        // 包数 > 1 说明帧被自己切片，高码率必然断续/无声。
        if (frameBytes > 0) {
            frameShape.setText("帧形状：" + frameBytes + " B / " + packetCount + " 包"
                    + (packetCount == 1 ? "（一帧一包，正确）" : "（被切片，异常）"));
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

    private static String codecLabel(String codec) {
        return CODEC_AAC.equals(codec) ? "AAC" : "L2HC";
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
     * 回到前台时把已保存的编解码器 / 采样率 / 空间模式重新同步给蓝牙进程。
     * 蓝牙进程比较当前协商结果后对已一致项直接跳过，不会重复触发重协商。
     */
    private void pushSavedState() {
        sendToBluetooth(new Intent(ACTION_SPATIAL_SET)
                .putExtra(EXTRA_SPATIAL, selectedSpatial == HuaweiSpatial.MODE_OFF ? 0 : 1));
        sendCodecRequest(effectiveCodec());
        if (selectedRateHz > 0) {
            sendToBluetooth(new Intent(ACTION_RATE_SET).putExtra(EXTRA_RATE_HZ, selectedRateHz));
        }
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) {
            // 空间音效关闭时确保没有残留的 SPP 会话（L2HC 高码率下常驻 SPP 会干扰码率）。
            HuaweiSpatial.drop(headset);
            return;
        }
        // 空间音效已开启：等 AAC 确认、流稳定后自动重发一次 SPP 命令（耳机可能重置过模式）。
        pendingSpatialMode = selectedSpatial;
        handler.removeCallbacks(spatialTimeoutRunnable);
        handler.postDelayed(spatialTimeoutRunnable, SPATIAL_AAC_TIMEOUT_MS);
        spatialResult.setText("正在确认 AAC 链路并重发「"
                + HuaweiSpatial.label(selectedSpatial) + "」…");
    }

    @Override protected void onStop() {
        super.onStop();
        stopPolling();
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        // 刻意不在 onStop 断开 SPP：耳机的空间模式/头姿流绑在会话上，退到后台就关会话
        // 是「选了头部跟踪、切去放歌就没效果」的原因之一。只有关闭空间音效（或回到
        // 前台发现已关闭）时才 drop，避免常驻 SPP 干扰 L2HC 码率。
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacks(spatialTimeoutRunnable);
        cancelScheduledSpatialApply();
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
                    lastFrameMs = intent.getIntExtra(EXTRA_LAST_FRAME_MS, Integer.MAX_VALUE);
                    String codec = intent.getStringExtra(EXTRA_CURRENT_CODEC);
                    if (codec != null) currentCodec = codec;
                    currentRateHz = intent.getIntExtra(EXTRA_CURRENT_RATE_HZ, 0);
                    currentBits = intent.getIntExtra(EXTRA_CURRENT_BITS, 0);
                    stateReceived = true;
                    // 只在用户尚未主动选档时，用蓝牙进程的 mode 初始化回显。
                    // 一旦用户点过码率，就绝不让这里回写的选择覆盖掉——
                    // 旧代码每秒轮询都会把 640/960 覆盖回蓝牙进程的 320，
                    // 这正是「选了没反应、界面锁死 320」的显示层成因。
                    if (!userPickedBitrate) {
                        // 优先用 native 的显式目标码率（App 直接按 kbps 下发，0=自适应）；
                        // 老版本没有这个 extra 时再退回按 mode 查阶梯。
                        int target = intent.getIntExtra(EXTRA_TARGET_KBPS, 0);
                        int mode = intent.getIntExtra(EXTRA_MODE, 0);
                        int kbps = target > 0 ? target : kbpsAt(ladder, mode);
                        if (kbps > 0 && kbps != selectedKbps) {
                            selectedKbps = kbps;
                            prefs.edit().putInt(PREF_KBPS, kbps).apply();
                        }
                    }
                    render();
                    // 空间音效挂起中：确认链路已到 AAC 后，再等音频流稳定才写 SPP。
                    if (pendingSpatialMode != HuaweiSpatial.MODE_UNKNOWN && isCurrentAac()) {
                        final int mode = pendingSpatialMode;
                        pendingSpatialMode = HuaweiSpatial.MODE_UNKNOWN;
                        handler.removeCallbacks(spatialTimeoutRunnable);
                        status.setText("链路已切到 AAC，等待音频流稳定后写入耳机空间音效");
                        scheduleSpatialApply(mode, SPATIAL_AFTER_AAC_DELAY_MS);
                    }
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
