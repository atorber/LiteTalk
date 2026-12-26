# 小而美 · LiteTalk

[English](README.md) | 简体中文

> [!WARNING]
> **风险提示与免责声明**
>
> - **非官方声明：** LiteTalk（小而美）为独立开源项目，与腾讯或微信无任何隶属、合作、授权或背书关系。
> - **账号与风控风险：** 通过非官方协议客户端接入微信可能违反微信相关服务协议，存在触发安全风控、功能受限乃至账号永久封禁的风险。请充分了解相关风险后再行使用，切勿在无法承受风险的情况下用于主力或重要账号。
> - **适用范围与严禁滥用：** 本项目仅用于个人合理使用、互操作性探索及技术学习研究。**严禁**将本项目或其底层协议库用于批量群发/垃圾信息、诈骗、冒充他人、违规抓取数据、自动化养号、非法商业化云控/外挂或其他任何黑灰产及违法违规活动。
> - **责任自负：** 作者及贡献者不对因使用、修改或滥用本软件导致的任何账号损失、数据损失或法律责任承担任何担保或赔偿义务；使用者及下游集成方须自行遵守所在司法辖区的法律法规与相关平台规则。

## 最近更新与影响

| iOS 构建号 | 更新内容 | 对使用的影响 |
| --- | --- | --- |
| **145（2026-12-24）** | **同步上游 `agent-wechat` v4.14.0**（1v1 高清 24fps 视频通话上行、旧版 type-50 VoIP 语音来电支持、朋友圈新动态提示与已读同步、文本与媒体消息部分引用回复）、**微信指数（`wxindex`）搜索路由与 JSON 解析修复**、**小程序 WeUI 扩展库（`wxfa43a4a7041a84de`）识别/缓存刷新/双档下载与分包脚本合成修复**，以及**中英文风险提示与免责声明**。 | 1v1 视频通话画质更清晰（24fps），旧版语音来电可正常接听；聊天支持选取部分文字进行引用回复；微信指数趋势卡片解析更准确；依赖 `weui-miniprogram` 的小程序组件与样式恢复正常渲染。 |
| **144（2026-12-21）** | **全仓内存泄露、Jetsam OOM 与句柄生命周期深度治理**（远程图片流式限长与 `ImageIO` 缩略图下采样、音乐封面 32 MiB 像素上限、分享扩展磁盘流式子采样防 120 MB Jetsam 强杀、Rust 响应体/迁移语音/`.wxapkg` 限长读取与 WebP `image::Limits`、PiliPlus 后台下载 `expirationHandler` 到期自动暂停、小程序 HTTP/WebSocket 会话销毁、通话/语音/助听音频管线 `deinit` 回收及续体/睡眠定时器竞态修复）、**多语种本地化词条更新**，以及 **GitHub Actions 无签名 IPA 自动构建发布流水线**。 | 长时间挂机、密集浏览大图、系统分享大图及后台缓存视频时不再触发内存暴涨或后台断言超时强杀；音视频、网络会话与文件句柄退出即释放。 |
| **143（2026-12-18）** | **通话语音与 CallKit 修复**（接通后默认开麦、修复 CallKit 音频与来电接听生命周期并改为默认关闭、`AVAudioEngine` 配置变更自动恢复、修复异常通话提示每次启动重复弹出）、**视频号与看一看边下边播**（头部实时流解密与缓存清理）、**微信状态发布器/历史与个人资料同步**、**服务通知/发票解析优化**，以及**小程序缺失路由兜底回退**。 | 通话接通后立即正常传声，不再被 CallKit 冲突阻断；“本机通话结果未确认”提示不再每次重启重复弹出；视频号与看一看视频支持流式即点即播。 |
| **142（2026-12-18）** | 同步上游 4.10.1；新增**图片自动下载高清原图与后台恢复**、**标为未读**、**新的朋友全流程 + 企业微信（OpenIM）**、**红包/转账/群收款（AA）协议与状态**、**局域网从手机导入聊天记录（macOS 接收端协议）**、**朋友圈/听一听/看一看/卡片 IPA 对齐**、**小程序/小游戏兼容与内置小程序**、**完整 PiliPlus iOS 移植（含一键分享）**，以及**系统分享扩展与桌面小组件**和闪退修复。 | 聊天图片自动下载清晰原图、后台返回不再退回待加载；进入会话直达最新消息；支持局域网导入手机聊天记录；底部新增 PiliPlus 标签页并可一键分享视频卡片到联系人/群聊。 |
| **141（2026-12-14）** | 同步上游 4.7.2，完善消息归档与已读同步、登录恢复、通话音频和小程序渲染。 | 发送消息后，其他可见的图片和表情不再重新加载；后台语音默认关闭。 |
| **112 (2026-12-08)** | 独立拆仓与模块化 Rust 扩展 crate、**内置带账号鉴权的微信网页查看器**（`GetA8Key`）、**聊天时间线滚动与内存优化**（`UITableView` 单元格复用 + O(1) 媒体缓存）、**音乐与听一听卡片**、**朋友圈多类型解析与发布**，以及**表情下载与并发媒体下载修复**。 | 在聊天、朋友圈、本地/云端收藏与合并转发记录中点击链接或公众号文章时，默认直接通过小而美内置鉴权网页查看器打开，支持以当前账号身份阅读、点赞和评论，不再跳转到外部浏览器。 |
| **2026-12-03** | 重大功能更新：新增**收藏与笔记**（云端同步/搜索/原件/结构化编辑与本机收藏/草稿）、**朋友圈**（时间线、留存归档、媒体、互动与发表）、**聊天与支付扩展**（Markdown/数学公式渲染、红包/转账面板、拍一拍、名片发送、合并转发原件加载、250ms 可见已读）、**表情库与通讯录标签**，以及**通话/后台保活与上游 Alpha 同步**。 | 完整清单见下方「2026-12-03 详细变更」。云端收藏写入、朋友圈发表/删除、红包/转账与拍一拍等在线写入流程，以及静音模式下的声音表现仍待真机验收。 |
| **111** | 更换图标，支持简体中文和英文，消息提示音与来电铃声由系统声音策略控制。 | 在「设置 → 语言」切换应用内语言；主屏幕名称由 iOS 的应用语言决定。静音影响声音，不影响横幅和角标。 |
| **110** | 当 iOS 仍允许后台运行时，原长连接恢复按服务端间隔发送业务心跳。 | 有新消息提示再拉取，不增加短链轮询，后台掉线也不重连。iOS 挂起应用后不保证继续收信。 |
| **109** | 聊天设置可切换普通／私密模式，支持通过 Face ID 销毁本机私密会话。 | 销毁会清除这台 iPhone 上该会话的私密数据与配对凭据，并切回普通模式；不会删除对方的副本。 |

### Build 145（2026-12-24）详细变更

- **上游同步（`agent-wechat` v4.14.0）与通话/VoIP：**
  - 同步 `rust/Cargo.lock`、`rust/Cargo.toml` 及底层协议 crate 至上游 `agent-wechat` v4.14.0。
  - 新增 1v1 高清 24fps 视频通话上行（`CallVideoSender.swift`、`call_video.rs`）、旧版 type-50 VoIP 语音来电适配（`call_voice/legacy.rs`、`call_notifications.rs`、`call_signaling.rs`、`WorkspaceCalls.swift`、`CallFeatureUI.swift`），并完善通话结果解析及好友专属/自定义铃声播放。
- **聊天部分引用回复与朋友圈新动态同步：**
  - 支持对文本与媒体消息进行部分文字引用回复（`ChatConversationUI.swift`、`message_projection.rs`、`text_send.rs`、`PictureModel.swift`、`StickerModel.swift`、`VideoModel.swift`、`VoiceModel.swift`）。
  - 接入朋友圈新动态提示与已读状态同步（`MomentsPanel.swift`、`DiscoverAndMeTabs.swift`、`WorkspaceNotifications.swift`）。
- **微信指数（`wxindex`）搜索与趋势 UI 修复：**
  - 修复微信指数搜索路由（`S1S_VERTICAL/22`、`VERTICAL/14`、`H5ExtTransfer` `mmpcwebsearch`）与 JSON 解析逻辑（忽略搜索 section 计数，支持 `subItems[0]` type `1058`、JSON 字符串数组与 `group_wxindex`），涉及 `ecosystem_ext.rs` 与 `OfficialAccountsAndSearchPanels.swift`。
- **小程序 WeUI 扩展库（`wxfa43a4a7041a84de`）修复：**
  - 修复扩展库识别、缓存属性刷新、双 profile 下载、`client_js_ext_info` 解析及分包脚本合成（`wechat-ext-miniprogram`、`MiniProgramJSAPIRouter.swift`），解决 `weui-miniprogram` 组件缺失与样式异常问题。
- **文档与风险提示：**
  - 在 `README.md` 与 `README.zh-CN.md` 顶部补充醒目的中英文风险提示与免责声明（非官方声明、账号风控风险、严禁滥用边界与责任自负）。

### Build 144（2026-12-21）详细变更

- **全仓内存泄露与 Jetsam OOM 深度治理：**
  - 新增 `BoundedRemoteImageFetcher`（流式字节上限 + `ImageIO` 缩略图下采样）、`MusicArtworkCache` 32 MiB 像素成本上限，以及 `XiaoeMeiShareExtension` 磁盘流式子采样与 36 MP 像素上限保护，避免大图触发扩展进程 120 MB Jetsam 强杀。
  - 在 Rust `protocol-bridge` 与 `wechat-ext-miniprogram` 将无界响应体读取统一改为分块限长读取，对 WebP 转码强制施加 `image::Limits`（`4096 × 4096` / `64 MiB`），并对局域网迁移语音及 `.wxapkg` 缓存读取施加字节上限与原子写失败临时文件清理。
- **后台任务断言、网络会话与音视频/文件句柄回收：**
  - 为 PiliPlus 后台视频下载补全单次幂等 `expirationHandler` 与任务世代令牌，后台配额到期时自动取消并保存为可 `Range` 续传的 `.paused` 状态，消除超时被 iOS `RunningBoard` 强杀进程的风险；修复 `FileHandle` 与旧 `URLSession` 泄露，收敛 DLNA 探测至私有局域网主机。
  - 为小程序 HTTP 与 WebSocket 会话补全弱委托代理与 `invalidateAndCancel()` 析构销毁；配对本地视频安全作用域访问；为 `CallDeviceAudio`、`VoiceCapture`、`HearingAidController` 补全 `deinit` 音频/识别管线回收，消除 `CallCaptureConverter` 早退抛错裸指针泄露。
- **异步取消竞态、多语种词条与 CI 自动发版：**
  - 修复睡眠定时器世代隔离与 `Task.sleep` 取消误触发问题；为扫码、视频抽帧与微信运动 `HKStatisticsQuery` 补全单次幂等续体守卫；更新本地化词条目录，并新增 `.github/workflows/release-ipa.yml` 自动构建未签名 IPA 发布至 GitHub Releases。

### Build 143（2026-12-18）详细变更

- **通话语音与 CallKit 修复：**
  - 对齐上游行为，通话进入 `.ready` 且双工音频启动后默认取消静音（含视频通话同步 `cameraPort.updateMic(true)`），不再在接通时默认静音。
  - 将 Rust `CAPTURE_CAPACITY` 从 `4` 提升至 `12`、`CallCaptureConverter.inputCapacity` 从 `4096` 提升至 `8192`，启用 `.allowBluetoothA2DP`、显式关闭硬件 VPIO 静音（`isVoiceProcessingInputMuted = false`），并支持 `AVAudioEngineConfigurationChange` 自动重建恢复。
  - 修复 CallKit `CXStartCallAction`/`CXAnswerCallAction` 会话配置、`provider(_:didActivate:)` 音频引擎恢复及 App 内 `requestAnswerCall` 状态同步，并将 `LocalCallKitCoordinator.enabled` 默认改为 `false`（可在设置中按需开启）。
- **通话恢复提示持久化：**
  - 在 `CallDeclineJournal` 新增 `acknowledgeInterrupted(now:)`，同一条异常/中断通话提示仅展示一次并持久化结案（同时保留防重放时间窗）；`requestCallEnd` 在 UI 已收起时仍完成终止回执落库。
- **视频号与看一看边下边播：**
  - 在 `protocol-bridge` 新增加密头部密钥流派生（`finder_prefix_keystream_info`）与视频缓存清理（`prune_finder_video_cache`），配合 `FinderVideoStreamLoader`（`AVAssetResourceLoaderDelegate`）实现视频号与看一看视频即点即播。
- **微信状态、服务通知、发票与小程序：**
  - 升级微信状态话题网格、发布器与历史加载（`TextStatusAndTingPanels.swift`）及个人资料刷新（`DiscoverAndMeTabs.swift`）。
  - 优化银行/服务推送模板摘要与 URL 投影（`message_projection.rs`）、发票抬头 KV 解析（`cat1_ext.rs`）、链接/公众号面板，以及小程序缺失路由时保留 query 参数回退到默认首页（`wxapkg.rs`、`launch.rs`）。

### Build 142（2026-12-18）详细变更

- **上游同步（4.10.1）与稳定性修复：**
  - 同步上游 `wechat-protocol`、`wechat-media` 与 `wechat-calls` 至 `4.10.1`（`c6e6c61e`），移植通话路由、正在输入状态提示、撤回后重新编辑与历史消息回填。
  - 修复应用启动闪退、输入框编辑触发闪退，以及 Release 模式下的栈帧压力问题。
- **聊天、媒体与已读状态：**
  - 聊天图片自动下载并加载清晰原图（不再长期停留在缩略图），修复从后台返回时图片/媒体重新退回待加载的问题。
  - 进入会话默认直达最新消息；新增**标为未读**（`StatusNotify`）；修复 SILK 语音播放与解码问题，优化媒体去重与流式读取；对照原生微信 IPA 补全各类 AppMsg/模板卡片解析。
- **通讯录、新的朋友与企业微信（OpenIM）：**
  - 完整适配**新的朋友**（查看、同意、拒绝、状态同步、添加通过后自动建立打招呼会话）。
  - 修复点击已添加好友进入资料页后快速闪回的问题，修复企业联系人资料解析，将 `openim_ext` 扩展至 18 个 OpenIM CGI。
- **支付与交易类通知：**
  - 对照原生微信适配**红包**、**转账**与**群收款（AA）**的接收、详情查询、状态更新及被领取/收款提醒。
- **从手机导入聊天记录：**
  - 基于 macOS 原生微信接收端协议实现局域网聊天记录导入（`chat_migration.rs`）及完整 UI，支持二维码解析、传输完成后自动导入并更新本地 SQLite 会话和聊天记录。
- **朋友圈、听一听、看一看与生态扩展：**
  - 修复朋友圈下拉刷新失败问题；对照官方微信 IPA 复刻完善**听一听**朋友推荐与音频页；新增**看一看（Top Story）**（`TopStoryPanel`）；基于 iOS 与 macOS 双端逆向大幅扩展 `cat1_ext` 与 `ecosystem_ext`（微信状态、视频号、全局搜索、微信运动、卡包、来电铃声、稍后提醒、批量撤回、深度备注、朋友权限、收货地址、发票抬头等）。
- **小程序、小游戏与内置小程序：**
  - 修复小程序「最近使用」重启应用后丢失的问题；优化大包下载与 CDN 回退、懒加载启动、`loadJsFiles` 动态脚本与 WebSocket 处理；修复小游戏 `UnityPlugin` / `qq-wxa-plugin` WebGL 首帧加载问题。
  - 新增两个中文版内置小程序：**寂静地球（Silent Earth）**与**更好生活指南（HowToLiveBetter）**。
- **PiliPlus 标签页与 iOS 系统扩展：**
  - 在底部导航栏完整移植 **PiliPlus**（B 站）原生 SwiftUI 客户端，支持视频/直播/番剧 PGC/专栏/动态/消息/历史/收藏/稍后再看/离线缓存/弹幕与列表搜索/SponsorBlock 空降助手/搜索/账号与全部适配设置项、全屏默认横屏且可切换方向，修复双倍速误触与下拉刷新问题，并支持配置可从最近会话选择的快速分享联系人分组、一键分享视频卡片到微信联系人或群聊。
  - 新增 `XiaoeMeiShareExtension`（系统分享扩展）与 `XiaoeMeiWidgetExtension`（iOS 桌面小组件）。

### Build 141（2026-12-14）详细变更

- **聊天与媒体：** 消息排队、发送和收到回执时，保留其他可见图片及表情的缓存。发送新附件不再刷新无关预览；撤回或删除仍会清除对应内容。
- **消息同步：** 待处理收件箱记录及已读任务改用 SQLite 独立表，持久化已读处理结果，按消息 ID 和时间戳去重，并支持并发冲突恢复。进入会话及停留期间收到新消息时自动标记已读。
- **登录与授权：** 对齐上游 4.7.2 的会话恢复与续期，防止旧会话覆盖钥匙串授权；区分断开连接、本机退出、微信退出和删除本机授权。扫码的可选局域网确认仅使用指定 Wi-Fi 地址并响应指定扫码设备。
- **通话：** 支持从符合条件的音频中断和耳机切换中恢复，恢复后麦克风保持静音。后台语音需主动开启，后台视频仍需系统画中画。
- **小程序：** 改善分包与页面脚本加载、底部标签切换、图片及图标显示和通知选择保留；扩展小游戏与云能力兼容。不同小程序仍受宿主接口与服务能力限制。
- **升级与验证：** 新版首次保存时可能迁移授权与待处理记录，旧版可能无法读取迁移后的数据。已通过媒体与 SQLite 定向离线回归，并在 iPhone 上安装开发版；未全面验证真实账号的在线流程。

### Build 112（2026-12-08）详细变更

- **内置鉴权微信网页查看器（`GetA8Key` + `WKWebView`）：**
  - 完整实现 5 条官方 `GetA8Key` 路由（`minor-geta8key`、`mp-geta8key`、`pay-geta8key`、`geta8key`、`3rd-geta8key`），注入桌面端微信 UA、重定向请求头补传与 `WeixinJSBridge` 兼容回退。
  - 将 `WeChatWebViewerCore` 设为聊天、朋友圈、本地收藏、云端收藏与合并转发记录的默认网页查看器，支持公众号文章页内点赞、评论与阅读，不再唤起外部浏览器。
- **聊天时间线流畅度与内存优化：**
  - 将聊天消息列表从 `ScrollView + LazyVStack` 重构为支持单元格复用的 `ConversationTimelineTableView`（`UITableView` + Diffable 数据源 + `UIHostingConfiguration` + 高度缓存 + 向上翻页锚点保持）。
  - 拆分输入草稿状态与 5 类内联媒体子视图，优化 `AutomaticMediaCache` / `MediaStillCache` 为 O(1) 淘汰，`DemoStore.exactUnread` 增加空队列快路径，头像图片后台异步解码（`preparingForDisplay()`）。
- **音乐卡片、听一听与朋友圈多类型：**
  - 新增聊天音乐卡片（subtype `3` / `76`）解析与发送、内置音频播放器与封面缓存。
  - 完善朋友圈多类型解析与发布（网页链接、公众号文章、视频号视频/直播、音乐、听一听、小程序、LiteApp 等 `contentStyle`）。
- **独立仓库架构与修复：**
  - 将小而美独立拆仓，协议扩展拆分到独立 crate（`wechat-ext-rpc`、`wechat-ext-moments`、`wechat-ext-payments`、`wechat-ext-favorites`、`wechat-ext-compat`），直接对齐上游 `thisnick/agent-wechat` `4.0.0`。
  - 修复表情库下载失败、并发媒体下载阻塞、媒体组展示以及朋友圈点赞/状态投影问题。

### 2026-12-03 详细变更

- **收藏与笔记（云端与本机）：**
  - 新增微信云端收藏全量分页同步（支持停止/续传与防循环）、按类型/日期/标签/关键词筛选、经典笔记摘要搜索、按需搜索已同步笔记正文（单次最多 12 条、不持久化正文）以及批量补全缺失标签/日期/摘要。
  - 支持独立图片、视频、短视频、文件原件与 SILK 语音的按需校验下载及播放/导出；支持查看云端收藏聊天记录（按原顺序展示、外链确认、按需读取直属媒体与文件原件）。
  - 支持带回读/同步删除校验与防重发保护的云端写入：新建文字/网页收藏、从聊天另存文字/网页/单聊原图原视频、单条与批量（2–10 条）删除和追加标签，以及云端笔记结构化编辑（段落增删改、行内链接编辑与增删、待办状态与文案、分割线、PDF、同账号位置卡，以及 HEIC/MOV 转 JPEG/MP4 兼容附件）。
  - 新增按账号隔离的**本机收藏**与**笔记草稿（仅本机）**，支持上传配置预检、预览确认后发布为云端笔记。
- **朋友圈：**
  - 新增「朋友圈」标签页，支持时间线浏览、下拉刷新/加载更多，以及基于 SQLite + 钥匙串密封保护的本机留存归档（500 条活跃窗口）。
  - 支持 9 宫格/展开全部、大图与本地 MP4 播放（可保存到相册、WXGF/GIF/WebP 渲染与 ISAAC64 解密）、公众号文章确认打开与视频号单视频解析播放。
  - 支持点赞/取消点赞、普通评论、删除本人评论与删除本人动态（保留本机副本并标注）；新增会话级发表器，支持纯文字、1–9 图或单视频发表，可选「仅自己」/「朋友」可见并带防重发锁定。
- **聊天、富文本、支付与拍一拍：**
  - 新增 Markdown（标题、列表、代码块、表格、引用）与 LaTeX 数学公式渲染。
  - 新增红包（领取/拆开/详情查询）与转账（查询/收款/退还）协议及交互面板，支持事件驱动的只读支付状态与签名密钥设置。
  - 新增**拍一拍**发送、解析与气泡抖动动画，以及聊天内**发送联系人名片**选择器。
  - 升级**合并转发聊天记录**面板，支持内联头像、缩略图、大图预览及视频/文件原件按需下载。
  - 优化已读边界判定（消息在前台可见满 250ms 才标记本机已读，屏幕外新消息在回到底部按钮展示未读数），支持保存聊天图片预览副本及输入框系统粘贴媒体。
- **表情库与通讯录：**
  - 重构聊天表情面板为网格化资产视图，支持收藏表情与已添加表情包切换、合并去重下载缓存、本地导入表情文件、收藏排序/删除与诊断。
  - 修复收藏表情分页，支持仅含不透明游标（opaque-only cursor）的响应。
  - 通讯录新增**联系人标签**浏览面板。
- **后台保活：**
  - `Info.plist` 新增 `processing` 与 `fetch` 后台模式，补充锁屏后台消息提示通知与低电量感知保活处理。

<img src="ios/App/Assets.xcassets/AppIcon.appiconset/AppIcon.png" width="112" alt="小而美图标：双聊天气泡和字母 L">

**一款用 SwiftUI 开发、由 iPhone 直接连接微信的独立聊天客户端。** 不需要 Mac、Hub 或桌面服务常驻。本项目不是腾讯或微信的官方产品。

## 已支持的功能

- **账号、登录与设备：** 使用另一台已登录微信的设备扫码登录（钥匙串保存授权）、可选局域网扫码确认、在线设备列表、跨端登录确认（`extdeviceloginconfirm*`）、个人资料修改（`profile_ext`）、扫一扫与个人二维码。
- **核心消息与本地 SQLite 存储：** 单聊、群聊、公众号、服务通知、文件传输助手；SQLite 收件箱、待发与已读队列持久化；已读状态同步（`StatusNotify`，250ms 可见判定）、**标为未读**、消息撤回与撤回重新编辑、批量撤回、稍后提醒（`MsgRemind`）、输入状态提示、引用回复、拍一拍、进入会话直达最新消息及本地聊天记录搜索。
- **富媒体与卡片消息：** 图片清晰原图自动下载与后台返回媒体状态保留；WXGF/HEVC/GIF/WebP 解码；SILK 语音录制、播放、导出与语音转文字；视频与文件收发；收藏与商店表情、自制表情工具；位置与实时位置共享；消息翻译与语种检测；Markdown 与数学公式渲染；合并转发聊天记录预览与原件下载；音乐/听一听卡片、链接/文章卡片、小程序卡片、视频号卡片及多种 AppMsg/模板卡片。
- **通讯录、群聊与企业微信（OpenIM）：** 搜索/添加/删除好友、新的朋友（查看、同意、拒绝、状态同步与通过后自动打招呼会话）、深度备注（描述、多电话、备注附图）、联系人标签、朋友权限（仅聊天/不让他看/不看他）、手机通讯录与雷达加朋友；完整群聊管理（群详情、公告、昵称、群二维码与撤销、入群审批、仅管理员改群名、群待办、特别关注、群接龙、面对面建群）；18 个 OpenIM 企业微信联系人与群聊 CGI。
- **朋友圈：** 时间线与个人相册浏览、增量同步、钥匙串密封保护的本地 SQLite 留存归档（保留已删除动态）、1–9 图/视频/WXGF 解密播放、发表（纯文字/图片/视频/链接/文章/视频号/音乐/听一听/小程序）、点赞、评论、删除、分组标签、共同回忆、BGM 与相册封面。
- **收藏与笔记（云端与本机）：** 云端收藏全量分页同步、按类型/日期/标签/摘要搜索、按需搜索笔记正文、校验下载原件、带回读校验的云端写入（文字/网页/聊天另存、单条与批量删除、标签、结构化云端笔记编辑与修订跟踪），以及本机隔离收藏和笔记草稿。
- **支付与交易通知：** 红包接收、详情查询与 `tenpay` 拆红包；转账查询、确认收款与退还；群收款（AA）详情查询（`newaaquerydetail`）；领取/收款/过期状态更新；我的红包封面、收货地址增删改查与智能解析、发票抬头。
- **小程序、小游戏与内置小程序：** 26 个小程序 CGI、`wxapkg` 解包/解密/缓存、基础库与分包/外部插件解析、WebView 宿主运行时与 JSAPI 路由、`wx.cloud.callFunction`、RTMP/视频/选择器/存储/网络 API、最近使用持久化、诊断日志、实验性 WebGL 小游戏运行时（`UnityPlugin`/`qq-wxa-plugin`），以及内置中文小程序**寂静地球**与**更好生活指南**。
- **微信生态模块：** 公众号聚合主页（`BizProfileV2`）与内置鉴权网页查看器（`GetA8Key`）、视频号（浏览/推荐流/搜索/点赞/评论/关注/收藏）、听一听（歌单/自建歌单/评论/星标/朋友推荐）、微信状态（查看/发布/点赞/统计）、看一看（Top Story）与搜一搜全局搜索、微信运动、只读卡包、微信来电铃声（`RingBack`）、订阅消息、群发助手与强提醒。
- **音视频通话：** 基于 `wechat-calls` 的 1 对 1 语音与视频通话、音频中断与耳机切换恢复（恢复后默认静音）、可选后台语音通话、iOS 视频画中画（PiP）。
- **局域网聊天记录导入：** 对齐 macOS 原生微信接收端协议，支持扫码解析、从手机微信局域网导入聊天记录并自动更新本地 SQLite 会话和消息。
- **PiliPlus 标签页与快捷分享：** 底部导航内置完整 SwiftUI 版 PiliPlus（首页、热门/排行、番剧 PGC、直播、专栏、动态、私信/系统通知、历史记录、收藏夹、稍后再看、离线缓存、弹幕列表/搜索、SponsorBlock 空降助手、全局搜索、登录与账号管理、完整设置项、默认横屏全屏播放），支持将视频卡片一键分享到微信联系人/群聊，并支持从最近会话中选择配置快速分享分组。
- **本机私密会话、多语言与系统扩展：** 两台小而美设备间可选的端侧加密私密会话（支持 Face ID 销毁本机数据）、简体中文 / English / 跟随系统切换、`XiaoeMeiShareExtension`（系统分享面板扩展）与 `XiaoeMeiWidgetExtension`（桌面小组件）。

## 当前缺口与部分支持

- **Android 与 iOS 功能及实现深度差异：** 双端均复用同一套 Rust 协议核心；Android 已在源码层接入通话/彩铃/画中画/听障助听外围、朋友圈富内容发表与 Keystore 密封留存归档、视频号/看一看前缀实时解密边下边播，以及 PiliPlus 核心播放/离线缓存/DLNA/弹幕/睡眠定时/专栏等能力；**除 2026-12-21 M26 真机 instrument 快照（61 套 734 项，仅覆盖当时提交）外，这些能力尚未完成当前 HEAD 的真机与在线账号验收**（2026-12-26 集成分支 `feat/android-parity-integration` 合入 Track 1–3 并完成第二轮评审修复后仅完成宿主验证：Rust `cargo test --workspace` 811 项、Android 宿主单测 1,417 项、`assembleDebug` 成功（debug APK 99,635,359 B）、`assembleRelease` 成功（unsigned release APK 87,634,192 B）与 `compileDebugAndroidTestKotlin` 成功；没有新的真机 instrument，也没有在线端到端验收）。当前仍存在的实现深度差异主要集中在：
  - *小程序宿主运行时：* iOS 采用完整的 Service 逻辑层 + Page 渲染层双运行时，涵盖原生组件覆盖层、相机/RTMP 直播推流、地图扩展、OffscreenCanvas/Worker 及全套 `wx.cloud`；Android 采用单 WebView 轻量宿主，已覆盖基础本地 JSAPI（含同步 `getSystemInfoSync`/storage API 与 JSON 类型保持）、页面栈、原生手机号授权弹窗、`wx.cloud`（基于 `operateWXData` 的云函数/云数据库 CRUD/临时文件 URL，**无实时 Watch**）、BLE 蓝牙主模式 GATT、定位、媒体选择与弹窗桥接；**寂静地球（3 文件）与更好生活指南（52 文件）已由 Track 3 打包为本地离线资产（3,248,875 B 未压缩、APK 内 1,547,512 B，`https://appassets.androidplatform.net/miniprogram/` 安全域）**，网页版仅作显式降级，运行时小程序拒绝读取内置离线资产，路径严格 UTF-8 解码，错误重试前销毁旧 WebView，4 类不支持能力（WebGL 小游戏、RTMP 推流、原生地图覆盖层、云数据库实时 Watch）已做显式降级；仍缺双线程逻辑/渲染隔离、WebGL 小游戏宿主、RTMP 直播推流与地图/相机原生组件覆盖层。
  - *PiliPlus 协议深度：* 双端均已覆盖推荐、番剧、动态、私信、搜索、登录、Protobuf 分段与 Canvas 弹幕、直播间 WebSocket 实时弹幕、SponsorBlock 空降助手、睡眠定时、原生专栏阅读、带后台保活通知的 HTTP `Range` 断点续传离线缓存与局域网 DLNA 投屏；**Android Track 2 已将可达播放内核升级为 Media3/ExoPlayer 1.5.1：B 站 DASH 直链分轨（`.m4s` 等）以 `ProgressiveMediaSource` 分别承载再经 `MergingMediaSource` 合并，不把分片直链当 MPD；只有真 `.mpd` 才使用 `DashMediaSource`，且不宣称支持 B 站 MPD 清单。`durl`/`streamUrl` 始终保留为失败回退，视频页展示 `onError` 并可重试/网页播放；直播 HLS/FLV 显式分类，直播弹幕动画窗口取 `danmakuSpeed*1000`；可达的手势/省流开关分别驱动播放器触摸隐藏超时与 ≤480P 低带宽选择。HTTP 媒体/数据源已禁用跨协议重定向（Cookie/Referer 不随 https→http 降级），旧 PiliPlus API 仅跟随经校验的 HTTPS 重定向且跨源剥离 Cookie；新 PiliPrefs 默认清晰度统一到 `pili_player_default_qn` 并迁移旧 `default_qn`；持久化设置覆盖播放器/弹幕/手势/省流，倍速与睡眠定时为会话内内存态。** 可达搜索为旧四页签（视频/直播/番剧/专栏）固定第 1 页非 WBI endpoint；**六页签分页 WBI 搜索与新高阶设置页位于不可达新栈（D0）；新旧两套 PiliPlus 子系统未在本轮合并（L14 后续）**。协议层决定不引入 gRPC（REST+JSON/轻量 Protobuf 弹幕读取器覆盖核心体验，评论翻译/搜索留后续）；iOS 版额外提供 HTTP/2 gRPC 扩展接口。
- **Android 集成分支（2026-12-26）：** Track 1 已补齐 Rust→Android JNI 桥接/包装（朋友圈流式媒体下载并在落地后独立重算 `sha256` 比对回执、push wake、deferred 重投影、直连路由接口、视频流详情 + signal refcount）、新增 Build 144 有界远程图片缓存（默认 24 MiB / 128 项 / 单图 8 MiB；重定向手动逐跳跟随并逐跳校验 HTTPS/主机，连续零读保护）、删除 0 引用遗留 `calls/`、`payments/`、`notify/` 包并加入 `.github/workflows/release-android-apk.yml`（第二轮已拆分为只读 build 与受控 publish job、输入经 env 校验、Actions 固定 SHA；未在远端运行）；`web/` 与 `webview/` 双轨保留，`scanner/` 未合并新 UI 接线。按 owner 安全回退，Track 1 新增 `setPushWake`/`releasePushWake`/`reprojectDeferred`/`prepareDirectProfile`/`isDirectProfile`/`openVideoStream` 保持仅 JNI/RustSession 包装、无生产调用点（D0），未接入 `InboxController`/`AccountConnectionPanels`；原生 wake 注册表加互斥、视频流错误缓冲清空并补 NUL。Track 3 补齐离线小程序、端侧中文 OCR（`com.google.mlkit:text-recognition-chinese:16.0.1`，未压缩约 13.0 MiB / APK 内压缩 12.42 MiB）+ 一键翻译、MediaStore/SAF 批量导出：聊天图片长按 OCR 本地优先、本地不可用/失败/超时明确提示并允许用户显式远程 `ocr_image` 降级，设置页「图片 OCR 与翻译」可达 `TranslatePanel`，OCR 位图替换/清除/dispose 回收、超时/取消关闭 ML Kit recognizer、EXIF OOM 明确失败提示；于 `ChatScreen` 调用点补传 `readFile` 启用 SAF 普通文件流式导出，并补 Android 8/9 存储权限/SAF 降级、`IS_PENDING` update 校验、早取消兜底、清理失败记录与无媒体租约时隐藏音视频候选/禁用相册模式（仅 SAF 文件导出）。基线 `dev2ios @ 2c755576` 的 3 文件 5 处编译错误与 `MiniProgramRuntimeTest` 编译阻塞已在集成分支修复。后续事项包括远程图片缓存 singleflight（可选）、PiliPlus 新旧两套子系统收敛、第三方内置资产 LICENSE/署名、硬编码中文 i18n、NotificationCenter 提醒策略等价测试与更广的真机/P0-P1 覆盖。以上均为源码接入（D1/D2）与宿主验证，所有在线验收框保持未勾选，详细证据见 [`docs/android/PARITY.md`](docs/android/PARITY.md)。
- **200+ 双端逆向 CGI 的在线集成测试与多账号实测覆盖：** 仓库已具备较扎实的离线协议与状态机单测基线（覆盖 Rust workspace、Android 主机单测与真机插桩用例及 iOS 离线检查套件），但仍缺乏针对真实微信在线网关的自动化集成测试，以及跨账号类型、风控态与地区的全量实测（尤其是 `cat1_ext`、`ecosystem_ext` 云端写入、朋友圈发帖边界、收藏云端写入与 OpenIM 变更操作）。
- **复杂小程序与重度小游戏兼容性：** 在 **iOS 双运行时宿主**上，采用 **Skyline** 原生渲染的生产级小程序、复杂异步分包与动态外部插件脚本（`loadJsFiles`）、云函数长轮询及重度 Unity/WebGL 小游戏，在宿主 API 与渲染边界上与官方微信仍有兼容性缺口；在 **Android 单 WebView 宿主**上，则存在更早一层边界，尚不支持双线程逻辑/渲染隔离、WebGL 小游戏宿主、云数据库实时 Watch 以及 RTMP 直播推流与原生地图覆盖层组件。
- **聊天记录迁移范围：** **iOS** 已支持从手机微信单向导入并更新本地 SQLite；**Android 当前可达入口 `ChatMigrationScreen` 只接入二维码解析、启动/轮询/取消与局域网接收端传输 UI，`poll` 返回的 messages/mediaImports 尚未消费并写入 MessageStore/媒体缓存**。冷门附件/特殊 AppMsg 记录格式及异常断点续传场景仍需更多真机验证。
- **企业微信（OpenIM）与生态细节对齐：** 部分 OpenIM 好友同意/同步边界情况、听一听朋友推荐细节以及少见原生模板卡片解析与官方微信仍有局部差异。
- **支付仅覆盖接收与查询：** 红包、转账、群收款目前仅支持接收、查询、拆开/收款/退还（附本地防重放保护）及状态通知，不涵盖主动发钱操作。
- **移动端后台运行与离线推送限制（iOS & Android）：** 双端均无法接入腾讯官方系统推送通道。**iOS 端**不持有腾讯官方 APNs / PushKit 推送证书，仅在系统挂起应用前的存活窗口维持原连接心跳；**Android 端**同样没有微信官方 FCM 或厂商系统级离线推送（MiPush / HMS / OPPO / vivo Push），后台收信需用户在「设置 → 通知与后台」主动开启 `dataSync` 前台保活服务（约 15 秒被动心跳），且应用离开前台/锁屏时仍可能暂停会话；若进程被系统省电策略或后台清理终止，无法离线收信，需重开应用同步追平。

## 未支持的功能

- **主动资金转出与钱包/银行卡管理：** 不支持主动发红包、主动发起转账、发起群收款、商户扫码付款，以及微信支付钱包余额、银行卡管理或受生物认证/风控签名保护的 Tenpay 资金写操作。
- **多人/群组 VoIP 音视频通话：** iOS 仅支持 1 对 1 通话，不支持群语音与群视频通话；Android 源码已接入 `create_conference`/`join_conference` 与会议视频栅格，但尚未完成双真机/在线验收，暂不列为稳定支持功能。
- **视频号发布与开播：** 不支持发布视频号动态或发起视频号直播（仅支持浏览与互动）。
- **账号注册与高敏安全管理：** 不支持新号注册、改密、解封、实名认证与高风险账号申诉找回。
- **官方通道系统级离线推送（APNs / PushKit / 微信 FCM / 厂商推送）：** 不支持应用被系统终止或彻底挂起后的腾讯官方通道离线推送提醒。
- **从微信服务器直接补拉多年全量云端历史消息：** 未经手机/桌面端迁移时，无法直接从腾讯服务器自动回溯全部历史记录。
- **双向备份还原与冷门 LBS 社交：** 不支持从小而美反向导出聊天记录备份到手机/PC 微信，不支持附近的人、摇一摇、漂流瓶等功能。
- **App Store / TestFlight 分发：** 仅提供源码构建与未签名 IPA，需使用个人或企业 Apple 证书重签名后安装。

## 在 Mac 上构建

1. 安装 Xcode 和 Rustup，使用 [`rust-toolchain.toml`](rust-toolchain.toml) 指定的 Rust 版本，并添加 `aarch64-apple-ios` 目标。
2. 打开 [`ios/XiaoeMei.xcodeproj`](ios/XiaoeMei.xcodeproj)，选中 **XiaoeMei** scheme，选择自己的签名团队和 iPhone。内部产品名和包标识保持不变，覆盖升级时保留本机数据。
3. 在设备上构建。标准构建不需要打包账号凭据；只想离线预览或测试时，可用 **OfflineUI** 测试配置。

开发架构说明与协议细节见 [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md)。Android 移植版位于 [`android/`](android/README.md)，复用同一套 Rust 协议核心。

## 致谢

感谢直接上游 [teest114514/agent-wechat-alpha](https://github.com/teest114514/agent-wechat-alpha) 和原始上游 [thisnick/agent-wechat](https://github.com/thisnick/agent-wechat)，以及两边所有贡献者。小而美复用上游的 Rust 协议和媒体代码，也受益于上游客户端实现和持续修复。

[MIT 许可证](LICENSE)
