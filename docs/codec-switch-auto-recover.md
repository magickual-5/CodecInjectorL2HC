# 编解码器切换自动恢复（2026-12-21，v1.0.8 / versionCode 133）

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
