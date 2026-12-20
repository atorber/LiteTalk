# LiteTalk 适配 Android：可行性评估

本文是对 LiteTalk（小而美）iOS 仓库做 Android 端适配的技术评估，结论基于仓库源码清点与一次真实的
Android 交叉编译实验，不是纸面推测。实验分支：`android-port-poc`（worktree 形式，未改动 `dev2ios`）。

## 1. 结论

**可行。** 协议与业务核心（92,578 行 Rust）可以直接复用，Android 侧只需 Kotlin/Compose 重建 UI 层
与少量平台能力适配；不存在"必须重写协议栈"的架构性阻塞。真正的工作量在 UI（约 4.35 万行
SwiftUI/UIKit）与 iOS 专属系统能力（钥匙串、VideoToolbox、AVFoundation 通话链路、后台保活）。

## 2. 仓库结构清点

| 层 | 位置 | 规模 | 移植判断 |
| --- | --- | --- | --- |
| Rust 协议与业务核心 | `rust/`（6 crate） | 92,578 行 | 直接复用，已验证可交叉编译 |
| FFI 桥 | `rust/crates/protocol-bridge` + `App/ProtocolBridge.h` | 63,041 行 / 106 个导出函数 | 一个 JNI 层即可包住，接口已是 JSON + 指针 |
| Swift 无 UI 核心 | `CoreModules/`（ChatCore、ChatStorage、WeChatTransport） | 1,885 行 | 逻辑简单，可照抄重写 |
| Swift UI + 应用层 | `App/`（78 个文件） | 67,724 行 | 需重写；其中约 43,487 行绑定 SwiftUI/UIKit，约 24,237 行是可移植的模型/状态逻辑 |
| 测试 | `Tests/`、`CoreModules/Tests` | 988 KB | 部分可转为 Android instrumented test |

`App/` 中 69 个文件导入 SwiftUI/UIKit。框架依赖分布（文件数）：SwiftUI 45、UIKit 25、
AVFoundation 20、ImageIO 18、AVKit 17、CryptoKit 14、UserNotifications 12、PhotosUI 10、
Network 7、QuickLook 6、CoreTransferable 3、LocalAuthentication 2、WebKit 1、Vision 1、
MapKit/CoreLocation 1、CoreImage 1、Compression 1、VideoToolbox 1。

## 3. 交叉编译实验（已验证）

环境：Rust 1.93.1（`rust-toolchain.toml` 固定）、NDK 28.2.13676358、`aarch64-linux-android`、API 26。

```sh
rustup target add aarch64-linux-android --toolchain 1.93.1
export NDK=~/Library/...or /opt/homebrew/share/android-commandlinetools/ndk/28.2.13676358
export CC_aarch64_linux_android=$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android26-clang
export AR_aarch64_linux_android=.../llvm-ar
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$CC_aarch64_linux_android
cd rust && cargo +1.93.1 build --locked --release -p xiaomei-protocol-bridge --target aarch64-linux-android
```

第一次编译只有 1 个错误，来自仓库自带的 `rust/patches/wechat-platform/src/lib.rs`：
`publish_directory` 的 unix 分支只给 linux 和 macos/ios 各自定义了 `result`，Android 落在
`#[cfg(unix)]` 里却没有赋值，报 `E0425: cannot find value result`。补 10 行 Android 分支后完整通过：

```rust
#[cfg(target_os = "android")]
let result = unsafe {
    libc::renameat2(libc::AT_FDCWD, a.as_ptr(), libc::AT_FDCWD, b.as_ptr(),
                    libc::RENAME_NOREPLACE as libc::c_uint)
};
```

产物与验证结果：

- `libxiaomei_protocol_bridge.a`：141,856,102 字节（含调试信息），1,467 个目标文件成员。
- `libxiaomei_android.so`：用 NDK clang 全量链接，64,327,976 字节，
  `ELF 64-bit LSB shared object, ARM aarch64`。
- 导出符号 106 个 `xm_*`，与仓库中 106 处 `#[no_mangle]`、`App/ProtocolBridge.h` 声明完全对齐，
  包括 `xm_session_new`、`xm_session_call`、`xm_session_free`、`xm_session_push_foreground`。

也就是说 `wechat-protocol`、`wechat-media`、`wechat-calls`（含 ring、rustls、reqwest、opusic-c、
image 等原生依赖）在 Android 目标下都能编译链接，`build.rs` 里唯一跳过的是 iOS 专属 C 文件。

## 4. 必须做的平台适配（按风险排序）

| 编号 | 缺口 | 现状 | Android 对应方案 | 规模 |
| --- | --- | --- | --- | --- |
| A | 凭据保险库 | `session_vault.rs` 仅 `target_os = "ios"` 走 `xm_vault_*`（`keychain.c`）；其它平台一律 `VaultError::Unavailable` | Android Keystore + EncryptedSharedPreferences/自管加密文件。若坚持 Rust 侧持有，需再写一套 `xm_vault_*` 的 Keystore 实现（JNI 或 NDK）。**不做则所有"记住授权"能力失效** | 中，必须做 |
| B | WXGF 图片解码 | `pictures.rs`/`moments_media.rs` 把 WXGF 解码 cfg 限定在 ios/macos；`wxgf_decode.c` 用 VideoToolbox，仅 ios/macos 参与编译。容器解析在 Rust（`wechat_ext_compat::wxgf_ext`），平台相关部分只有 130 行解码 | 用 NDK `AMediaCodec` 重写 `xm_decode_wxgf_still`（约 150–250 行 C/Kotlin），输出 RGB 与原约定一致即可无缝替换 | 小到中，隔离良好 |
| C | 语音/音频 | AVAudioEngine/AVAudioSession 20 处、`CallDeviceAudio.swift` + Opus 20ms 帧 | Oboe/AAudio + AudioTrack/AudioRecord；Opus 编码已在 Rust（`opusic-c` 已编进 .so） | 中 |
| D | 音视频通话 | 自绘通话 UI + `AVSampleBufferDisplayLayer` + AVPictureInPictureController + Camera2（iOS 侧为 AVCapture） | MediaCodec 解码 H.264/HEVC、CameraX 采集、`PictureInPictureParams`、前台服务 + 音频焦点 | 大，最重的原生模块 |
| E | 后台收信 | `UIBackgroundModes: audio/processing/fetch` + `BackgroundAudioKeepAlive` 静音保活 | Android 反而更简单：前台服务（`FOREGROUND_SERVICE_CONNECTION`）+ 常驻 socket + push 唤醒接口；需处理 Doze/厂商省电白名单 | 中，体验更好 |
| F | 通知 | `UNUserNotificationCenter` 12 处、横幅/角标策略 | NotificationChannel + NotificationCompat + 快捷回复 | 小 |
| G | 认证网页查看器 | `WeChatWebViewerCore`（620 行，WKWebView + 注入 + `GetA8Key`） | WebView + `shouldInterceptRequest` + `evaluateJavascript`，逻辑可逐条翻译 | 中 |
| H | 媒体导入导出 | PhotosUI/ImageIO/QuickLook/CoreTransferable | Photo Picker、MediaStore、SAF、Uri 权限 | 中 |
| I | 生物识别私密会话 | LocalAuthentication（Face ID 销毁本机私密数据） | BiometricPrompt + Keystore 派生密钥 | 小 |
| J | 杂项 | Vision（1 处）、MapKit/CoreLocation（位置卡）、Compression、CryptoKit | ML Kit/OpenCV、高德/Google 地图、zlib、javax.crypto | 小 |

`CoreModules/ChatStorage` 用 SQLite，直接可用 `Room`/`SQLiteDatabase` 对应；`ChatCore`
（时间线窗口、未读策略、接收调度）是无框架 Swift，移植成本很低。

## 5. 两条可选路线

### 路线 A：独立直连（产品等价，工作量大）

Android 应用自己完成扫码授权、直连微信、收发消息、通话。复用 `rust/` 全部代码 + JNI 绑定，
UI 用 Kotlin/Compose 重写。保持 iOS 版"不需要电脑常驻"的定位。

### 路线 B：Hub 瘦客户端（工作量小一个数量级）

上游 `thisnick/agent-wechat` 自带 daemon Hub，暴露完整 HTTP + SSE 接口：
`interfaces/http/routes.txt`（1,941 行路由规格）、`openapi.json`（451 KB），
并附带 `packages/client-ui`（React 19 + Vite + Tauri）客户端。
Android 端只需一个 Kotlin/Compose（或 WebView 包装）客户端连 Hub，协议、授权、媒体、通话全在 Hub 侧，
`rust/` 与 `App/` 一行都不用改。

代价：必须有一台机器（Mac/Linux/服务器）跑 Hub，违背"手机上独立运行"的产品前提；
收益：几周可出可用版本，风险最低。

### 不推荐的做法

- **Swift on Android**：SwiftUI/UIKit 在 Android 没有实现，这条路不成立。
- **UI 层用 Flutter/RN 重做**：不能减少 UI 重写量，只多一层桥接，且通话/PiP/媒体很难做到原生体验。
- **把 Swift 的逻辑层自动转换（Swift-to-Kotlin 工具）**：代码量看起来省，但跨语言语义差异（async/await、
  actors、Sendable）会在地狱级错误里还回来。

## 6. 工作量估算

以路线 A 为前提，一名熟 Kotlin/Compose 的 Android 工程师 + 一名 Rust/协议工程师：

| 阶段 | 内容 | 估时 |
| --- | --- | --- |
| M0 | 工具链 + JNI 层 + Rust 核心在真机跑通握手（本评估已完成大半） | 1–2 周 |
| M1 | 骨架：授权/扫码、账号、导航、SQLite 收件箱、文本收发 | 4–6 周 |
| M2 | 媒体：图片/视频/文件/语音下载与发送、表情、收藏 | 6–8 周 |
| M3 | 通讯录/群管理/朋友圈/公众号查看器 | 6–8 周 |
| M4 | 通话：语音、视频、群通话、PiP、后台收信 | 8–12 周 |
| M5 | 打磨：性能、通知、备份、i18n、测试与发布 | 4–6 周 |

达到"日常可用"（M1+M2 核心）约 3 个月；接近 iOS 功能对齐约 7–9 个月。
若走路线 B，Android 客户端 3–6 周即可跑通主要功能。

## 7. 风险与合规

1. **合规**：这是第三方微信客户端，使用非官方协议，违反微信用户协议存在封号风险；Google Play
   明确限制此类应用，分发只能走自签名/Apk。这一点 iOS 与 Android 一致，但 Android 的运行时检测更严格。
   任何移植都应先向使用者说明，不作为公开分发产品。
2. **协议脆弱性**：协议版本由上游 `thisnick/agent-wechat` 的 pin（`90baeb1`）决定，微信侧变更时
   需要跟上游同步；Android 端不应改动协议层，保持与 iOS 同一 pin。
3. **通话未在真机验证**：仓库自述 iOS 侧通话、群通话、支付等在线写入流程"仍需真机验收"，
   Android 侧应复用同一套 Rust 调用顺序，先做只读链路。
4. **后台常驻与省电**：国产 ROM 会杀后台，需要引导用户加白名单，或用 Hub 路线规避。
5. **测试基建**：iOS 侧的 80+ 个 host checks 无法直接跑，需要为 Kotlin 侧建立 JVM 单测 +
   真机 instrumented test；协议层可复用 Rust 单测（`cargo test` 目前只覆盖 host 目标）。

## 8. 建议的下一步

1. 明确产品前提：**独立直连**还是**Hub 客户端**。这决定是 3 个月还是 3 周。
2. 若选独立直连，先做 M0 垂直切片：`cargo-ndk` 打包 `.so` → 一个最小 Kotlin Activity →
   通过 JNI 调 `xm_session_new` + 一次 `xm_session_call` 拿到 JSON → 补齐 A（Keystore 保险库）
   与 B（WXGF 解码）两项阻塞能力。
3. 把 `wechat-platform` 的 Android 分支补丁回灌到 `rust/patches/`，并在 CI 增加
   `--target aarch64-linux-android` 的 check job，防止再次回归。