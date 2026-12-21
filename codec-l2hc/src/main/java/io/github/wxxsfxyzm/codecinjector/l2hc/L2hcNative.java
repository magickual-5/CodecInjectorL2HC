// 作者：LostMyMind
package io.github.wxxsfxyzm.codecinjector.l2hc;

/** L2HC codec 插件的 native 控制接口（在模块的 native library 里）。 */
final class L2hcNative {
    private L2hcNative() {
    }

    /**
     * 码率档位：0 自适应（沿协商到的掩码阶梯从最高档往下走），
     * 1/2/3/4 固定为阶梯的第 1/2/3/4 档。
     * 阶梯来自耳机通告的码率掩码（常见的是 320/192/144 kbps）。
     */
    static native void nativeSetQualityMode(int mode);

    /**
     * 独立 App 直接按 kbps 指定固定码率（0=自适应）。独立于显示档位表：
     * 显示表只在起流时构建，按 mode 索引映射会在表为空/未刷新时把 640/960
     * 误落到 0（自适应=320）。这条路径是显式目标码率，选多少就是多少，
     * 起流（init）与热切换都优先使用，跨重连与蓝牙进程重启保持。
     */
    static native void nativeSetTargetKbps(int kbps);

    /** 当前显式目标码率（kbps，0=未指定，走自适应/档位表）。 */
    static native int nativeTargetKbps();

    /** 启用让耳机通告 L2HC 的 Echo1 audio-SDP 握手。 */
    static native void nativeSetEchoEnabled(boolean enabled);

    /**
     * 华为原版空间音效：0=不介入（默认，走系统原有 Dolby），
     * 1=透传（关闭本模块 Dolby，码流原样交给耳机端渲染），
     * 2=透传 + 每次起流重发 persist...spatial.frame 配置的 Hiecho 命令帧。
     * 界面开关只用 0/1；2 需手动 setprop frame，供抓包后进阶使用。
     */
    static native void nativeSetSpatialMode(int mode);

    /**
     * 采样率偏好（Hz）：框架无显式请求速率时使用。0=未设置（首次连接按耳机声明
     * 最高档初始化）；44100/48000/88200/96000=用户设定，跨重连一直沿用。
     * 框架每连接的请求（开发者选项「蓝牙音频采样率」）写进 codec 对象，且始终
     * 优先于本值。仿照原作者的 SSC nativeSetUhq。
     */
    static native void nativeSetRateHz(int rateHz);

    /**
     * 最近一次协商读到的栈显式速率请求（kUser+8 原值）：
     * 0=无请求、2=显式 48k、8=显式 96k、10=48|96 掩码。
     * 只有显式 2/8 才代表用户在开发者选项下拉里选过采样率。
     */
    static native int nativeLastRateRequest();

    /** 协商出的码率阶梯（kbps，从高到低）；还没起流时返回空数组。 */
    static native int[] nativeBitrateLadder();

    /**
     * 开发者档位显示表，扁平 [role, kbps, role, kbps, ...]。
     * role: 0=自适应起点 1=偏重连接质量 2=兼顾 3=偏重音频质量 4=超频档位。
     * 由耳机声明档位 + 未声明的 320/640/960（超频）去重后升序生成。
     */
    static native int[] nativeDisplayEntries();

    /** 当前自适应实际码率（kbps），0 表示还没有起流。 */
    static native int nativeActiveBitrateKbps();

    /**
     * 编码器 so 最近一次 GetParam 读回的码率（kbps，0=无读回）。
     * 与 nativeActiveBitrateKbps 一起显示：若请求 960 但这里仍是 320，
     * 说明 so 内部没接受高码率，需要换 so 或改参数；
     * 若这里也是新值，说明 so 已按请求工作（华为 so 常回报量化值）。
     */
    static native int nativeReadbackBitrateKbps();

    /**
     * 距最近一帧实际输出的毫秒数；从未出帧返回一个很大的值。
     * 采样率切换后用它判断 reconfig 是否让音频恢复：帧持续输出则不必物理重连。
     */
    static native int nativeMsSinceLastFrame();

    /** 最近一帧的压缩长度（字节）。640 档约 800 B、960 档约 1200 B。 */
    static native int nativeLastFrameBytes();

    /**
     * 最近一帧交给栈的媒体包数。1 = 一帧一包（由栈做 RTP 兼容分片，正确）；
     * 大于 1 = 封包被自己切片，帧边界语义已坏，高码率会断续/无声。
     */
    static native int nativeLastPacketCount();

    /**
     * 最近一帧按 stream_mtu 切出的 AVDTP 分片数（320 档 1、640/960 低 MTU 时 2）。
     * 每片开头已由 native 预置 L2HC payload 头（首片 0x01、续片 0x00），由栈负责
     * RTP 兼容分片（共享 timestamp、仅末片置 marker）。
     */
    static native int nativeLastFragmentCount();

    /**
     * A2DP 成功发包（AVDT_WriteReqOpt 返回 0）累计次数，任意 codec 通用。
     * 与 {@link #nativeMsSinceLastWrite()} 一起判断 codec 切换后写路径是否真的恢复。
     */
    static native long nativeWriteReqCount();

    /**
     * 距最近一次成功 A2DP 发包的毫秒数；从未发包返回 0x7fffffff。
     * 切换后该值持续很小才说明流活着（不依赖 A2dpService.isA2dpPlaying）。
     */
    static native int nativeMsSinceLastWrite();

    /**
     * L2HC 是否参与当前 codec 选择（默认 true）。请求切 AAC 时置 false，避免
     * 槽位优先级 1200000 压过框架写偏好的 AAC(HIGHEST 1000000) 而永远选回 L2HC。
     * 只跳过配置选择，本地 SEP 能力仍保留；切回 L2HC 前置回 true。
     */
    static native void nativeSetL2hcSelectable(boolean allowed);

    /** aidl bypass 状态：1=符号安装 2=BL 解码安装 -1=禁用 -2=不可用 -3=hook 失败。 */
    static native int nativeAidlBypassState();

    /** aidl bypass hook 被调用总次数（0 表示目标函数从未被调用/未命中）。 */
    static native long nativeAidlHookCalls();
}
