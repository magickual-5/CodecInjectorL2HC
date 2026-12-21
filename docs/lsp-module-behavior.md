# LSPosed 模块行为边界：不打开 App 是否有作用（2026-12-21）

## 结论

**有作用，但分两类。** 本模块是 LSPosed 静态作用域模块（`scope.list` 含
`com.android.bluetooth`、`com.android.settings`、`com.xiaomi.bluetooth`、`system` 等，
`module.prop` 中 `staticScope=true`），核心逻辑注入在**蓝牙进程**里运行，不是靠 App 常驻。
App 只是给蓝牙进程发广播的遥控器。

## 不打开 App 也生效（蓝牙进程持久化 + 模块加载即生效）

- 码率偏好：`target_kbps`（App 选的 320/640/960/自适应）、`quality_mode`
- 采样率偏好：`rate_hz`（44.1/48/88.2/96 kHz）
- 空间模式：`spatial_mode`（0 关 / 1 头部跟踪 / 2 固定）
- 以上存于蓝牙进程 device-protected SharedPreferences（`codecinjector_l2hc`），蓝牙进程启动 /
  耳机重连时 `registerQuality()` 自动恢复并下发 native。
- L2HC codec 注册/协商、960/640/320 码率、Echo1 握手、reconfig 自愈 hook（`aidl_bypass`）、
  采样率纠偏、`registerAutoSelect` 等均在蓝牙进程加载时安装，**不依赖 App 存活**。

## 需要 App（或系统设置）操作一次才触发的部分

- 写入耳机 SPP：`0x18` 空间模式、场景音效帧、`43/88` 头姿使能、`43/89` 头姿读取（由
  `app/.../HuaweiSpatial.java` 发起，App 广播 `ACTION_SPATIAL_SET` 后蓝牙进程仅切引擎）。
- L2HC ↔ AAC 链路切换（App 点码率档或空间模式时发 `ACTION_CODEC_SET` / `ACTION_RATE_SET`）。
- 头姿实时转发（App 读 `43/89` 后经 `PoseLink` 发给蓝牙进程）。

## 对用户的实际含义

- 装好模块、LSPosed 启用并勾选作用域后，重启蓝牙/手机，**以后不打开 App**：耳机连上仍按
  上次保存的码率/采样率/空间模式工作；不会退回系统默认。
- 但若你想**换**码率，或想在耳机上开启/关闭华为空间音效、切换头部跟踪，需要打开 App 点一次
  （点完即可划掉，不必保活、不必后台常驻）。
- 若从没打开过 App：空间模式默认 0（关），不会自动写耳机 `0x18`，也不会自动把链路切到 AAC。
