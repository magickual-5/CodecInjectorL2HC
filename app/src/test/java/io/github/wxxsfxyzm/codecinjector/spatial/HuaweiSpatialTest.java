// 作者：WorkBuddy
package io.github.wxxsfxyzm.codecinjector.spatial;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * 华为空间音频 SPP 帧的字节级回归测试。
 *
 * <p>三态向量与 HuaweiPods 开源实现中的抓包常量逐字节一致；
 * 状态回报向量来自其 SPATIAL_AUDIO_RESPONSE_PREFIX + mode 布局。
 */
public class HuaweiSpatialTest {
    private static String hex(byte[] bytes) {
        return HuaweiSpatial.hex(bytes);
    }

    private static byte[] fromHex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; ++i) {
            out[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    @Test public void crcMatchesCommunityQueryFrame() {
        // 5A000A002BB4010118020003009B3F 的 CRC 是 0x9B3F。
        byte[] query = fromHex("5A000A002BB4010118020003009B3F");
        assertEquals(0x9B3F, HuaweiSpatial.crc16Xmodem(query, query.length - 2));
    }

    @Test public void queryFrameIsAuthoritativeCapture() {
        assertEquals("5A000A002BB4010118020003009B3F",
                hex(HuaweiSpatial.buildQueryFrame()));
    }

    @Test public void setFrameOff() {
        assertEquals("5A0009002BB401011802010060ED", hex(HuaweiSpatial.buildSetFrame(0)));
    }

    @Test public void setFrameHeadTracking() {
        assertEquals("5A0009002BB401011802010170CC", hex(HuaweiSpatial.buildSetFrame(1)));
    }

    @Test public void setFrameFixed() {
        assertEquals("5A0009002BB401011802010240AF", hex(HuaweiSpatial.buildSetFrame(2)));
    }

    @Test public void poseStreamSwitchFrameIsWellFormed() {
        // 43/88：5A len(0006) 00 2B 58 01 01 [on/off] CRC
        byte[] on = HuaweiSpatial.buildStreamSwitchFrame(true);
        assertEquals(11, on.length);
        assertEquals(0x5A, on[0] & 0xFF);
        assertEquals(6, ((on[1] & 0xFF) << 8) | (on[2] & 0xFF));
        assertEquals(0x2B, on[4] & 0xFF);
        assertEquals(0x58, on[5] & 0xFF);
        assertEquals(0x01, on[6] & 0xFF);
        assertEquals(0x01, on[7] & 0xFF);
        assertEquals(0x01, on[8] & 0xFF);
        int crc = HuaweiSpatial.crc16Xmodem(on, 0, 9);
        assertEquals((crc >>> 8) & 0xFF, on[9] & 0xFF);
        assertEquals(crc & 0xFF, on[10] & 0xFF);
        byte[] off = HuaweiSpatial.buildStreamSwitchFrame(false);
        assertEquals(0, off[8] & 0xFF);
        int crcOff = HuaweiSpatial.crc16Xmodem(off, 0, 9);
        assertEquals((crcOff >>> 8) & 0xFF, off[9] & 0xFF);
        assertEquals(crcOff & 0xFF, off[10] & 0xFF);
    }

    private static byte[] poseFrame(int seq, float w, float x, float y, float z) {
        byte[] f = new byte[32];
        f[0] = 0x5A;
        f[1] = 0;
        f[2] = 27;  // len = 3 + (2+4) + (2+16)
        f[3] = 0;
        f[4] = 0x2B;
        f[5] = 0x59;
        f[6] = 1;
        f[7] = 4;
        f[8] = (byte) seq;
        f[9] = (byte) (seq >> 8);
        f[10] = (byte) (seq >> 16);
        f[11] = (byte) (seq >> 24);
        f[12] = 2;
        f[13] = 16;
        float[] q = {w, x, y, z};
        int p = 14;
        for (float v : q) {
            int bits = Float.floatToIntBits(v);
            f[p++] = (byte) bits;
            f[p++] = (byte) (bits >> 8);
            f[p++] = (byte) (bits >> 16);
            f[p++] = (byte) (bits >> 24);
        }
        int crc = HuaweiSpatial.crc16Xmodem(f, 0, 30);
        f[30] = (byte) (crc >>> 8);
        f[31] = (byte) crc;
        return f;
    }

    @Test public void parsesPoseFrameFromCapture() {
        // headup 对 FreeClip 2 实测的 43/89 样本：seq=11，四元数 f2ff7f3f 6afcefb9 7b6eedb8 85909dba。
        byte[] f = poseFrame(11, 0, 0, 0, 0);
        byte[] quat = fromHex("f2ff7f3f6afcefb97b6eedb885909dba");
        System.arraycopy(quat, 0, f, 14, 16);
        int crc = HuaweiSpatial.crc16Xmodem(f, 0, 30);
        f[30] = (byte) (crc >>> 8);
        f[31] = (byte) crc;
        HuaweiSpatial.Pose p = HuaweiSpatial.parsePoseFrame(f, 0);
        assertEquals(11, p.seq);
        assertEquals(1.0f, p.w, 1e-3f);
        assertEquals(0.0, p.yaw(), 0.5);
        assertEquals(0.0, p.pitch(), 0.5);
    }

    @Test public void poseFrameRejectsBadCrcAndOtherServices() {
        byte[] f = poseFrame(7, 1f, 0f, 0f, 0f);
        assertEquals(7, HuaweiSpatial.parsePoseFrame(f, 0).seq);
        f[31] ^= 0x01;
        assertNull(HuaweiSpatial.parsePoseFrame(f, 0));
        // 同长度的 2B B4 状态帧不能被当成 43/89。
        byte[] state = fromHex("5A000A002BB401011802010100000000");
        assertNull(HuaweiSpatial.parsePoseFrame(state, 0));
    }

    @Test public void quaternionToAnglesFollowHeadupConvention() {
        double c15 = Math.cos(Math.toRadians(15));
        double s15 = Math.sin(Math.toRadians(15));
        // 绕 z 轴 +30°：yaw = +30°（左转为正）
        assertEquals(30.0, HuaweiSpatial.yawDeg(c15, 0, 0, s15), 1e-6);
        assertEquals(0.0, HuaweiSpatial.pitchDeg(c15, 0, 0, s15), 1e-6);
        // 绕 z 轴 -30°
        assertEquals(-30.0, HuaweiSpatial.yawDeg(c15, 0, 0, -s15), 1e-6);
        double c10 = Math.cos(Math.toRadians(10));
        double s10 = Math.sin(Math.toRadians(10));
        // 绕 y 轴 +20°：pitch = +20°（低头为正）
        assertEquals(20.0, HuaweiSpatial.pitchDeg(c10, 0, s10, 0), 1e-6);
        assertEquals(0.0, HuaweiSpatial.yawDeg(c10, 0, s10, 0), 1e-6);
        assertEquals(0.0, HuaweiSpatial.yawDeg(1, 0, 0, 0), 1e-9);
    }

    @Test public void setFrameShape() {
        byte[] frame = HuaweiSpatial.buildSetFrame(1);
        assertEquals(14, frame.length);
        assertEquals(0x5A, frame[0] & 0xFF);
        assertEquals(0, frame[1] & 0xFF);
        assertEquals(9, frame[2] & 0xFF);
        assertEquals(0, frame[3] & 0xFF);
        assertEquals(0x2B, frame[4] & 0xFF);
        assertEquals(0xB4, frame[5] & 0xFF);
        assertEquals(0x18, frame[8] & 0xFF);
        assertEquals(0x02, frame[9] & 0xFF);
        assertEquals(1, frame[11] & 0xFF);
        int crc = HuaweiSpatial.crc16Xmodem(frame, 12);
        assertEquals((crc >>> 8) & 0xFF, frame[12] & 0xFF);
        assertEquals(crc & 0xFF, frame[13] & 0xFF);
    }

    @Test public void parsesStateReadback() {
        // 状态回报布局：5A 00 0A 00 2B B4 01 01 18 02 01 [mode] ... [crc]
        for (int mode = 0; mode <= 2; ++mode) {
            byte[] frame = new byte[] {
                    0x5A, 0x00, 0x0A, 0x00, 0x2B, (byte) 0xB4,
                    0x01, 0x01, 0x18, 0x02, 0x01, (byte) mode,
                    0x00, 0x00, 0x00, 0x00};
            assertEquals("mode=" + mode, mode, HuaweiSpatial.parseState(frame));
        }
    }

    @Test public void parsesLastStateInConcatenatedStream() {
        byte[] stream = fromHex("5A000A002BB401011802010000000000"
                + "5A000A002BB401011802010200000000");
        assertEquals(HuaweiSpatial.MODE_FIXED, HuaweiSpatial.parseState(stream));
    }

    @Test public void unknownStateWhenNoReadback() {
        assertEquals(HuaweiSpatial.MODE_UNKNOWN,
                HuaweiSpatial.parseState(fromHex("5A00060001080000000000")));
        assertEquals(HuaweiSpatial.MODE_UNKNOWN, HuaweiSpatial.parseState(null));
    }

    @Test public void sceneFramesMatchHuaweiPodsVectors() {
        // 2BB4 18 03 01 [scene] crc
        assertEquals("5A0009002BB401011803010057DD",
                hex(HuaweiSpatial.buildSceneFrame(HuaweiSpatial.SCENE_DEFAULT)));
        assertEquals("5A0009002BB401011803010147FC",
                hex(HuaweiSpatial.buildSceneFrame(HuaweiSpatial.SCENE_THEATER)));
        assertEquals("5A0009002BB4010118030102779F",
                hex(HuaweiSpatial.buildSceneFrame(HuaweiSpatial.SCENE_CINEMA)));
        assertEquals("5A0009002BB401011803010367BE",
                hex(HuaweiSpatial.buildSceneFrame(HuaweiSpatial.SCENE_CONCERT)));
    }

    @Test public void parsesSceneReadback() {
        for (int scene = 0; scene <= 3; ++scene) {
            byte[] frame = new byte[] {
                    0x5A, 0x00, 0x0A, 0x00, 0x2B, (byte) 0xB4,
                    0x01, 0x01, 0x18, 0x03, 0x01, (byte) scene,
                    0x00, 0x00, 0x00, 0x00};
            assertEquals("scene=" + scene, scene, HuaweiSpatial.parseScene(frame));
        }
        // 模式状态帧不能被误解析成场景，反之亦然。
        byte[] modeOnly = new byte[] {
                0x5A, 0x00, 0x0A, 0x00, 0x2B, (byte) 0xB4,
                0x01, 0x01, 0x18, 0x02, 0x01, 0x01, 0, 0, 0, 0};
        assertEquals(-1, HuaweiSpatial.parseScene(modeOnly));
        assertEquals(HuaweiSpatial.MODE_HEAD_TRACKING, HuaweiSpatial.parseState(modeOnly));
        assertEquals(-1, HuaweiSpatial.parseScene(null));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsOutOfRange() {
        HuaweiSpatial.buildSetFrame(3);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsOutOfRangeScene() {
        HuaweiSpatial.buildSceneFrame(4);
   }
}
