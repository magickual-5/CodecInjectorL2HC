> **2026-12-20 追记：自动切 AAC 方案已废弃。** 真机反馈「选了头部追踪自动跳 AAC，之后耳机
> 完全无声且选什么都无效」：本 ROM 播放中原地重协商 codec 会冻结 A2DP 写路径，且耳机端独立
> 空间音频在 L2HC 下本来就不生效。现改为 L2HC 不切 codec，由手机端 Dolby 阶段渲染空间音频、
> 耳机 IMU 经 43/89 + PoseLink 提供头姿。详见 `docs/l2hc-phone-side-spatial.md`。

# AAC 自动切换后头部追踪依旧无效：根因与修复（2026-12-20）

## 用户反馈

> 头部追踪在 AAC 下依旧会没有效果，如果你选哪种头部追踪会自动切换到 AAC 下。

上一轮（`7f8f93b`）把「点空间音效 → 自动切 AAC → 立刻写 SPP」当作修复，但真机在 AAC 下
仍没有头随动效果。本轮重新核对协议与 App 生命周期，定位到三个叠加问题并修复。

## 1. 协议认知纠正：`feature 0x0B` 不是空间音频开关

- HuaweiPods / EncoDeck / headup 对 FreeClip 2 的逆向与实机结论一致：
  - `2BB4` feature `0x18`（TLV1=01 01 18，TLV2=02 01 [mode]，0 关 / 1 头部跟踪 / 2 固定）
    才是独立空间音频模式；
  - `2BB4` feature `0x0B` 是 **头动控制**（来电时点头接听、摇头拒接，TLV 02/03/04），
    与空间音频 / 头部跟踪**无关**。
  - 旧版本（`2884f5e` 起）在选头部跟踪时顺手发 `0x0B=1` 只是打开了来电头控，没有任何
    头随动帮助，反而给「回读成功却没效果」的排查添了噪音。
- 现在 `HuaweiSpatial.apply()` **只写 `0x18`**，`0x0B` 常量保留仅作注释/历史说明。
- 非华为手机上耳机端 IMU 渲染由固件自己运行，手机只负责「模式 + 链路」；没有再隐藏的
  「开启 IMU」SPP 命令。

## 2. 为什么「自动切 AAC」后仍然无效

### 2.1 太早写 SPP：A2DP 流重建把模式冲掉了

`setCodecConfigPreference(L2HC→AAC)` 触发 framework 原地 reconfig（suspend=true）。codec
回调刚变成 AAC 时，A2DP 流还在重建/重新起流；耳机固件在起流时刻会重置空间模式。上一轮
在收到 `current_codec=AAC` 的同一秒就发 `0x18`，回读虽然是目标模式，但随后流真正启动时
又被重置 —— 听感自然没有跟随。

**修复**：AAC 确认后再延迟 **1.8 s** 才写 SPP（`SPATIAL_AFTER_AAC_DELAY_MS`）；延迟窗口
内若链路又变回 L2HC，则退回「等待 AAC」，绝不硬写。6 s 仍等不到 AAC 时不再误写 SPP，
直接提示链路未切到 AAC。

### 2.2 `onStop()` 关掉了 SPP 会话

旧 `MainActivity.onStop()` 调 `HuaweiSpatial.drop(headset)`。用户点完头部跟踪、看到「已确认」
后切去音乐 App 播放，Activity 进入后台 → SPP 被关；耳机的空间模式/头姿流绑定在这条控制会话
上，于是刚写入的设置失效。这正是「在 App 里看着成功、实际听歌没效果」的另一半原因。

**修复**：空间音效开启期间 **不再在 `onStop` 断开 SPP**；只有选择「关闭」（或回到前台发现
已关闭）时 `drop`，避免常驻 SPP 干扰 L2HC 码率锁定。

### 2.3 缺回读校对：耳机重置后没人补写

AAC 链路下 SPP 不影响 L2HC 码率，因此可安全做看门狗：App 在前台、链路为 AAC、空间音效
开启时，每 ~4 s 查询一次耳机状态；回读不是目标模式（或查不到状态）就重写 `0x18`。
头部跟踪模式下若 2.5 s 没收到头姿样本，则重新发送 `43/88` 使能。

### 2.4 蓝牙进程的 AAC 切换可能被栈吞掉

`applyCodecRequest("aac")` 现在使用候选声明的采样率（优先 48 kHz），并在 2.5 s 后复核一次
当前 codec，若仍是旧 codec 且用户未改选（`codecRequestSeq` 未变）则再发一次偏好。

## 3. 新增：耳机头姿实时读数（证明 IMU 是否在跑）

在同一 SPP 会话里新增 43/88 + 43/89（headup 对 FreeClip 2 实测的 MBB 协议）：

- `43/88` 开/关头姿流：`5A 00 06 00 2B 58 01 01 [01/00] <crc16>`；
- `43/89` 异步推送约 52 Hz：TLV1 = `01 04` + u32 LE 序号，TLV2 = `02 10` + 4×f32 LE
  四元数 `(w,x,y,z)`；
- 欧拉角与 `headup/quat.rs` 一致：`yaw = atan2(2(wz+xy), 1-2(y²+z²))`（正=左转），
  `pitch = asin(2(wy-zx))`（正=低头，喂给 AOSP `NativeBridge` 时取负）；
- 头部跟踪模式确认后自动发送 `43/88 on`；固定/关闭发 `43/88 off`。

App 空间音效卡新增一行「耳机头动读数」：

- 转头时 `yaw / pitch` 变化 → 耳机 IMU 与头姿流正常，若听感仍不跟随则是耳机端渲染问题；
- 「等待耳机接受头姿流请求…」→ 43/88 已发但无 ACK；
- 「耳机拒绝（TWS 左右耳链路断开）」/「耳机拒绝（本机不是当前播放设备，先在手机上播放音频）」
  → 对应 headup 实测的 43/88 拒绝码 1 / 2；
- 「尚未收到耳机头动数据」→ 耳机侧条件不满足（单耳、走动暂停、刚断连等）。

## 4. 改动文件

| 文件 | 改动 |
|---|---|
| `app/.../spatial/HuaweiSpatial.java` | 删除 `0x0B` 发送；新增 MBB 帧构造、`43/88` 开关、`43/89` 解析与 yaw/pitch 计算；会话读线程持续重组 MBB 帧并维护 volatile 头姿状态；`apply()` 确认后按模式开头/关头姿流 |
| `app/.../MainActivity.java` | AAC 确认后延迟 1.8 s 再写 SPP；超时未切 AAC 不再误写；AAC 看门狗每 ~4 s 回读并在不一致时重写；`onStop` 不再 drop SPP；新增头动读数显示；写入期间切换选择会按新选择重来 |
| `app/src/main/res/layout/activity_main.xml`、`values*/strings.xml` | 新增 `head_motion` 行与更新空间音效提示 |
| `codec-l2hc/.../L2hcFeature.java` | AAC 候选采样率选择 + 2.5 s 后复核重试（带请求序号防抢写） |
| `app/src/test/.../HuaweiSpatialTest.java` | 移除 0x0B 测试；新增 43/88 帧形状/CRC、43/89 抓包样本解析、CRC 拒绝、四元数→角度约定测试 |

## 5. 真机验收

1. 播放音乐，App 点「头部跟踪」：日志应依次出现
   `stage=l2hc_codec switch target=AAC` → 状态回传 `AAC` → 约 1.8 s 后
   `stage=spatial event=write mode=1` → `event=pose_stream on=true` →
   `stage=spatial event=pose_stream ...`（或 43/88 ACK）。
2. App 空间卡显示「耳机已确认：头部跟踪」，「耳机头动读数」出现 `yaw … / pitch …`；
   左右转头时 yaw 变化、点头时 pitch 变化。
3. 切到音乐 App 播放 1 分钟以上：头随动应保持；回到 App 后看门狗日志若出现再次写入说明耳机
   曾经重置过模式。
4. 点「关闭」：写入 `mode=0`、断开 SPP、`stage=l2hc_codec switch target=L2HC hz=...` 恢复 L2HC；
   640/960 档位不受影响。
5. 若读数随头动变化但**听感仍不跟随**：耳机 IMU 与模式都正常，问题在耳机固件在非华为手机
   （或当前固件/固件设置）下未对 AAC 流启用耳机端空间渲染，需要抓 `btsnoop` 或换测「固定」
   模式是否有声场变化再判断。
