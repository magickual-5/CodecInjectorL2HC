# L2HC 下空间音效与头部追踪：手机端渲染方案（2026-12-20）

## 用户反馈

> 这次的版本选择了头部追踪后还是会自动跳转到 AAC，之后不管你选择什么，耳机就没有声音了，
> 而播放器还是会继续播放。

## 根因

1. **自动切 AAC 让 A2DP 写路径冻结**：本 ROM 在播放中执行 `setCodecConfigPreference`
   后不走 `StartRequest`，流停在 Opened，耳机无声、播放器继续（见
   `docs/codec-switch-fix-plan.md`）。L2HC 96k → AAC 48k 同时踩中「codec 身份切换」和
   「96k→48k 降采样」两条已知必坏路径。之后再点 L2HC/关闭/码率都只是再次原地重协商，
   流不会恢复，只能物理重连或开/关蓝牙。
2. **耳机端独立空间音频在 L2HC 下本来就不生效**：华为固件开启独立空间音频时锁定
   AAC；在 L2HC 下写 `0x18` 回读成功也没有头随动。

## 新方案：L2HC 不切 codec，手机端 Dolby + 耳机 IMU 头姿

### 原生（`codec-l2hc`）

- `l2hc_spatial.cpp` 重写为「手机端空间阶段」控制器：
  - `mode=0`：不启动 `port::spatial()`，发送路径零额外开销（640/960 不受影响）；
  - `mode=1`（头部跟踪）/ `mode=2`（固定）：L2HC 会话 `init()` 时
    `port::spatial().start(sample_rate, frame_samples)`（96 kHz 时 960 帧，48 kHz 时 480 帧），
    `cleanup()` 时 `stop()`；播放中通过 `nativeSetSpatialMode` 切换模式会即时启/停阶段。
  - 旧的「mode>=1 强制关模块 Dolby，交给耳机端」逻辑删除。
- `l2hc_interface.cpp::send_frames()` 编码前调用 `spatialize_pcm(frame_samples)`：
  packed 24-bit LE 立体声 → int32 Q8.23（符号扩展即满幅 ±2^23）→ `port::spatial().process()`
  → 压回 24-bit LE → 交给 `vendor_encode`。阶段未运行时直接跳过。
- 头姿入口复用既有链路：`NativeBridge.setYaw/setPitch → port::spatial().set_yaw/set_pitch`，
  `DolbyHalStage` 的 poser 线程把欧拉角作为 head-to-stage 传感器数据写入效果。

### Java / App

- `L2hcFeature`：
  - `poseSources()` 返回独立 App 包名，`PoseLink.serve()` 才允许它送头姿；
  - `applySpatial(mode)` 支持 0/1/2，同时调用 `L2hcNative.nativeSetSpatialMode` 与
    `NativeBridge.setSpatial(mode != 0)`（系统 Spatializer 可用时由系统渲染、模块只喂头姿）；
  - `applyCodecRequest`：AAC 请求直接拒绝（`refused=unsafe_inplace_reconfig`）；L2HC 请求
    且当前不是 L2HC 时不再原地 `setCodecConfigPreference`，改为物理断开+回连
    （`requestReconnect`，断连 800 ms 后自动回连，2.5 s 兜底）；
  - 新增 `ACTION_AUDIO_RECOVER`：App「重连音频链路」按钮触发同样的断开回连。
- `HuaweiSpatial`：
  - `configurePhoneRenderer(device, mode)`：写 `0x18=0` 关耳机固件渲染；头部跟踪则发
    `43/88` 使能头姿流，固定/关闭发 `43/88` 关闭并归零姿态；
  - `scanMbbLocked()` 解析到 `43/89` 四元数后，换算 yaw（正=左转）与 pitch（取负，因
    headup 的 pitch 正=低头而 PoseLink/Dolby 约定正=抬头），调用 `PoseLink.send`。
- `MainActivity`：删除全部自动切 AAC / 等 AAC / AAC 看门狗逻辑；编解码器固定 L2HC，
  点 AAC 只提示禁用原因；空间音效改为 0/1/2 直接下发并在本地配置耳机；头部跟踪看门狗
  只在 2.5 s 没有头姿样本时重发 `43/88`；新增「重连音频链路（无声时恢复）」按钮；
  检测到链路停在 AAC 时自动请求一次物理重连回 L2HC。
- 布局/文案：状态卡新增 `audio_recover` 按钮，更新中英文空间音效与链路说明。

## 真机验证

1. **修好无声**：升级后若仍无声，点「重连音频链路（无声时恢复）」，日志应出现
   `stage=l2hc_recover disconnect_sent` → `stage=l2hc_reconnect connect_sent`，2~3 秒后
   耳机恢复出声且链路为 L2HC。
2. **空间音效**：播放音乐，点「头部跟踪」。日志：
   `stage=l2hc_spatial applied=1 render=phone` → `l2hc_spatial_stage 1 96000` →
   `stage=spatial event=phone_renderer mode=1 earbud_mode=0 ... pose_stream=true` →
   周期出现 `stage=dolby event=stats ... pose_sets>0`；转动头部时 App「耳机头姿读数」的
   yaw/pitch 变化，声场跟随；点「固定」声场固定；点「关闭」恢复原声且
   `stage=dolby event=stopped`。
3. **码率回归**：关空间音效后 640/960 应与此前一致；开空间音效时若 960 出现
   `l2hc_transport` 的 `a` 明显小于 1024，说明 Dolby 阶段额外延迟吃掉了预算，可先切 640
   或关空间音效后再对比。
