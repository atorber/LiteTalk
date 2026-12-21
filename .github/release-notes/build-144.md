## 第 144 版

- **全仓内存泄露与 Jetsam OOM 深度治理：**
  - 为远程封面/头像/二维码及音乐封面引入流式字节上限与 `ImageIO` 缩略图下采样（`BoundedRemoteImageFetcher`）及 32 MiB 像素成本上限（`MusicArtworkCache`）；Share Extension 优先走磁盘流式 `ImageIO` 子采样与 36 MP 像素上限保护，避免触发扩展进程 120 MB Jetsam 强杀。
  - 在 Rust 协议桥与小程序模块将无界响应体读取统一替换为流式分块限长读取，对 WebP 转码强制施加 `image::Limits`（`4096 × 4096` / `64 MiB`），并对局域网聊天记录迁移语音与小程序 `.wxapkg` 缓存读取施加字节上限与原子写失败临时文件清理。
- **后台任务断言、网络会话与系统句柄生命周期修复：**
  - 修复 PiliPlus 后台视频下载 `beginBackgroundTask` 缺失 `expirationHandler` 导致超过后台配额被 iOS `RunningBoard` 强杀进程的问题，支持到期同步取消并自动落盘为可 `Range` 续传的 `.paused` 状态；修复 `FileHandle` 异常早退泄露与 `reloadNetworkSession()` 旧 `URLSession` 泄露，收敛 DLNA 投屏探测至私有局域网主机。
  - 为小程序网络与 WebSocket 会话补全弱委托代理与 `invalidateAndCancel()` 析构销毁；配对本地视频安全作用域资源访问（`startAccessingSecurityScopedResource`）；为 `CallDeviceAudio`、`VoiceCapture`、`HearingAidController` 补全 `deinit` 音频/识别管线回收，消除 `CallCaptureConverter` 抛错构造器裸指针泄露。
- **异步取消竞态与续体安全加固：**
  - 修复睡眠定时器世代隔离与 `Task.sleep` 取消误触发暂停问题；为扫码、视频抽帧截图与微信运动 `HKStatisticsQuery` 补全单次幂等续体守卫与任务取消停止；补全全语种本地化字符串目录并接入 GitHub Actions 自动构建未签名 IPA 发布流水线。

## Build 144

- **Full-Repository Memory Leak & Jetsam OOM Hardening:**
  - Introduced bounded streaming fetches with `ImageIO` thumbnail downsampling (`BoundedRemoteImageFetcher`), pixel-cost caps on `MusicArtworkCache` (`32 MiB`), and disk-backed `ImageIO` subsampling (`36 MP` cap) in `XiaoeMeiShareExtension` to stay well below the 120 MB extension Jetsam limit.
  - Replaced unbounded HTTP response reads in Rust (`protocol-bridge` and `wechat-ext-miniprogram`) with chunk-bounded readers, enforced `image::Limits` (`4096 × 4096`, `64 MiB`) on WebP transcoding, capped LAN migration voice & `.wxapkg` cache reads, and cleaned temporary files on atomic-write failure.
- **Background Task Assertions, Network Sessions & Handle Lifecycles:**
  - Added an idempotent `expirationHandler` and per-job generation tokens to PiliPlus video downloads so background time expiry gracefully transitions tasks to resumable `.paused` state instead of triggering an iOS `RunningBoard` assertion kill; fixed `FileHandle` and `URLSession` teardown leaks and restricted DLNA discovery to private-LAN endpoints.
  - Added weak delegate proxies and `invalidateAndCancel()` teardown across Mini Program HTTP/WebSocket sessions, balanced security-scoped file access, added `deinit` audio/speech teardown to `CallDeviceAudio`, `VoiceCapture`, and `HearingAidController`, and eliminated the `CallCaptureConverter` early-throw raw pointer leak.
- **Async Cancellation Races, Continuations & Automated IPA CI:**
  - Fixed sleep-timer generation races and cancellation-unaware `Task.sleep` side effects, added single-resume continuation gates for QR scanning, video frame capture, and HealthKit step queries, updated localization catalogs, and added automated GitHub Actions unsigned IPA release packaging.
