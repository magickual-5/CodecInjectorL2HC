# 编解码器切换自动恢复（2026-12-21，v1.0.10 / versionCode 135）

## 2026-12-21 第二次真机日志分析（v1.0.9：AAC 能切换但无声）

用户抓取的 `codecinjector_log2.txt`（19:13:50~19:14:43）证据链：

1. **优先级修复已生效**：`switch target=AAC via=inplace hz=44100 prio=1200001` 后，
   17.150 出现 `aidl_other a=2 b=7003212`（即 LR = `base + 0x6adc4c`），随后
   `dolby stopped`、`l2hc_spatial engine=huawei_native ... codec=AAC`、`codec_cb` 报 AAC；
   1.5 s 复核 `reached=true codec=AAC`。**AAC 确实协商成功**。
2. **但写路径冻结**：复核时 `writes_delta=0 last_write_age=1551`，AVDT 不再有成功写 → 耳机无声。
   原因：`is_aidl_enabled()` hook 已安装（`aidl_state=1`）且被调用（`aidl_calls` 递增），但
   **LR 匹配失败**：
   - `aidl_other a=1 b=7007796` = `0x6aee34`（`setCodecConfigPreference` 同步路径上的另一调用点）；
   - `aidl_other a=2 b=7003212` = `0x6adc4c`（reconfig 完成判定 gate，**才是要拦的调用点**）；
   - 代码写死的 `0x6ada30`（旧文档反汇编构建）与真机 gate 相差 `0x21c` → 永远不匹配 →
     透传 `true` → ROM 继续走 MIUI 私有旁路「Reconfig done - Ignore calling startSession()」。
3. **重连兜底链路本身正常**：`verify_failed attempt=1` → `l2hc_reconnect disconnect_sent` →
   `connect_sent attempt=1` → `reconnected attempts=1` → `reapply target=AAC` →
   `result=ok codec=AAC`。但重连后新连接先协商成 L2HC、再原地 reconfig 到 AAC，同样被 gate
   冻住；且 `reapply` 时 `was_active=false`，复核只看 `reached` 就判 ok，掩盖了无声。
4. 用户再点 640 切回 L2HC 同样走冻结路径（`result=ok ... last_write_age=18377`）。

### 修复（`core/src/main/cpp/stack.cpp`）

- **不再写死单一 LR**：`install_aidl_bypass()` 安装 hook 前，用 `dl_iterate_phdr` 扫描
  `libbluetooth_jni.so` 所有可执行 `PT_LOAD` 段，找出全部 `BL` 目标 == `is_aidl_enabled` 的
  调用点；再用调用后 10 条指令的形状识别 reconfig gate：
  `tbz/tbnz w0,#0`（条件 2）+ `adrp + ldrb(UImm) + tbz/tbnz`（条件 3 读全局 bool）
  + 可选 `movz w*, #0xBAE`（行号 2990，作为强匹配）。强匹配优先，否则用弱匹配；
  扫描不到时回退静态候选 `{0x6ada30, 0x6adc4c}`。
- 日志新增：`aidl_gate_scan a=<strong> b=<weak>`、`aidl_gate i=<n> b=<lr_off>`、
  `aidl_gate_fallback`；命中后按原格式打印 `aidl_bypass n=.. lr_off=..`。
- `resolve_aidl_target_by_call()` 的 BL 解码兜底也改为依次尝试两个候选偏移。
- 版本 1.0.10 / versionCode 135。

### 新一轮验收（装 v1.0.10 后重启蓝牙再抓）

- 重启蓝牙后应看到 `aidl_gate_scan a=1 b=...`、`aidl_gate i=0 b=7003212`（即 0x6adc4c）；
- 播放中点「头部跟踪」：应出现 `aidl_bypass n=1 lr_off=7003212`，1.5 s 后
  `switch target=AAC result=ok codec=AAC was_active=true writes_delta=<非0> last_write_age=<800`，
  且**不再出现** `l2hc_reconnect`；耳机应有声且为华为原版空间音频；
- 再点 640：`switch target=L2HC` → `aidl_bypass` → `result=ok ... writes_delta=<非0>`，无需手动重连。

---

# 旧记录（v1.0.9）

## 2026-12-21 真机日志分析（v1.0.8 仍失败的原因）

用户抓取的 `codecinjector_log.txt` 显示：每次点「头部跟踪」请求切 AAC 都停在
`switch target=AAC via=inplace hz=44100 was_active=true` →
`result=verify_failed codec=L2HC reached=false ...`，栈始终选回 L2HC。

1. **AAC 偏好优先级低于 L2HC 注入槽位**：L2HC 槽位优先级 1200000；AAC 偏好写成
   `CODEC_PRIORITY_HIGHEST = 1000000`，栈按最高优先级选 codec 时仍选 L2HC
   （日志里 `switch target=AAC` 后紧接 `l2hc_rate_select` 与 `l2hc_encoder_init 96000`，
   即重配仍是 L2HC 96k）。修复：新增 `preferPriority(status, candidate)` 取
   `max(所有 selectable 优先级, 1200000) + 1`，经 `BluetoothHost.codecConfig(src, rate, prio)`
   写入偏好；所有 L2HC 偏好写入（切换/重发/采样率/autoSelect）同步使用，日志新增 `prio=`。
2. **aidl bypass hook 未被调用**：整段日志无 `aidl_bypass` / `aidl_other`，说明
   `is_aidl_enabled()` 调用点 hook 没命中或未安装；同时 `session_restart` 虽触发但仍无法
   恢复 AVDT 写路径（`write_req` 停止，`last_write_age` 持续增大）。新增
   `nativeAidlBypassState()` / `nativeAidlHookCalls()`：启动时打印
   `stage=l2hc_aidl_probe aidl_state=.. aidl_calls=..`，切换日志带 `aidl_state= aidl_calls=`，
   用于区分「未安装(-2/-3)」「已安装(1/2)但未被调用」「被调用但 LR 不匹配(`aidl_other`)」。
3. **双保险：请求 AAC 时让 L2HC 临时退出 codec 选择**：新增 `l2hc_select_allowed` 标志
   （JNI `nativeSetL2hcSelectable`）。请求 AAC 时置 false：插件 `select_codec()`（非
   capability 路径）返回 `kBadCodec`、`make_config_adapter` 返回 false，`route_set_codec_config`
   随之返回 false，栈只能选 AAC；本地 SEP 能力（`is_capability=true`）仍正常构建，切回 L2HC
   前恢复 true。这样即使框架把偏好优先级钳回 HIGHEST，AAC 也能真正生效。日志
   `stage=module event=l2hc_selectable a=1|0`、`l2hc_select_skipped`。
4. 次要：`persist.codecinjector.*` 属性默认不存在，`adb shell getprop | findstr codecinjector`
   无输出是正常现象（模块只读取可选的调试开关，不写属性；设置存 SharedPreferences）。

## 问题现象

真机反馈：每次在 App 里切换码率档（320/640/960/自适应）或空间音效（触发 L2HC ↔ AAC）后，
**当前播放的音乐会自动停止**（或耳机无声、播放器继续走），必须手动点一次
「重连音频链路（无声时恢复）」才恢复。该按钮本应只处理偶发异常，不应成为每次切换的必经步骤。

## 根因

1. **AIDL bypass 可能从未命中**：`route_is_aidl_enabled()` 用 `__builtin_return_address(0)`
   与 `image_base + 0x6ada30` 比较。libxposed 的 hook 若经过 trampoline，LR 不等于返回地址，
   `caller != kMiuiReconfigCallLr` 恒成立 → 永远透传 → 每次原地 reconfig 都走 MIUI 私有旁路
   「Reconfig done - Ignore calling startSession()」→ A2DP 写路径冻结。
2. **旧复核判据不可靠**：之前用 `A2dpService.isA2dpPlaying` 判断流是否活着；ROM 写路径冻结时
   它仍可能返回 true，导致 `verify_failed` 漏判，用户只看到“停止播放”。
3. **兜底路径一断就连不上/需要手动**：物理重连只尝试一次 connect，`CONNECTED` 后只延迟 900ms
   重发偏好（新连接 Echo1 协商未稳），且成功切换后还残留 `reapplyOnReconnect` 会在无关重连时
   再次 reconfig 把流冻住。
4. **空间音效编排在切换瞬间抢跑**：App 在 codec 刚变化就写耳机 `0x18` SPP，起流瞬间耳机固件
   会重置空间模式；等 AAC 期间又写手机端 `0x18=0` 干扰重协商。

## 修复

### native（`core/src/main/cpp/stack.cpp`、`port_api.h`、`jni_l2hc.cpp`、`L2hcNative.java`）

- **定位 `is_aidl_enabled` 双路径**：优先符号表 / MiniDebugInfo（`via=1`）；失败时从已知调用点
  `base + 0x6ada2c` 读取 AArch64 `BL` 指令（opcode `0x94000000`，imm26<<2 相对偏移）直接解码
  目标函数地址（`via=2`）。日志 `aidl_bypass_installed a=<via> b=<目标低16位偏移>`。
- **命中诊断**：未匹配调用点时前 4 次打印 `aidl_other n=<n> lr_off=<caller-base>`，便于确认
  LR 实际值；匹配时 `aidl_bypass` 计数（前 8 次及每 32 次）。
- **真实写路径存活检测**：`route_write_req` 在 `AVDT_WriteReqOpt` 返回 0 时用
  `CLOCK_MONOTONIC` 记录 `write_req_ok_last_ms`；新增 `port::write_ok_count()` 与
  `port::ms_since_last_write()`（从未写返回 `0x7fffffff`），经 JNI
  `nativeWriteReqCount()` / `nativeMsSinceLastWrite()` 暴露。

### 蓝牙进程（`L2hcFeature.java`）

- `applyCodecRequest` 切换前记录 `wasActive = streamActiveNow()`（native 最近成功写 ≤500ms，
  兜底 `a2dpPlaying`）与 `writesAtStart = writeCountSafe()`。
- `verifyCodecSwitch`（1.5 s 后）：目标 codec 命中 **且**（若切前流活跃）本窗口有成功写
  `writes_delta > 0` 且 `last_write_age ≤ 800 ms`；成功记 `result=ok ... writes_delta=...
  last_write_age=...` 并清理 `reapplyOnReconnect`（避免后续无谓 reconfig）。
- 失败（`attempt=1`）：保存 `CodecSwitch` 到 `reapplyOnReconnect`，调用统一
  `requestReconnect(...)` 物理断开；断连事件后 700ms `connectA2dp`，未连上每 2.3s 重试最多
  4 次；防断连事件丢失，1.8s 兜底直接开始回连。`CONNECTED` 后 1.2s `reapplyCodecPreference`
  在新连接上重新下发偏好并再复核一次；`attempt=2` 仍失败记 `give_up=1`，不循环重连。
- 「重连音频链路」按钮改为复用同一 `requestReconnect`，具备相同的自动回连重试能力。

### App（`MainActivity.java`）

- codec 变化后等 `SPATIAL_CODEC_SETTLE_MS = 1500 ms` 再写耳机 SPP，避免起流瞬间冲掉设置。
- `preferAac` 且链路尚未到 AAC 时最多等 `AAC_WAIT_TIMEOUT_MS = 6000 ms`，期间不写手机端
  引擎配置，提示「正在切换到 AAC…」。
- 文案改为「切换自动完成，通常约 1 秒」。

## 验收

1. 播放音乐时在 App 里依次切 320 → 640 → 960 → 头部跟踪 → 640，每次只点一次：
   - 预期 `stage=l2hc_codec switch target=... via=inplace ... was_active=true`，约 1.5 s 内
     `result=ok ... writes_delta=>0 last_write_age=<800`，音乐不中断/自动续播；
   - 若看到 `verify_failed attempt=1`，随后应自动出现 `l2hc_reconnect disconnect_sent` →
     `l2hc_reconnect reconnected attempts=N` → `l2hc_codec reapply ... result=ok`（约 3~4 s），
     无需手动点按钮。
2. 若仍每次都必须手动点「重连音频链路」，抓 `logcat -s CodecInjector` 中：
   - `aidl_bypass_installed a=1|2 b=...`（无此行 = hook 未安装）；
   - `aidl_other n=1..4 lr_off=...`（看 LR 实际偏移是否 0x6ada30 附近）；
   - `aidl_bypass`（无此日志 = 调用点未命中）。
