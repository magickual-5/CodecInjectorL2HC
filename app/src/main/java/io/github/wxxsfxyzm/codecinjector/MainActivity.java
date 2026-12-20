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
 * 独立控制 App：一个页面里切换 L2HC 码率、链路采样率/位深（等同开发者选项）与空间音效，
 * 并实时显示「请求值」「实际生效值」「是否真的在推流」「封包形状」。
 *
 * <p>空间音效方案（2026-12-20 起）：不再自动把链路切到 AAC。本 ROM 上原地重协商
 * codec（L2HC→AAC / 96k→48k）会让 A2DP 写路径冻结 → 耳机无声、播放器照走且点什么都
 * 救不回来（见 docs/codec-switch-fix-plan.md）。改为在 L2HC 编码前由手机端 Dolby
 * 阶段渲染空间音频，头姿来自耳机 43/89 四元数（经 PoseLink 送入蓝牙进程）：
 *   - 选「头部跟踪」：开启手机端空间渲染 + 耳机 43/88 头姿流 → 转向时 yaw/pitch 实时变化；
 *   - 选「固定」：只开手机端固定声场，姿态归零；
 *   - 关闭：停掉手机端阶段并释放 SPP 会话。
 * 全程不改 codec / 采样率，L2HC 96 kHz 与 640 / 960 档位不受影响。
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
    // 头部跟踪看门狗：头姿流 2.5 秒没样本就重发 43/88 使能（间隔 4 秒）。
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
    private Button audioRecover;
    private Button[] bitrateButtons;
    private Button[] spatialButtons;
    private Button[] codecButtons;
    private Button[] rateButtons;
    private Button[] bitsButtons;

    private int selectedKbps;
    private int selectedSpatial;
    // 固定走 L2HC：本 ROM 的 L2HC↔AAC 原地重协商会冻结 A2DP（见类注释）。
    private final String selectedCodec = CODEC_L2HC;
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
    // 若启动/回到前台时发现链路还停在 AAC（旧版本或开发者选项遗留），自动请求蓝牙进程
    // 以「物理重连」的方式回到 L2HC；只发一次，避免失败时反复重连。
    private boolean l2hcSwitchRequested;
    private boolean spatialApplyBusy;
    private long lastSpatialApplyAtMs;
    private long lastSpatialWatchAtMs;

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
        // 旧版本存过 "aac"（自动切 AAC 留下的）：一律固定 L2HC。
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

    private void setCodecChoice(String codec) {
        if (!CODEC_L2HC.equals(codec)) {
            showAacDisabled();
            return;
        }
        render();
        if (CODEC_L2HC.equals(currentCodec)) {
            status.setText("当前已是 L2HC 链路");
            return;
        }
        sendCodecRequest(CODEC_L2HC);
        status.setText("已请求回到 L2HC：蓝牙进程会断开并重连 A2DP（约 2~3 秒），"
                + "期间不断播放器，重连后链路为 L2HC");
    }

    private void showAacDisabled() {
        status.setText("已禁用切到 AAC：本机在播放中原地重协商 L2HC↔AAC 会冻结 A2DP "
                + "写路径（耳机无声且之后点什么都无效）。空间音效现在直接在 L2HC 下由"
                + "手机端 Dolby 渲染，无需切换编解码器。");
        render();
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
        status.setText("码率请求已发送：" + kbpsLabel(kbps)
                + "；生效值见上方「实际码率 / 推流状态」");
        // 立即拉一次状态，让用户尽快看到是否生效。
        sendToBluetooth(new Intent(ACTION_QUERY));
        // 注意：不在这里自动重发空间音效 SPP 命令。切码率时打开 SPP 会话
        // 会干扰耳机音频链路（实测会让选择失效/回落到 320）。
    }

    private void setSpatial(int mode) {
        selectedSpatial = mode;
        prefs.edit().putInt(PREF_SPATIAL, mode).apply();
        render();
        // 原生端模式 0/1/2：驱动 L2HC 编码前的手机端 Dolby 空间渲染阶段；
        // 不改 codec、不改采样率，因此不会触碰 A2DP 重协商。
        sendToBluetooth(new Intent(ACTION_SPATIAL_SET).putExtra(EXTRA_SPATIAL, mode));
        lastSpatialWatchAtMs = 0L;
        applySpatialToEarbuds(mode);
        status.setText(mode == HuaweiSpatial.MODE_OFF
                ? "已关闭空间音效：手机端 Dolby 阶段停止，耳机端引擎保持关闭"
                : "已开启手机端空间渲染（" + HuaweiSpatial.label(mode)
                        + "），正在配置耳机头姿流；L2HC 链路与码率不变");
    }

    /**
     * 配置耳机端（后台线程）：写 0x18=0 关闭耳机固件渲染；头部跟踪时发 43/88 打开
     * 耳机 IMU 头姿流（43/89 由 SPP 读线程解析后经 PoseLink 送给 Dolby 阶段）。
     * 关闭/固定模式释放 SPP 会话，避免影响 L2HC 高码率。
     */
    private void applySpatialToEarbuds(final int mode) {
        final BluetoothDevice device = headset;
        if (device == null) {
            spatialResult.setText("未找到已配对的华为耳机；手机端空间渲染仍已开启，"
                    + "但无法读取耳机 IMU，头部跟踪不会生效");
            return;
        }
        if (spatialApplyBusy || executor.isShutdown()) return;  // 上一次尚未结束/页面已销毁
        spatialApplyBusy = true;
        lastSpatialApplyAtMs = System.currentTimeMillis();
        spatialResult.setText(mode == HuaweiSpatial.MODE_OFF
                ? "正在关闭手机端空间渲染并释放耳机控制会话…"
                : "正在配置耳机（关闭耳机端引擎"
                        + (mode == HuaweiSpatial.MODE_HEAD_TRACKING ? "、开启头姿流" : "")
                        + "）…");
        executor.execute(() -> {
            final HuaweiSpatial.Result result =
                    HuaweiSpatial.configurePhoneRenderer(device, mode);
            if (mode != HuaweiSpatial.MODE_HEAD_TRACKING) {
                // 关闭或固定声场不需要保持 SPP 会话：常驻会话会干扰 L2HC 码率锁定。
                HuaweiSpatial.drop(device);
            }
            runOnUiThread(() -> {
                spatialApplyBusy = false;
                lastSpatialApplyAtMs = System.currentTimeMillis();
                if (selectedSpatial != mode) {
                    // 写入期间用户又换了选择：按最新选择重来一次。
                    applySpatialToEarbuds(selectedSpatial);
                    return;
                }
                if (result.written) {
                    if (mode == HuaweiSpatial.MODE_OFF) {
                        spatialResult.setText("空间音效已关闭（手机端渲染停止，耳机端引擎关闭）");
                    } else if (mode == HuaweiSpatial.MODE_HEAD_TRACKING) {
                        spatialResult.setText("手机端 Dolby 空间渲染已开启：头部跟踪"
                                + (result.confirmed ? "" : "（耳机端 0x18 回读未确认，已按关闭处理）")
                                + "；转动头部看下方读数");
                    } else {
                        spatialResult.setText("手机端 Dolby 空间渲染已开启：固定声场（不随头部转动）");
                    }
                    status.setText("空间音效生效中（L2HC · 手机端 Dolby 渲染）");
                } else {
                    spatialResult.setText("耳机头姿配置未完成（" + result.detail
                            + "）；手机端渲染开关已下发，头部跟踪需耳机 IMU 数据");
                    status.setText("空间音效：耳机头姿未就绪（可点重连音频链路后重试）");
                }
                updateHeadMotionText();
            });
        });
    }

    /** 实时显示耳机 43/89 头姿读数：证明耳机 IMU 与 PoseLink 到 Dolby 阶段的链路正常。 */
    private void updateHeadMotionText() {
        if (headMotion == null) return;
        if (selectedSpatial != HuaweiSpatial.MODE_HEAD_TRACKING) {
            headMotion.setText(selectedSpatial == HuaweiSpatial.MODE_FIXED
                    ? "耳机头姿：固定声场模式不使用头姿"
                    : "耳机头姿读数：仅「头部跟踪」模式开启时显示");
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
            headMotion.setText("耳机头姿读数：" + why);
            return;
        }
        headMotion.setText(String.format(Locale.ROOT,
                "耳机头姿读数：yaw %+.1f° · pitch %+.1f°（%d ms 前，序号 %d）→ 驱动手机端空间渲染",
                HuaweiSpatial.poseYawDeg(), HuaweiSpatial.posePitchDeg(), age,
                HuaweiSpatial.poseSeq()));
    }

    /**
     * 头姿流看门狗：仅「头部跟踪」模式。2.5 秒收不到 43/89 就重新发 43/88 使能
     * （切歌/暂停恢复/耳机重置头姿流后自动补开）。不再写 0x18、不查空间模式。
     */
    private void spatialWatchdog() {
        updateHeadMotionText();
        if (selectedSpatial != HuaweiSpatial.MODE_HEAD_TRACKING) return;
        if (spatialApplyBusy || executor.isShutdown()) return;
        final long now = System.currentTimeMillis();
        if (now - lastSpatialWatchAtMs < SPATIAL_WATCH_GAP_MS) return;
        if (now - lastSpatialApplyAtMs < SPATIAL_APPLY_MIN_GAP_MS) return;
        if (HuaweiSpatial.poseAgeMs() <= 2500) return;
        final BluetoothDevice device = headset;
        if (device == null) return;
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
                    spatialResult.setText("手机端空间渲染：" + HuaweiSpatial.label(selectedSpatial)
                            + "；耳机端引擎：" + HuaweiSpatial.label(result.reportedMode));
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
        // 固定 L2HC：编解码器按钮高亮 L2HC，AAC 不可选。
        codecButtons[0].setSelected(true);
        codecButtons[1].setSelected(false);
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
        if (selectedSpatial != HuaweiSpatial.MODE_OFF) {
            out.append("（空间音效：手机端 Dolby 渲染）");
        }
        if (CODEC_L2HC.equals(currentCodec) && selectedRateHz > 0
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
        if (selectedSpatial == HuaweiSpatial.MODE_OFF) {
            // 空间音效关闭时确保没有残留的 SPP 会话（L2HC 高码率下常驻 SPP 会干扰码率）。
            HuaweiSpatial.drop(headset);
            return;
        }
        // 头部跟踪回到前台：头姿流若被暂停/断开，由看门狗补发 43/88。
        lastSpatialWatchAtMs = 0L;
    }

    @Override protected void onStop() {
        super.onStop();
        stopPolling();
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        // 刻意不在 onStop 断开 SPP：头部跟踪模式下 43/89 头姿流绑在这条会话上，
        // 退到后台切去音乐 App 播放时仍需持续把头姿送进 Dolby 阶段。只有关闭/固定
        // 模式（applySpatialToEarbuds 内）才 drop。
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
                    if (codec != null) currentCodec = codec;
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
                    // 链路若停在 AAC（旧版本遗留 / 开发者选项切过）：自动让蓝牙进程
                    // 通过物理重连回到 L2HC（只请求一次，失败不循环重连）。
                    if (!currentCodec.isEmpty() && !CODEC_L2HC.equalsIgnoreCase(currentCodec)
                            && currentCodec.equalsIgnoreCase("AAC")) {
                        if (!l2hcSwitchRequested) {
                            l2hcSwitchRequested = true;
                            sendCodecRequest(CODEC_L2HC);
                            status.setText("检测到链路是 AAC：已请求断开重连回到 L2HC（约 2~3 秒）");
                        }
                    } else if (CODEC_L2HC.equalsIgnoreCase(currentCodec)) {
                        l2hcSwitchRequested = false;
                    }
                    render();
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
