// 作者：WorkBuddy
package io.github.wxxsfxyzm.codecinjector.spatial;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import io.github.wxxsfxyzm.codecinjector.core.PoseLink;

/**
 * 华为耳机「独立空间音频 / Unlimited spatial audio」的头部追踪控制。
 *
 * <p>协议事实（与 HuaweiPods / EncoDeck 的开源实现逐字节核对）：
 * <ul>
 *   <li>传输：蓝牙经典 RFCOMM/SPP，标准 SPP UUID，常见 channel 1（Pro 3 / FreeClip 2）
 *       或 16（5i）；</li>
 *   <li>帧：{@code 5A [len:u16be] 00 [svc] [cmd] <TLV...> [crc16:u16be]}，
 *       CRC-16/XMODEM 覆盖 CRC 之前所有字节；</li>
 *   <li>空间音频：svc=0x2B、cmd=0xB4、feature=0x18、field=0x02，
 *       value 0=关闭 / 1=头部跟踪 / 2=固定；</li>
 *   <li><b>写完必须回读</b>：耳机在状态帧里回 {@code 2B B4 01 01 18 02 01 [mode]}，
 *       只写不读无法确认设置是否真的被接受。</li>
 * </ul>
 *
 * <p>三态写帧（已与 HuaweiPods 的抓包向量逐字节比对）：
 * <pre>
 *   关闭      5A0009002BB401011802010060ED
 *   头部跟踪  5A0009002BB401011802010170CC
 *   固定      5A0009002BB401011802010240AF
 * </pre>
 *
 * <p>兼容性边界：只有支持「独立空间音频」的机型（FreeClip 2 / FreeBuds 7i /
 * FreeBuds Pro 5 等）能通过耳机端渲染在非华为手机上听到头部追踪效果。
 * 「高清空间音频」机型（FreeBuds Pro 2/3、FreeBuds 6 等）需要华为手机侧渲染，
 * 写入可能成功但不会产生头随动听感。
 */
public final class HuaweiSpatial {
    private static final String TAG = "CodecInjectorSpatial";

    public static final int MODE_OFF = 0;
    public static final int MODE_HEAD_TRACKING = 1;
    public static final int MODE_FIXED = 2;
    public static final int MODE_UNKNOWN = -1;

    private static final byte MAGIC = 0x5A;
    private static final byte SERVICE = 0x2B;
    private static final byte COMMAND = (byte) 0xB4;
    private static final byte FEATURE = 0x18;
    private static final byte FIELD_MODE = 0x02;
    // 场景音效：同一 feature 0x18 的 field 0x03（0=默认空间 / 1=有声剧场 / 2=电影院 / 3=音乐厅）。
    // 只对耳机端原生渲染（AAC 链路）有意义；手机端 Dolby 渲染不使用耳机场景。
    private static final byte FIELD_SCENE = 0x03;
    public static final int SCENE_DEFAULT = 0;
    public static final int SCENE_THEATER = 1;
    public static final int SCENE_CINEMA = 2;
    public static final int SCENE_CONCERT = 3;
    // 注意：2BB4 的 feature 0x0B 是「头动控制」（来电时点头接听/摇头拒接），
    // 与空间音频的头部追踪无关；第三方逆向（headup / HuaweiPods）已证实不要把它
    // 当成空间音频开关，早期版本误发它只是顺带打开了来电头控，对头随动没有帮助。
    // 空间音频只有 0x18（0=关 / 1=头部跟踪 / 2=固定），耳机端 IMU 渲染在非华为手机
    // 上由固件自己运行。

    // 43/88 开关头姿数据流，43/89 推送四元数（headup 对 FreeClip 2 的实测结论）。
    // 同一 SPP 连接（RFCOMM ch1）上的 MBB 帧，仅用于在 App 里实时显示/验证耳机 IMU：
    // yaw/pitch 会随转头变化就说明耳机端在跟踪；听感有没有跟随则是耳机端渲染的事。
    private static final byte CMD_STREAM_SWITCH = 0x58;
    private static final byte CMD_STREAM_DATA = 0x59;

    /** 状态回报里 {2B B4 01 01 18 02 01} 之后紧跟模式字节。 */
    private static final byte[] STATE_PREFIX = {
            SERVICE, COMMAND, 0x01, 0x01, FEATURE, FIELD_MODE, 0x01};
    /** 场景音效状态回报前缀 {2B B4 01 01 18 03 01}，随后紧跟场景字节。 */
    private static final byte[] SCENE_STATE_PREFIX = {
            SERVICE, COMMAND, 0x01, 0x01, FEATURE, FIELD_SCENE, 0x01};

    // 最近一次 43/89 头姿样本（由 SPP 读线程更新，UI 线程直接读 volatile）。
    private static volatile float poseYawDeg;
    private static volatile float posePitchDeg;
    private static volatile int poseSeq = -1;
    private static volatile long poseAtMs;
    private static volatile int poseSwitchAck = -2;  // -2=未请求, -1=等待, 0=已接受, 1=TWS断链, 2=非当前播放设备
    // 手机端空间渲染（L2HC 编码前 Dolby）：头部跟踪模式下把 43/89 四元数换算成
    // yaw/pitch 经 PoseLink 送进蓝牙进程，驱动 Dolby 阶段的头随动。
    private static volatile boolean poseForward;

    private static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private static final int CONNECT_TIMEOUT_MS = 2500;
    private static final int READ_WINDOW_MS = 1800;

    /** 每个设备一个常驻会话：华为耳机要求在同一 SPP 会话里写完再读。 */
    private static final java.util.Map<String, Session> SESSIONS =
            new java.util.HashMap<>();

    private HuaweiSpatial() {
    }

    /** 一次操作的结果：写是否成功、耳机是否回读确认、回读到的模式。 */
    public static final class Result {
        public final boolean written;
        public final boolean confirmed;
        public final int reportedMode;
        public final String detail;

        Result(boolean written, boolean confirmed, int reportedMode, String detail) {
            this.written = written;
            this.confirmed = confirmed;
            this.reportedMode = reportedMode;
            this.detail = detail;
        }

        public boolean ok() {
            return written && confirmed;
        }

        @Override public String toString() {
            return "Result{written=" + written + ", confirmed=" + confirmed
                    + ", reported=" + reportedMode + ", detail=" + detail + '}';
        }
    }

    // ---------------------------------------------------------------------
    // 纯帧构造 / 解析（可在 JVM 单测里直接验证）
    // ---------------------------------------------------------------------

    /** 构造三态设置帧，14 字节。 */
    static byte[] buildSetFrame(int value) {
        if (value < MODE_OFF || value > MODE_FIXED) {
            throw new IllegalArgumentException("spatial value out of range: " + value);
        }
        byte[] frame = new byte[14];
        frame[0] = MAGIC;
        frame[1] = 0;
        frame[2] = (byte) (frame.length - 5);  // len 大端 0x0009
        frame[3] = 0;
        frame[4] = SERVICE;
        frame[5] = COMMAND;
        frame[6] = 0x01;
        frame[7] = 0x01;
        frame[8] = FEATURE;
        frame[9] = FIELD_MODE;
        frame[10] = 0x01;
        frame[11] = (byte) value;
        int crc = crc16Xmodem(frame, frame.length - 2);
        frame[12] = (byte) (crc >>> 8);
        frame[13] = (byte) crc;
        return frame;
    }

    /** 构造场景音效设置帧，14 字节（与 HuaweiPods 抓包常量逐字节一致）。 */
    static byte[] buildSceneFrame(int scene) {
        if (scene < SCENE_DEFAULT || scene > SCENE_CONCERT) {
            throw new IllegalArgumentException("spatial scene out of range: " + scene);
        }
        byte[] frame = new byte[14];
        frame[0] = MAGIC;
        frame[1] = 0;
        frame[2] = (byte) (frame.length - 5);  // len 大端 0x0009
        frame[3] = 0;
        frame[4] = SERVICE;
        frame[5] = COMMAND;
        frame[6] = 0x01;
        frame[7] = 0x01;
        frame[8] = FEATURE;
        frame[9] = FIELD_SCENE;
        frame[10] = 0x01;
        frame[11] = (byte) scene;
        int crc = crc16Xmodem(frame, frame.length - 2);
        frame[12] = (byte) (crc >>> 8);
        frame[13] = (byte) crc;
        return frame;
    }

    /** 权威抓包的状态查询帧：5A000A002BB4010118020003009B3F。 */
    static byte[] buildQueryFrame() {
        return fromHex("5A000A002BB4010118020003009B3F");
    }

    /**
     * 构造 MBB 帧：{@code 5A len(u16be) 00 service cmd <tlvs> crc16}，
     * len 从索引 3 的 00 数到 TLV 末尾（不含 CRC），总长 = 5 + len。
     */
    static byte[] buildMbbFrame(byte service, byte command, byte[] tlvs) {
        int len = 3 + tlvs.length;  // 00 + service + command + tlvs
        byte[] frame = new byte[5 + len];
        frame[0] = MAGIC;
        frame[1] = (byte) ((len >>> 8) & 0xFF);
        frame[2] = (byte) (len & 0xFF);
        frame[3] = 0;
        frame[4] = service;
        frame[5] = command;
        System.arraycopy(tlvs, 0, frame, 6, tlvs.length);
        int crc = crc16Xmodem(frame, frame.length - 2);
        frame[frame.length - 2] = (byte) (crc >>> 8);
        frame[frame.length - 1] = (byte) crc;
        return frame;
    }

    /** 43/88：开/关耳机头姿数据流（服务 43=0x2B，命令 88=0x58，TLV1=01 使能/00 关闭）。 */
    static byte[] buildStreamSwitchFrame(boolean on) {
        return buildMbbFrame(SERVICE, CMD_STREAM_SWITCH,
                new byte[] {0x01, 0x01, (byte) (on ? 1 : 0)});
    }

    /**
     * 43/89 四元数 → 头部角度（度）。与 headup 的 quat.rs 一致：
     * x-y-z 欧拉角，yaw&gt;0 左转、pitch&gt;0 低头（AOSP 的 pitch 是抬头为正，喂给
     * NativeBridge 时取负）。
     */
    static double yawDeg(double w, double x, double y, double z) {
        return Math.toDegrees(Math.atan2(2.0 * (w * z + x * y),
                1.0 - 2.0 * (y * y + z * z)));
    }

    static double pitchDeg(double w, double x, double y, double z) {
        double s = 2.0 * (w * y - z * x);
        if (s > 1.0) s = 1.0;
        if (s < -1.0) s = -1.0;
        return Math.toDegrees(Math.asin(s));
    }

    /** 一次 43/89 头姿样本。 */
    static final class Pose {
        final int seq;
        final float w;
        final float x;
        final float y;
        final float z;

        Pose(int seq, float w, float x, float y, float z) {
            this.seq = seq;
            this.w = w;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        double yaw() {
            return yawDeg(w, x, y, z);
        }

        double pitch() {
            return pitchDeg(w, x, y, z);
        }
    }

    /**
     * 解析一帧 43/89（把 fromHex 的完整帧传入）。不是 43/89 或 CRC 不对返回 null。
     * 帧布局：TLV1 = 01 04 seq(u32le)，TLV2 = 02 10 quat(4×f32le w,x,y,z)。
     */
    static Pose parsePoseFrame(byte[] frame, int off) {
        if (frame == null || off < 0 || off + 8 > frame.length) return null;
        if ((frame[off] & 0xFF) != 0x5A) return null;
        int len = ((frame[off + 1] & 0xFF) << 8) | (frame[off + 2] & 0xFF);
        int total = 5 + len;
        if (len < 8 || off + total > frame.length) return null;
        if ((frame[off + 4] & 0xFF) != 0x2B || (frame[off + 5] & 0xFF) != 0x59) {
            return null;
        }
        int expect = ((frame[off + total - 2] & 0xFF) << 8)
                | (frame[off + total - 1] & 0xFF);
        if (crc16Xmodem(frame, off, total - 2) != expect) return null;
        int p = off + 6;
        int end = off + total - 2;
        int seq = -1;
        float[] q = null;
        while (p + 2 <= end) {
            int tag = frame[p] & 0xFF;
            int tlen = frame[p + 1] & 0xFF;
            int v = p + 2;
            if (v + tlen > end) break;
            if (tag == 1 && tlen == 4) {
                seq = (frame[v] & 0xFF) | ((frame[v + 1] & 0xFF) << 8)
                        | ((frame[v + 2] & 0xFF) << 16) | ((frame[v + 3] & 0xFF) << 24);
            } else if (tag == 2 && tlen == 16) {
                q = new float[4];
                for (int i = 0; i < 4; ++i) q[i] = leFloat(frame, v + i * 4);
            }
            p = v + tlen;
        }
        if (seq < 0 || q == null) return null;
        float norm = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (!Float.isFinite(norm) || norm == 0f) return null;
        return new Pose(seq, q[0], q[1], q[2], q[3]);
    }

    private static float leFloat(byte[] b, int off) {
        int bits = (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
        return Float.intBitsToFloat(bits);
    }

    /** 在 MBB 字节流里找 1 帧 43/58 回复，返回 TLV2 的值（0 已接受/1/2）；没找到 -1。 */
    private static int parseStreamSwitchAck(byte[] stream) {
        if (stream == null) return -1;
        for (int i = 0; i + 9 <= stream.length; ++i) {
            if ((stream[i] & 0xFF) != 0x5A) continue;
            int len = ((stream[i + 1] & 0xFF) << 8) | (stream[i + 2] & 0xFF);
            int total = 5 + len;
            if (len < 4 || i + total > stream.length) continue;
            if ((stream[i + 4] & 0xFF) != 0x2B || (stream[i + 5] & 0xFF) != 0x58) continue;
            int p = i + 6;
            int end = i + total - 2;
            while (p + 2 <= end) {
                int tag = stream[p] & 0xFF;
                int tlen = stream[p + 1] & 0xFF;
                int v = p + 2;
                if (v + tlen > end) break;
                if (tag == 2 && tlen >= 1) return stream[v] & 0xFF;
                p = v + tlen;
            }
        }
        return -1;
    }

    /**
     * 从（可能拼接了多帧的）接收流里解析最后一次空间音频状态回报。
     * 返回 MODE_OFF / MODE_HEAD_TRACKING / MODE_FIXED，未读到返回 MODE_UNKNOWN。
     */
    static int parseState(byte[] stream) {
        if (stream == null) return MODE_UNKNOWN;
        int found = MODE_UNKNOWN;
        // 从 2 开始：允许 5A 00 ... 这样的帧头，也允许裸 TLV 流。
        for (int i = 2; i + STATE_PREFIX.length < stream.length; ++i) {
            boolean match = true;
            for (int j = 0; j < STATE_PREFIX.length; ++j) {
                if (stream[i + j] != STATE_PREFIX[j]) {
                    match = false;
                    break;
                }
            }
            if (!match) continue;
            int mode = stream[i + STATE_PREFIX.length] & 0xFF;
            if (mode <= MODE_FIXED) found = mode;
        }
        return found;
    }

    /**
     * 从接收流里解析最后一次场景音效状态回报（2B B4 01 01 18 03 01 [scene]）。
     * 返回 0..3，未读到返回 -1。
     */
    static int parseScene(byte[] stream) {
        if (stream == null) return -1;
        int found = -1;
        for (int i = 2; i + SCENE_STATE_PREFIX.length < stream.length; ++i) {
            boolean match = true;
            for (int j = 0; j < SCENE_STATE_PREFIX.length; ++j) {
                if (stream[i + j] != SCENE_STATE_PREFIX[j]) {
                    match = false;
                    break;
                }
            }
            if (!match) continue;
            int scene = stream[i + SCENE_STATE_PREFIX.length] & 0xFF;
            if (scene <= SCENE_CONCERT) found = scene;
        }
        return found;
    }

    public static String sceneLabel(int scene) {
        switch (scene) {
            case SCENE_THEATER: return "有声剧场";
            case SCENE_CINEMA: return "电影院";
            case SCENE_CONCERT: return "音乐厅";
            case SCENE_DEFAULT:
            default: return "默认空间";
        }
    }

    /** CRC-16/XMODEM：poly 0x1021，初值 0，无反射，无最终异或。 */
    static int crc16Xmodem(byte[] data, int len) {
        return crc16Xmodem(data, 0, len);
    }

    static int crc16Xmodem(byte[] data, int off, int len) {
        int crc = 0;
        for (int i = off; i < off + len; ++i) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int bit = 0; bit < 8; ++bit) {
                if ((crc & 0x8000) != 0) crc = (crc << 1) ^ 0x1021;
                else crc <<= 1;
            }
        }
        return crc & 0xFFFF;
    }

    // ---------------------------------------------------------------------
    // 会话与收发
    // ---------------------------------------------------------------------

    /**
     * 华为原版（耳机端）独立空间音频：写 0x18 = mode（0 关 / 1 头部跟踪 / 2 固定）并回读确认，
     * 非关闭时再写场景音效 0x18/0x03，然后关闭 SPP 会话（耳机固件自行渲染与 IMU 跟踪，
     * 不需要常驻连接）。华为固件只在 AAC 链路上真正启用该引擎；L2HC 下写入只保存设置、
     * 不会产生头随动，所以调用方（App）会先把链路切到 AAC。
     */
    public static Result configureNative(BluetoothDevice device, int mode, int scene) {
        if (device == null) return new Result(false, false, MODE_UNKNOWN, "no_device");
        final int safeMode = (mode < MODE_OFF || mode > MODE_FIXED) ? MODE_OFF : mode;
        final int safeScene = (scene < SCENE_DEFAULT || scene > SCENE_CONCERT)
                ? SCENE_DEFAULT : scene;
        Session session = null;
        try {
            session = obtain(device);
            session.clearRx();
            // 原生模式由耳机端渲染并跟踪，手机端不再经 PoseLink 喂头姿，避免二次处理。
            poseForward = false;
            poseSwitchAck = -2;
            session.write(buildSetFrame(safeMode));
            byte[] rx = session.waitForState(READ_WINDOW_MS);
            int reported = parseState(rx);
            if (reported != safeMode) {
                // 写操作的回报没等到：补一次查询，确认耳机当前真实状态。
                session.clearRx();
                session.write(buildQueryFrame());
                rx = session.waitForState(READ_WINDOW_MS);
                reported = parseState(rx);
            }
            final boolean confirmed = reported == safeMode;
            String detail = confirmed ? "native_confirmed"
                    : (reported == MODE_UNKNOWN ? "no_state_readback"
                            : "earbud_reports_" + label(reported));
            boolean sceneConfirmed = false;
            if (safeMode != MODE_OFF) {
                session.clearRx();
                session.write(buildSceneFrame(safeScene));
                byte[] sx = session.waitForScene(READ_WINDOW_MS);
                sceneConfirmed = parseScene(sx) == safeScene;
                detail += " scene=" + safeScene + (sceneConfirmed ? "_confirmed" : "_unconfirmed");
            }
            final String via = session.label;
            drop(device);
            session = null;
            Log.w(TAG, "stage=spatial event=huawei_native mode=" + safeMode
                    + " reported=" + reported + " confirmed=" + confirmed
                    + " scene=" + safeScene + " scene_confirmed=" + sceneConfirmed
                    + " via=" + via);
            return new Result(true, confirmed, reported, detail);
        } catch (Exception error) {
            Log.w(TAG, "stage=spatial event=huawei_native_error error="
                    + error.getClass().getSimpleName());
            if (session != null) drop(device);
            return new Result(false, false, MODE_UNKNOWN,
                    error.getClass().getSimpleName());
        }
    }

    /**
     * 手机端空间渲染（L2HC 链路回退方案，也是关闭空间音效时把耳机端 0x18 归零的入口）：
     *   - 耳机端 0x18 空间模式写 0（关闭耳机固件渲染，避免与手机 Dolby 阶段叠加）；
     *   - 头部跟踪：同一 SPP 会话发 43/88 使能耳机 IMU 43/89 四元数流，后续样本经
     *     PoseLink 转发给蓝牙进程的 Dolby 阶段；
     *   - 固定/关闭：发 43/88 关闭头姿流并把姿态归零；关闭/固定不保留 SPP 会话。
     */
    public static Result configurePhoneRenderer(BluetoothDevice device, int mode) {
        if (device == null) return new Result(false, false, MODE_UNKNOWN, "no_device");
        Session session = null;
        try {
            session = obtain(device);
            session.clearRx();
            session.write(buildSetFrame(MODE_OFF));
            byte[] rx = session.waitForState(READ_WINDOW_MS);
            int reported = parseState(rx);
            boolean earbudOff = reported == MODE_OFF;
            final boolean tracking = mode == MODE_HEAD_TRACKING;
            poseForward = tracking;
            poseSwitchAck = tracking ? -1 : -2;
            if (!tracking) {
                // 固定/关闭：姿态回正，避免沿用上一次头部朝向。
                PoseLink.send(0f, 0f);
            }
            session.write(buildStreamSwitchFrame(tracking));
            final String via = session.label;
            if (!tracking) {
                // 非头部跟踪不需要常驻 SPP：常驻会话会干扰 L2HC 码率锁定。
                drop(device);
                session = null;
            }
            Log.w(TAG, "stage=spatial event=phone_renderer mode=" + mode
                    + " earbud_mode=" + reported + " earbud_off=" + earbudOff
                    + " pose_stream=" + tracking + " via=" + via);
            return new Result(true, earbudOff, reported,
                    earbudOff ? "phone_renderer" : "earbud_mode_not_off");
        } catch (Exception error) {
            Log.w(TAG, "stage=spatial event=phone_renderer_error error="
                    + error.getClass().getSimpleName());
            if (session != null) drop(device);
            return new Result(false, false, MODE_UNKNOWN,
                    error.getClass().getSimpleName());
        }
    }

    /**
     * 写入并回读确认。先发 0x18 设置帧；若 1.8 秒内没有匹配的状态回报，再发一次查询帧。
     * 只有读回的 mode 与目标一致才算 confirmed。头部跟踪确认后再在同一会话里发
     * 43/88 打开头姿流（仅用于 App 显示/验证耳机 IMU，不依赖它才能跟头）。
     */
    public static Result apply(BluetoothDevice device, int mode) {
        if (device == null) return new Result(false, false, MODE_UNKNOWN, "no_device");
        Session session = null;
        try {
            session = obtain(device);
            session.clearRx();
            byte[] frame = buildSetFrame(mode);
            session.write(frame);
            Log.w(TAG, "stage=spatial event=write mode=" + mode
                    + " frame=" + hex(frame) + " via=" + session.label);
            byte[] rx = session.waitForState(READ_WINDOW_MS);
            int reported = parseState(rx);
            if (reported == mode) {
                afterSpatialConfirmed(session, mode);
                return new Result(true, true, reported, "confirmed via=" + session.label);
            }
            // 没等到写操作的回报：补一次查询，确认耳机当前真实状态。
            session.clearRx();
            session.write(buildQueryFrame());
            rx = session.waitForState(READ_WINDOW_MS);
            reported = parseState(rx);
            if (reported == mode) {
                afterSpatialConfirmed(session, mode);
                return new Result(true, true, reported, "confirmed_after_query");
            }
            if (reported != MODE_UNKNOWN) {
                return new Result(true, false, reported,
                        "earbud_reports_" + label(reported) + "_not_" + label(mode));
            }
            return new Result(true, false, MODE_UNKNOWN, "no_state_readback");
        } catch (Exception error) {
            Log.w(TAG, "stage=spatial event=apply_error error=" + error.getClass().getSimpleName());
            if (session != null) drop(device);
            return new Result(false, false, MODE_UNKNOWN,
                    error.getClass().getSimpleName());
        }
    }

    /** 模式确认后：头部跟踪才开头姿流；固定/关闭时关掉，避免白耗电。失败不影响结果。 */
    private static void afterSpatialConfirmed(Session session, int mode) {
        final boolean on = mode == MODE_HEAD_TRACKING;
        try {
            if (on) {
                poseSeq = -1;
                poseAtMs = 0;
            }
            byte[] sw = buildStreamSwitchFrame(on);
            poseSwitchAck = on ? -1 : -2;  // 先置「等待回复」再写，避免覆盖立刻到来的 ACK
            session.write(sw);
            Log.w(TAG, "stage=spatial event=pose_stream on=" + on
                    + " frame=" + hex(sw) + " via=" + session.label);
        } catch (IOException error) {
            Log.w(TAG, "stage=spatial event=pose_stream_error error="
                    + error.getClass().getSimpleName());
        }
    }

    /**
     * 单独开关头姿数据流（看门狗在流中断/重连后重发）。返回是否已写出。
     */
    public static boolean requestPoseStream(BluetoothDevice device, boolean on) {
        if (device == null) return false;
        try {
            Session session = obtain(device);
            poseForward = on;
            poseSwitchAck = on ? -1 : -2;
            session.write(buildStreamSwitchFrame(on));
            Log.w(TAG, "stage=spatial event=pose_stream_request on=" + on
                    + " via=" + session.label);
            return true;
        } catch (Exception error) {
            Log.w(TAG, "stage=spatial event=pose_stream_request_error error="
                    + error.getClass().getSimpleName());
            return false;
        }
    }

    /** 最近一次头姿的 yaw（度，正=左转）。 */ public static float poseYawDeg() {
        return poseYawDeg;
    }

    /** 最近一次头姿的 pitch（度，正=低头，headup 约定）。 */ public static float posePitchDeg() {
        return posePitchDeg;
    }

    /** 最近一次头姿距现在多少毫秒；从未收到返回 Long.MAX_VALUE。 */
    public static long poseAgeMs() {
        long at = poseAtMs;
        return at == 0 ? Long.MAX_VALUE : System.currentTimeMillis() - at;
    }

    /** 43/88 的回复：-2 未请求、-1 等待、0 已接受、1 耳机间断链、2 非当前播放设备。 */
    public static int poseSwitchAck() {
        return poseSwitchAck;
    }

    public static int poseSeq() {
        return poseSeq;
    }

    /** 只查询耳机当前空间音频模式，不写入。 */
    public static Result query(BluetoothDevice device) {
        if (device == null) return new Result(false, false, MODE_UNKNOWN, "no_device");
        Session session = null;
        try {
            session = obtain(device);
            session.clearRx();
            session.write(buildQueryFrame());
            byte[] rx = session.waitForState(READ_WINDOW_MS);
            int reported = parseState(rx);
            if (reported == MODE_UNKNOWN) {
                return new Result(true, false, MODE_UNKNOWN, "no_state_readback");
            }
            return new Result(true, true, reported, "queried via=" + session.label);
        } catch (Exception error) {
            Log.w(TAG, "stage=spatial event=query_error error=" + error.getClass().getSimpleName());
            if (session != null) drop(device);
            return new Result(false, false, MODE_UNKNOWN,
                    error.getClass().getSimpleName());
        }
    }

    /** 关闭并移除某设备的常驻会话（切换设备 / 重连后调用）。 */
    public static synchronized void drop(BluetoothDevice device) {
        if (device == null) return;
        Session old = SESSIONS.remove(device.getAddress());
        if (old != null) old.close();
    }

    private static synchronized Session obtain(BluetoothDevice device) throws IOException {
        Session existing = SESSIONS.get(device.getAddress());
        if (existing != null && existing.alive()) return existing;
        if (existing != null) {
            existing.close();
            SESSIONS.remove(device.getAddress());
        }
        Exception last = null;
        // 与 HuaweiPods 一致：每个候选重试 2 次，RFCOMM 建链常因时序失败一次。
        for (Candidate candidate : candidates(device)) {
            for (int attempt = 0; attempt < 2; ++attempt) {
                BluetoothSocket socket = null;
                try {
                    socket = candidate.create();
                    socket.connect();
                    Session created = new Session(socket, candidate.label);
                    SESSIONS.put(device.getAddress(), created);
                    Log.w(TAG, "stage=spatial event=connected via=" + candidate.label
                            + " attempt=" + (attempt + 1));
                    return created;
                } catch (Exception error) {
                    last = error;
                    if (socket != null) {
                        try { socket.close(); } catch (IOException ignored) { }
                    }
                    if (attempt == 0) {
                        try { Thread.sleep(350); } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            }
        }
        throw new IOException(last == null ? "no_candidate" : last.getClass().getSimpleName());
    }

    private static List<Candidate> candidates(BluetoothDevice device) {
        List<Candidate> out = new ArrayList<>();
        out.add(new Candidate("secure-spp",
                () -> device.createRfcommSocketToServiceRecord(SPP_UUID)));
        out.add(new Candidate("insecure-spp",
                () -> device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)));
        android.os.ParcelUuid[] uuids;
        try {
            uuids = device.getUuids();
        } catch (Throwable error) {
            uuids = null;
        }
        if (uuids != null) {
            for (android.os.ParcelUuid parcel : uuids) {
                if (parcel == null) continue;
                final UUID uuid = parcel.getUuid();
                if (SPP_UUID.equals(uuid) || isAudioService(uuid)) continue;
                out.add(new Candidate("sdp-secure-" + uuid,
                        () -> device.createRfcommSocketToServiceRecord(uuid)));
                out.add(new Candidate("sdp-insecure-" + uuid,
                        () -> device.createInsecureRfcommSocketToServiceRecord(uuid)));
            }
        }
        // 华为各代差异很大：Pro 3 / FreeClip 2 常用 1，5i 固定 16。
        for (int channel : new int[] {1, 16, 2, 3, 4, 5, 6, 7, 8}) {
            final int ch = channel;
            out.add(new Candidate("secure-channel-" + ch,
                    () -> hiddenChannelSocket(device, ch, true)));
            out.add(new Candidate("insecure-channel-" + ch,
                    () -> hiddenChannelSocket(device, ch, false)));
        }
        return out;
    }

    private static boolean isAudioService(UUID uuid) {
        String value = uuid.toString();
        if (!value.endsWith("-0000-1000-8000-00805f9b34fb") || !value.startsWith("0000")) {
            return false;
        }
        int serviceId;
        try {
            serviceId = Integer.parseInt(value.substring(4, 8), 16);
        } catch (NumberFormatException error) {
            return false;
        }
        return AUDIO_SERVICE_IDS.contains(serviceId);
    }

    private static final java.util.Set<Integer> AUDIO_SERVICE_IDS = java.util.Set.of(
            0x1108, 0x110A, 0x110B, 0x110C, 0x110D, 0x110E, 0x110F,
            0x1112, 0x111E, 0x111F);

    private static BluetoothSocket hiddenChannelSocket(BluetoothDevice device, int channel,
                                                       boolean secure) throws Exception {
        String name = secure ? "createRfcommSocket" : "createInsecureRfcommSocket";
        Method method = device.getClass().getMethod(name, int.class);
        return (BluetoothSocket) method.invoke(device, channel);
    }

    /** 一条常驻 SPP 会话：一个后台读线程把收到的字节累积到缓冲区。 */
    private static final class Session {
        final BluetoothSocket socket;
        final OutputStream out;
        final ByteArrayOutputStream rx = new ByteArrayOutputStream();
        // 头姿解析专用的 MBB 帧重组缓冲（43/89 是未请求的异步推送流）。
        final ByteArrayOutputStream mbbBuf = new ByteArrayOutputStream();
        final Object lock = new Object();
        final String label;
        volatile boolean closed;

        Session(BluetoothSocket socket, String label) throws IOException {
            this.socket = socket;
            this.label = label;
            this.out = socket.getOutputStream();
            final InputStream in = socket.getInputStream();
            Thread reader = new Thread(() -> {
                byte[] buffer = new byte[4096];
                while (!closed) {
                    try {
                        int n = in.read(buffer);
                        if (n < 0) break;
                        synchronized (lock) {
                            rx.write(buffer, 0, n);
                            // 空间音效常驻会话不再由 onStop 断开；rx 只给 apply/query
                            // 的短窗口用，长期挂着头姿流时要限长，保留尾部即可。
                            if (rx.size() > 65536) {
                                byte[] all = rx.toByteArray();
                                rx.reset();
                                rx.write(all, all.length - 2048, 2048);
                            }
                            scanMbbLocked(buffer, n);
                            lock.notifyAll();
                        }
                    } catch (IOException error) {
                        break;
                    }
                }
            }, "spatial-spp-reader");
            reader.setDaemon(true);
            reader.start();
        }

        /** 重组 MBB 帧：解析 43/89 头姿更新静态状态，记录 43/88 回复。须持锁调用。 */
        private void scanMbbLocked(byte[] chunk, int n) {
            mbbBuf.write(chunk, 0, n);
            byte[] b = mbbBuf.toByteArray();
            int pos = 0;
            while (pos + 5 <= b.length) {
                if ((b[pos] & 0xFF) != 0x5A) {
                    ++pos;
                    continue;
                }
                int len = ((b[pos + 1] & 0xFF) << 8) | (b[pos + 2] & 0xFF);
                int total = 5 + len;
                if (len < 4 || len > 512) {
                    ++pos;
                    continue;
                }
                if (pos + total > b.length) break;
                if ((b[pos + 4] & 0xFF) == 0x2B) {
                    int cmd = b[pos + 5] & 0xFF;
                    if (cmd == 0x59) {
                        Pose p = parsePoseFrame(b, pos);
                        if (p != null) {
                            poseSeq = p.seq;
                            poseYawDeg = (float) p.yaw();
                            posePitchDeg = (float) p.pitch();
                            poseAtMs = System.currentTimeMillis();
                            if (poseForward) {
                                // PoseLink 约定：yaw 正=左转；pitch 正=抬头。
                                // 耳机四元数 pitch 正=低头（headup 约定），取负。
                                PoseLink.send((float) Math.toRadians(poseYawDeg),
                                        (float) -Math.toRadians(posePitchDeg));
                            }
                        }
                    } else if (cmd == 0x58) {
                        byte[] one = new byte[total];
                        System.arraycopy(b, pos, one, 0, total);
                        int ack = parseStreamSwitchAck(one);
                        if (ack >= 0) poseSwitchAck = ack;
                    }
                }
                pos += total;
            }
            mbbBuf.reset();
            int left = b.length - pos;
            if (left > 2048) {
                pos = b.length - 512;
                left = 512;
            }
            if (left > 0) mbbBuf.write(b, pos, left);
        }

        boolean alive() {
            return !closed && socket.isConnected();
        }

        void write(byte[] frame) throws IOException {
            out.write(frame);
            out.flush();
        }

        void clearRx() {
            synchronized (lock) {
                rx.reset();
            }
        }

        /** 等待出现可解析的空间音频状态帧，返回当前累积的接收流。 */
        byte[] waitForState(int timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (lock) {
                while (true) {
                    byte[] snapshot = rx.toByteArray();
                    if (parseState(snapshot) != MODE_UNKNOWN) return snapshot;
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) return snapshot;
                    try {
                        lock.wait(left);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return snapshot;
                    }
                }
            }
        }

        /** 等待出现可解析的场景音效状态帧（2B B4 ... 18 03 01 [scene]）。 */
        byte[] waitForScene(int timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (lock) {
                while (true) {
                    byte[] snapshot = rx.toByteArray();
                    if (parseScene(snapshot) >= 0) return snapshot;
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) return snapshot;
                    try {
                        lock.wait(left);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return snapshot;
                    }
                }
            }
        }

        void close() {
            closed = true;
            synchronized (lock) {
                lock.notifyAll();
            }
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ---------------------------------------------------------------------
    // 设备发现与工具
    // ---------------------------------------------------------------------

    /** 从已配对设备里找第一台华为耳机；找不到返回 null。 */
    public static BluetoothDevice findHeadset(BluetoothAdapter adapter) {
        if (adapter == null) return null;
        try {
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                String name = device.getName();
                if (name == null) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.contains("freebuds") || lower.contains("freeclip")
                        || lower.contains("huawei") || lower.contains("freearc")
                        || lower.contains("eyewear")) {
                    return device;
                }
            }
        } catch (SecurityException error) {
            Log.w(TAG, "stage=spatial event=bonded_denied");
        }
        return null;
    }

    public static String label(int mode) {
        switch (mode) {
            case MODE_HEAD_TRACKING: return "头部跟踪";
            case MODE_FIXED: return "固定";
            case MODE_OFF: return "关闭";
            default: return "未知";
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        final char[] digits = "0123456789ABCDEF".toCharArray();
        for (byte value : bytes) {
            out.append(digits[(value >>> 4) & 0xF]).append(digits[value & 0xF]);
        }
        return out.toString();
    }

    private static byte[] fromHex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; ++i) {
            out[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private interface SocketFactory {
        BluetoothSocket create() throws Exception;
    }

    private static final class Candidate {
        final String label;
        final SocketFactory factory;

        Candidate(String label, SocketFactory factory) {
            this.label = label;
            this.factory = factory;
        }

        BluetoothSocket create() throws Exception {
            return factory.create();
        }
    }
}
