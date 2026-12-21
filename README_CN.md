# Simple FreeClip2 L2HC（原 CodecInjector）

[中文](README_CN.md) | [English](README.md)

一个面向运行 HyperOS 4 的小米手机的 LSPosed 模块，把厂商蓝牙编解码器作为软件编码器注入系统蓝牙协议栈，空间音频由手机自带的 Dolby Spatializer 渲染，头部追踪由耳机驱动：

| 耳机 | 编解码器 | 空间音频 | 头部追踪 |
|---|---|---|---|
| 三星 Galaxy Buds | SSC 48 kHz、SSC UHQ 96 kHz | Dolby Spatializer | 转头与点头，来自 Galaxy Buds 管理器自身的会话 |
| Apple AirPods | AAC-ELD 48 kHz | Dolby Spatializer | 转头与点头，走 HyperOS 自带的 AirPods 通道 |
| 华为 FreeClip 2 | L2HC 2.0 48/96 kHz、最高 960 kbps（高于耳机声明的 320 kbps） | Dolby Spatializer | — |

已在 Galaxy Buds4 Pro、AirPods Pro 3 和华为 FreeClip 2 上测试。

## 功能特性

### 三星无缝编解码器 SSC（Galaxy Buds）

- **SSC 48 kHz 与 SSC UHQ 96 kHz。** 注册为厂商编解码器索引 18、编解码器 ID `0x00000001030075ff`，按照三星协议栈的方式协商并在 CPU 上编码。码率自适应发送队列，也可在开发者选项中固定。
- **开源 SSC 编码器。** SSC 即 CELT（Opus 的音乐编码器）加了几处改动：自有的一套 22 频段模式、24 位范围编码器、去掉后滤波抽头集、逐帧的 TF 与分配规则，以及 4 字节帧头。模块用自己在 libopus 上的实现来编码（`third_party/opus`、`codec-ssc/src/main/cpp/open`），不包含任何三星代码。已在 Galaxy Buds4 Pro 上逐档验证（UHQ 584/291/152 kbps，48 kHz 192/128/88 kbps）。
- **与 Galaxy Buds 管理器联动。** 它的 360 音频、头部追踪和 UHQ（"高音质"）开关驱动本实现；UHQ 按设备保存。

### Apple AAC-ELD（AirPods）

- **AAC-ELD。** 苹果的 AAC-ELD（厂商 `0x004c`、编解码器 `0x8001`）注册为厂商编解码器索引 17、编解码器 ID `0x0000008001004cff`，采用苹果音源所发送的配置（48 kHz 立体声、480 采样帧、265 kbps CBR、苹果的 AU 封装）。编码使用蓝牙协议栈自带的 FDK AAC 编码器。
- **HyperOS 的 AirPods 页面。** 系统空间音频开关被替换为本模块的下拉项（关闭、固定、头部追踪；按设备生效），并移除 AAC 开关（在 AAC-ELD 激活时切换它会让音频流静音）。

### 华为 L2HC 2.0（FreeClip 2）

- **L2HC 2.0 48 kHz 与 96 kHz。** 注册为厂商编解码器索引 16、编解码器 ID `0x0000004c37027dff`（vendor `0x027d`、codec `0x4c37`），24-bit，按华为协议栈的方式协商。采样率跟随系统开发者选项的「蓝牙音频采样率」下拉并跨连接保存；切换后自动重协商、重建会话，无需重连。
- **栈原生编码路径。** 复用蓝牙协议栈自带的华为 `libl2hcV2.so` 编码器（随 APK 打包），经栈自身的 enqueue 路径发包，不做 offload，也不另开直连通道。L2HC 的 PCM 只有在「空间音效」开启（mode 1/2）时才经过本模块的 Dolby 阶段（手机端渲染 + 耳机 IMU 头姿），关闭时该阶段不启动、零开销。
- **码率档位。** 开发者选项里新增「L2HC 播放质量」，文案与 LDAC 一致：

| 档位 | 码率 | 相对耳机声明的能力 |
|---|---|---|
| 尽可能提供更佳音质（自适应比特率） | 960 → 640 → 320 → 192 kbps | 从最高档起步，遇 ACL 拥塞自动降档，长时间无失败后恢复 |
| 偏重音频质量（960kbps） | 960 kbps | L2HC 标准档，高于耳机声明的 320 kbps |
| 偏重音频质量（640kbps） | 640 kbps | L2HC 标准档，高于耳机声明的 320 kbps |
| 兼顾音频和连接质量（320kbps） | 320 kbps | 声明范围内的最高档 |
| 偏重连接质量（192kbps） | 192 kbps | 声明范围内 |

- **能力上限与高于耳机声明的档位。** L2HC 2.0 本身定义了 8 档码率阶梯（960/640/528/320/256/192/144/96 kbps），640 与 960 都是其中的标准档位，并非对 L2HC 编解码器超频。FreeClip 2 的 CIE 仅声明 320/192/144 kbps（掩码 `0x0160`）与 24-bit 位深，从未声明 640 或 960，因此选择这两档是让**耳机**跑在自身声明的能力之上；实测可稳定运行，但不保证在其他耳机上同样可用。早期实现约 32 帧后 ABORT，是因 CIE 通告了耳机从未声明的采样率/码率组合（`0x0F70`），并非码率本身；96 kHz 与 960 kbps 现已验证稳定。此外据相关测评，FreeClip 2 在鸿蒙 NEXT 上还可达到 1500 kbps 的更高码率，但那一档需要耳机侧能力协商、厂商 property、UHD 配置与控制器固件支持，本机无法仅靠主机端实现。追求稳妥可选 320 kbps 或自适应档。
- **24-bit / 96 kHz 高码率稳定性加固（按真机反馈最终形态）。** 编码帧缓冲从 1400 B 扩到 2048 B；**一个编码帧只交一个 AVDTP 媒体包**，超过 peer MTU 时由栈（`bta_av_data_path`）做 RTP 兼容分片——项目自己切片会让对方把续片当成独立帧，正是 640 断续、960 无声的根因；瞬时 enqueue 失败只跳过该帧、不再把整条流永久静音；只有整帧成功才推进 RTP 时间戳。此前按真机反馈已回退的两个"加固"：分片重发（放大 ACL 拥塞）和高档位自动降档（960 掉 320）；vendor 配置读回改为仅诊断（华为 so 回报量化值，严格比对会把码率锁死 320）。这些改动都只作用于 L2HC，不影响 SSC/AAC-ELD。详见 `docs/packet-fragmentation-and-spatial-reassert-fix.md`。
- **高码率断续的驱动层流量控制。** 三档都能出帧之后，640 仍断续、960 几乎不可听，根因在蓝牙栈的发送队列：`btif_a2dp_source_enqueue_callback` 发现 `tx_audio_queue` 超过 28 帧会把整队 28 帧（约 300 ms）全部清空，而 640/960 帧大（813/1213 B，960 还要拆 2 片），空口重传或 2.4G 共存时消费端落后就会涨满。驱动层现在按栈每 tick 传入的队列长度做水位护栏：队列 ≥24 帧主动丢当前帧（`Packetizer::skip` 推进 RTP 时间戳，让耳机做 10 ms 丢帧隐藏，栈永远到不了 28）；**不再限制补帧**——这台 ROM 的音频 tick 实测约 92 次/秒，必须靠每次最多补 2 帧（`kMaxDuePerTick=2`）才能维持 100 帧/秒的 RTP 时钟，曾经加过的「队列 ≥6 只发 1 帧」软限流会让生产速率掉到 ~92 帧/秒、耳机缓冲每秒净流失约 80 ms，正是 640 档余下周期性断续的根因，已删除；`pacing_clock` 按「发出 + 主动丢弃」的 slot 数推进。遥测 `l2hc_transport` 的 `a`=每 ~10 秒窗口实际发出帧数（健康 ≈1024）、`b`=窗口内主动丢帧数（健康 0），`l2hc_queue_peak` 为队列峰值与累计丢帧；另有 `l2hc_encode_time`、`l2hc_peer_link`。详见 `docs/high-bitrate-driver-flow-control.md`。
- **分片续片头 + pacing 平滑（2026-12-20，修复 960 右耳电流声并继续优化 640）。** 栈（`bta_av_data_path`）按 `stream_mtu`（= `peer_mtu - 12`，常见 660）把超长媒体包切成多个 RTP 兼容分片时只切字节、不会给续片补 L2HC payload 头。960 帧 1200 B 被切 2 片（660+541），第二片开头缺少 `0x00` 续片头，帧尾（右声道/高频残差）整体错位 → 真机表现为「左耳正常、右耳电流声」；640 帧 800 B 在 `stream_mtu=660` 时同样被切 2 片，是尾部 141 B 错位造成发毛/断续的来源。现在 `Packetizer::emit()` 在交给栈前就按 `stream_mtu` 预置每片头（`[0x01][帧前 mtu-1 B][0x00][后续…]`），仍是一帧只入队一个 `BT_HDR`，栈切出的每片都恰好以正确头开头；`stream_mtu ≥ 814` 时 640 为单片不受影响。同时 pacing 的 `due` 取整改为四舍五入（`kPacingRoundNearest`），19 ms tick 空档立即补 2 帧，消除周期性 19 ms 帧间隔。新增 `l2hc_frame_frags` 遥测与界面「帧形状 · 栈分 N 片」显示。详见 `docs/l2hc-fragment-header-and-pacing-fix.md`。

### 空间音效与头部追踪（华为原版 + L2HC 回退，2026-12-21 最终方案）

**默认使用华为原版「独立空间音频」：耳机端渲染 + 耳机 IMU 头部跟踪，只在 AAC 链路上生效。**
开启头部跟踪 / 固定模式时，App 请求蓝牙进程把链路切到 AAC（`setCodecConfigPreference`），
然后通过 SPP 写 `0x18=1/2` 与场景帧 `0x18/0x03`；L2HC 下固件不支持耳机端空间渲染，此时
空间音效自动由**手机端** Dolby 阶段承接（`L2HC 编码前` 与 SSC/AAC-ELD 共用 `port::spatial()`）：

- **渲染**：L2HC 下由手机端 Dolby Spatializer 渲染，PCM 解成 Q8.23、渲染后再压回 24-bit 交给
  vendor 编码器；仅在空间模式 1/2 时随 L2HC 会话启动，关闭时零额外开销。头姿由 App 从
  耳机 `43/88`+`43/89` 读取后经 `PoseLink` 送进蓝牙进程驱动 Dolby 阶段。
- **模式**：`关闭 / 头部跟踪 / 固定`，另可选场景音效（默认 / 有声剧场 / 电影院 / 音乐厅）。
  `关闭` 写耳机 `0x18=0` 并释放 SPP；`固定` 耳机端固定声场 / L2HC 下手机端姿态归零；
  `头部跟踪` 维持头姿流。
- **链路切换自动恢复**：codec 切换（L2HC ↔ AAC）走原地重协商，native 层 `is_aidl_enabled()`
  调用点 hook 把 MIUI 私有「Reconfig done - Ignore calling startSession()」旁路推回 AOSP
  会话重建路径，**不再需要手动点「重连音频链路」**。切换后 1.5 s 用真实 AVDT 成功写时间
  复核（`nativeWriteReqCount` / `nativeMsSinceLastWrite`，不依赖会误报的 `isA2dpPlaying`），
  失败才自动物理重连并在新连接上重新下发偏好（最多 1 轮兜底）。状态卡的
  「重连音频链路（无声时恢复）」按钮仅作为偶发异常时的兜底。
- 协议层仍保留此前的纠正：`2BB4 feature 0x0B` 是来电头动控制（点头接听/摇头拒接），与空间
  音频无关，不再发送。详见 `docs/huawei-native-spatial.md` 与 `docs/codec-switch-auto-recover.md`。

#### LSPosed 模块与 App 的关系（不打开 App 是否有作用）

本模块是 **LSPosed 静态作用域模块**（作用域含 `com.android.bluetooth`、`com.android.settings`、
`com.xiaomi.bluetooth` 等），代码运行在蓝牙进程内，**不需要打开 App 才生效**：

- **不打开 App 也生效的部分**：码率喜好（`target_kbps` / `quality_mode`）、采样率偏好
  （`rate_hz`）、空间模式（`spatial_mode`）都持久化在蓝牙进程的 device-protected 存储里；
  每次蓝牙进程启动 / 重新加载模块时自动恢复并作用于编码器与 A2DP 会话。也就是说，耳机
  连上后 L2HC / 采样率 / 码率设置、`aidl_bypass` 自愈 hook 都在工作。
- **需要 App（或系统设置）触发一次的部分**：华为耳机 SPP 写入（`0x18`、场景、`43/88` 头姿
  使能）、L2HC ↔ AAC 码链切换、以及基于耳机 IMU 的头姿读取，都是由 App 页面操作后发广播
  给蓝牙进程执行的。App 不需要常驻后台；操作完成后即可划掉。若从不打开 App，系统仍按上次
  保存的模式与码率播放，但**不会**自动替你去切 AAC 或在耳机上开启空间音效。详见
  `docs/lsp-module-behavior.md`。

#### 独立 App（推荐，无需进开发者选项）

安装后桌面会出现 **Simple FreeClip2 L2HC** 图标，一个页面即可完成全部切换：

- **码率**：`自适应 / 320 / 640 / 960 kbps`，经广播交给蓝牙进程作用于 L2HC 编码器；
  状态卡同时显示「请求码率」「编码器实际码率」「Codec 内部码率」和「推流状态」——
  **单看码率数字仍无法判断是否真的在出帧**，所以 App 每秒从蓝牙进程拉取一次
  「距上一帧的毫秒数」：显示「正在推流 · N ms 前出帧」才说明编码器正以该码率输出；
  若显示「尚未出帧 / 已停止推流」说明没有音频流（未播放或未连接）。
  「未同步」则表示广播没送到蓝牙进程，请确认 LSPosed 模块已启用且作用域包含蓝牙。
  固定档位（含 640/960）**不再自动降档**：选什么就跑什么。此前有两个 bug 会让
  「实际码率」始终锁在 320：① native 的 vendor 读回校验要求 GetParam 五字段与写入值
  全等才认为配置成功，而华为 so 读回的是内部量化值（请求 960 读到 720/640），
  导致 `active_bitrate` 永远停初值 320——已改为读回仅诊断、set_param 成功即生效，
  并把读回值显示为「Codec 内部码率」；② App 每秒轮询会用蓝牙进程旧档位覆盖用户
  刚点的选择——已改为用户点选后不再被覆盖。详见 `docs/bitrate-locked-320-fix.md`。
  状态卡另有「帧形状」一行，显示最近一帧的压缩长度与交给栈的媒体包数：
  **640 档约 800 B、960 档约 1200 B，包数应恒为 1**；若显示多包，说明封包又被切片了。
  这两项与 `b949e8a` 的整体优化配套，详见 `docs/packet-fragmentation-and-spatial-reassert-fix.md`。
- **链路格式（等同开发者选项）**：`采样率 44.1 / 48.0 / 88.2 / 96.0 kHz`、`位深 24-bit`
  （L2HC 固定 24-bit，即开发者选项的 24bit 项）。编解码器可在 `L2HC / AAC` 之间切换
  （空间音效开启时自动切到 AAC 启用华为原版耳机端渲染），原地重协商由 native 的
  `is_aidl_enabled()` hook 自愈，1.5 s 内自动复核；若仍失败则自动物理重连后重新下发偏好，
  **无需手动点重连**。状态行实时显示「当前链路：编解码器 · 采样率 · 位深」。
  640 档流控见 `docs/high-bitrate-driver-flow-control.md`。
- **空间音效（华为原版 + 手机端回退）**：`关闭 / 头部跟踪 / 固定`，另有场景音效
  （默认 / 有声剧场 / 电影院 / 音乐厅）。AAC 链路由耳机端固件渲染 + 耳机 IMU 头部跟踪
  （App 写 `0x18` 三态与场景帧并回读确认）；L2HC 下自动回退手机端 Dolby 阶段，头姿经
  `PoseLink` 实时写入。转向时空间卡里的 yaw/pitch 实时变化证明链路正常。
- **无声恢复**：状态卡「重连音频链路（无声时恢复）」按钮，触发蓝牙进程物理断开并自动
  回连 A2DP（带最多 4 次回连重试），**仅用于偶发异常兜底**；正常切换 codec 会自动完成，
  不再要求每次切换后手动点击。详见 `docs/huawei-native-spatial.md` 与
  `docs/codec-switch-auto-recover.md`。

需要授予「蓝牙连接」权限并保持 LSPosed 模块启用。选择会写入本地偏好，重开即恢复。三态帧
（关 `5A0009002BB401011802010060ED` / 头部跟踪 `...0170CC` / 固定 `...0240AF`）已与
HuaweiPods 开源实现的抓包向量逐字节核对，`app/src/test/` 里有帧构造与回读解析的字节级回归测试。

**兼容性边界（实测前请先看）**：只有支持「独立空间音频」的机型（FreeClip 2 / FreeBuds 7i /
FreeBuds Pro 5 等）在非华为手机上靠耳机端渲染才可能听到头随动效果；FreeBuds Pro 2/3、
FreeBuds 6 这类「高清空间音频」机型需要华为手机侧渲染，即使写入回读成功也不会有头随动听感。
另外头部跟踪在连续步行/跑步超过 10 秒后会被耳机暂时关闭，静止 6 秒后自动恢复。

#### 开发者选项（保留）

两处设置保持同步。开发者选项里仍保留「播放质量」和「华为原版空间音效」下拉；native 侧 `persist.codecinjector.l2hc.spatial.mode` 属性仍可用：

```sh
adb shell setprop persist.codecinjector.l2hc.spatial.mode 1   # 强制关闭模块 Dolby、原样透传
```

注意：使用耳机端空间音效时**不要**同时启用 `spatializer-zn` + HyperOS 的 Dolby 音效，否则手机端和耳机端会各渲染一次（双重处理）。这是两种互斥的空间音效方案，不是叠加关系。真机支持情况请以你的耳机型号为准（FreeClip 2 / FreeBuds 7i / Pro 5 等支持独立空间音频的型号可用）。

### 空间音频与头部追踪

- **渲染。** 编码前，PCM 先经过手机的 Dolby Spatializer，调用方式与该音频效果 HAL 被系统 Spatializer 使用的方式一致（AIDL audio effect HAL）。
- **头部姿态。** 耳机的方向被转换成头部偏航（转头）与俯仰（点头）：
  - Galaxy Buds：从 Galaxy Buds 管理器自己的 SPP 会话读取。
  - AirPods：通过 HyperOS 蓝牙服务（`com.xiaomi.bluetooth`）已有的 AACP 通道订阅运动服务，因此其自带的 AirPods 功能仍可正常使用。
- **回中**遵循 AOSP 的头部追踪处理器：头部静止 6 秒（在 10.5 度以内）后，该方向即成为正前方，声场以最高 0.8 rad/s 的速度平滑归位。俯仰在耳机坐标系允许时以重力为基准测量，因此声场在房间里保持水平。

### Android 设置

- 开发者选项中把 SSC、AAC-ELD 和 L2HC 列为蓝牙编解码器，并提供 SSC 与 L2HC 的播放质量设置。
- 设备详情页标注正在使用的编解码器。

## 支持的设备

**仅支持 arm64 上的小米 HyperOS 4（Android 17，API 37）**，需 LSPosed（libxposed API 102）。其他 ROM，包括其他 Android 17 版本，均不受支持：本模块依赖 HyperOS 特有的机制，例如小米音频 HAL 中的 Dolby Spatializer、音频 HAL 对 A2DP 软件会话的处理、HyperOS 设置的开发者选项/设备页/AirPods 页、HyperOS 的 AirPods 服务，以及小米蓝牙协议栈中的 MiniDebugInfo。

在 HyperOS 4 范围内，没有任何内容绑定某个具体版本：蓝牙协议栈目标（包括 FDK 编码器）在运行时通过 MiniDebugInfo 按符号名解析，Galaxy Buds 管理器的混淆方法由 DexKit 定位，AirPods 运动服务按名称查找，因此系统与应用更新不需要新的偏移。

## 环境要求

- 无需本仓库之外的任何东西：SSC 和 AAC-ELD 编码器都由源码构建。L2HC 编码器为华为的
  `libl2hcV2.so`，已随本仓库的 `app/src/main/jniLibs/arm64-v8a/` 提供。
- Android SDK platform 37、NDK `30.0.16138531`、CMake 4.1.2。

## 构建与安装

```sh
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest             # Java 单元测试
scripts/host-tests.sh                   # 主机上的 native 单元测试（clang、ASan/UBSan）
```

在 LSPosed 中启用本模块，并勾选以下作用域：

| 包名 | 用途 |
|---|---|
| `com.android.bluetooth` | 编解码器、Dolby 空间音频 |
| `com.android.settings` | 编解码器列表、质量设置、设备标签、AirPods 页面 |
| `com.samsung.accessory.budsunitemgr` | Galaxy Buds4 / Buds4 Pro 管理器：头部追踪与开关 |
| `com.samsung.accessory.paranmgr` | Galaxy Buds3 Pro 管理器：头部追踪与开关（尚未在耳机上验证） |
| `com.xiaomi.bluetooth` | AirPods 头部追踪 |

然后重启蓝牙、Galaxy Buds 管理器和 `com.xiaomi.bluetooth`（或直接重启手机）。

## 保持 Galaxy Wearable 与 Galaxy Buds 管理器常驻

Galaxy Buds 的头部追踪、360 音频开关和 UHQ 开关都运行在 Galaxy Buds 管理器（`com.samsung.accessory.budsunitemgr`）里，而它需要 Galaxy Wearable 保持存活。One UI 会让这些应用在后台常驻；HyperOS 不会，且会在它们离开前台后很快杀掉。管理器被杀后头部追踪会停止，直到它再次启动。SSC 音频本身、Dolby 空间音频以及已经生效的 UHQ 设置则继续工作，因为它们运行在蓝牙进程中。

因此，对 **Galaxy Wearable 和 Galaxy Buds 两者**都要做：

1. 设置 → 应用 → 应用管理 → 对应应用 → 打开**自启动**。
2. 在同一页面 → 省电策略 → **无限制**。
3. 可选：在最近任务界面锁定该应用。

或者用你喜欢的任何方式保活（例如保活模块）。当管理器重新启动后，模块会自动恢复上次的 360 音频与头部追踪开关，并重新挂接头部追踪。

AirPods 无需这些操作：HyperOS 自带的 AirPods 服务是常驻的系统应用。

## 目录结构

```
core/                     与编解码器无关的核心
  src/main/cpp/           蓝牙协议栈 hook、编解码器插件注册表、Dolby HAL 声场、HAL
                          会话重启、运行时符号解析
  src/main/java/          PortRuntime、BluetoothHost、框架编解码器类型、设置中的编解码器列表、
                          头部追踪（HeadYaw、HeadTracker、PoseLink）
codec-ssc/                SSC 与 Galaxy Buds：编解码器插件、编码流水线、Buds 管理器与
                          设置桥、Buds 姿态点按
codec-aeld/               面向 AirPods 的 AAC-ELD：编解码器插件、FDK 编码器、AU/RTP 封包、
                          AACP 运动会话、AirPods 设置页
codec-l2hc/               面向华为耳机的 L2HC 2.0：编解码器插件、华为 vendor 编码器绑定、
                          48/96 kHz 协商、码率阶梯与自适应、设置质量桥
app/                      LSPosed 入口，以及连接核心与各编解码器的 native 库
                          （含随附的 libl2hcV2.so）
scripts/host-tests.sh     各模块的 native 主机测试（src/test/cpp）
hidden-api/               仅供编译的隐藏框架 API 桩（不打包）
tools/                    探针（Dolby HAL 客户端、FDK AAC-ELD 编码器、SSC 参考/追踪、
                          SSC 编码损失基准）
third_party/              xz-embedded、AOSP 音效 AIDL NDK 代码（见 third_party/README.md）
docs/                     架构与验证文档
```

参见 [docs/architecture.md](docs/architecture.md)、[docs/verification.md](docs/verification.md) 和 [docs/ssc-benchmark.md](docs/ssc-benchmark.md)（开源 SSC 编码器的编码损失）。

## 致谢

- AirPods 的 AACP 与运动协议细节来自 [LibrePods](https://github.com/librepods-org/librepods)、[HyperPods-X](https://github.com/YeFeng233/HyperPods-X)、aap-head-tracker 和 HeadTracker 的研究。本项目的实现为独立开发。
- 回中逻辑遵循 AOSP 的 `libheadtracking`（Apache License 2.0）；见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 许可证

Copyright (C) 2026 wxxsfxyzm

本程序是自由软件：你可以按照自由软件基金会发布的 GNU 通用公共许可证的条款重新分发和/或修改它，许可证版本为第 3 版，或（由你选择）任何更晚的版本。本程序的发布是希望它有用，但**不作任何担保**；甚至不隐含适销性或特定用途适用性的担保。详情见 [LICENSE](LICENSE)，第三方组件见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

### GNU GPL 第 3 版第 7 节的附加许可

如果你把本程序或任何受覆盖的作品，与属于 Android 系统或设备厂商系统镜像的一部分、或本程序运行于其中的库、服务和应用（包括蓝牙协议栈、音频 HAL 及其音效如 Dolby Spatializer、Android 设置和 Galaxy Buds 管理器应用），或这些的任何修改版本链接或组合，且其中包含受各自许可证条款约束的部分，则本程序的许可方授予你传播由此产生的作品的附加许可。此类组合的非源码形式所对应的"对应源码"无需包含那些库、服务和应用的源代码；但应包含本程序所用部分的源代码以及受覆盖作品的源代码。

## 免责声明

这是一个用于互操作的独立项目。它不隶属于三星、苹果、华为、小米、Dolby 或 Google，也未获得这些公司的背书或支持。Samsung、Galaxy Buds、Apple、AirPods、Huawei、FreeClip、L2HC、Xiaomi、HyperOS、Dolby 和 Android 均为各自所有者的商标。使用风险自负。
