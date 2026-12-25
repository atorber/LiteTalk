# Android vs iOS 功能与 UI 交互对齐 TODO List

> 基于 `ios/`、`android/` 与 `rust/crates/protocol-bridge/` 代码库逐项对比生成。按优先级分批推进，每完成一项即标记 `[x]` 并注明改动范围。

---

## Batch 1 — P0 隐性断点修复与基础能力打通

- [x] **来电接听链路打通**：`CallController.handleSyncCallEvents` + `InboxController.onCallEvents` + `WorkspaceShell` 绑定，处理 `sync` 页的 `callEvents`（`voice`/`video` 弹来电振铃与通知、`cancelled` 自动撤销）。
- [x] **「新的朋友」入站好友申请数据源接入**：`MessageStore.applyPage` 持久化 `friendRequests` 并暴露 `friendRequests()`/`removeFriendRequest()`；`InboxController` → `WorkspaceShell` → `ContactsScreen` 贯通真实数据与底部/顶部红点角标，处理后自动移除。
- [x] **联系人拼音首字母检索**：`jni_bridge.c` + `XmNative.contactSearchInitials` 桥接 Rust `xm_contact_search_initials`，接入 `ContactsModel.ContactRow.matches` 支持首字母缩写搜索。
- [x] **双向「对方正在输入…」提示**：`InboxController.pollRemoteTyping` 消费 `take_typing_pushes`（10s TTL + 来新消息即时清除），`ChatScreen` 顶部栏实时显示“对方正在输入…”。
- [x] **单聊/群聊已有 JNI 能力接通 UI**：
  - [x] 发送原画视频（`UploadPushNative.sendOriginalVideo`）接入 `RustSession` / `InboxController` / `MediaUploadController` / `ChatComposerTray`（同时修复压缩视频 `videoControl` 补齐真实 `seconds`）
  - [x] 表情商店整包下载（`UploadPushNative.downloadStickerPack`）与自制表情入库（`savePreparedSticker`）接入 `StickerPickerTray`
- [x] **合并转发记录媒体与头像加载**：`RichMessagePanels.ForwardedRecordDialog` 接入 `load_forwarded_avatar` 渲染嵌套头像，接入 `load_forwarded_media` 加载内嵌图片预览与附件。

---

## Batch 2 — P0 朋友圈 / 收藏媒体下载与本地媒体磁盘缓存

- [x] **朋友圈图片、视频与评论媒体查看**：
  - [x] JNI 桥接 `xm_session_fetch_moments_into`（同步预桥接 `xm_session_fetch_favorite_into` 与 `xm_session_fetch_channels_into`，位于 `media_bridge.c` + `MediaNative.kt`）
  - [x] 在 `MomentsModel` / `MomentsScreen` 中解析 `media` 数组，展示九宫格缩略图、点击大图预览/视频播放与评论图片展示，移除所有“当前版本暂不可查看”占位
- [x] **云端收藏附件媒体下载与渲染**：
  - [x] JNI 桥接 `xm_session_fetch_favorite_into`（`media_bridge.c` + `MediaNative.FAVORITE` + `InboxController.fetchFavoriteMedia`）
  - [x] 在 `CloudFavoritesScreen` 详情页渲染收藏的图片、语音、视频与文件附件（支持缩略图、全屏查看、`VideoView` 播放与缓存落盘）
- [x] **账号隔离的媒体磁盘缓存层 + 启用自动下载预取**：
  - [x] 新增 `storage/AccountMediaCache.kt` 实现按账号隔离（`0700`/`0600`）、有容量/条目上限（128 MiB / 512 项 LRU）的磁盘缓存，接入 `MediaReader` / `MessageFileReader` / `InboxController`
  - [x] 将 `InboxController.PREFETCH_ENABLED` 设为 `true` 并写入缓存，同步更新 `SettingsScreen` 自动下载策略说明
- [x] **同步链路升级为事件驱动推送**：`InboxController.restore()` 接入 `start_push`、`foreground_sync`（不支持时降级 `sync`）、`takePushEvents`/`drainPush` 400ms 事件驱动等待与 25s `foreground_heartbeat`。

---

## Batch 3 — UI 与核心交互对齐（聊天 / 消息列表 / 通讯录）

- [x] **语音录制改版为「按住说话 / 上滑取消」**：`MediaUploadController.VoicePcmRecorder` 输出实时 RMS 音量，`ChatComposerTray.VoiceRecorderTray` 重构为按住说话 / 上滑 64dp 取消手势 + 触感反馈 + 9 柱实时波形，保留点击录音无障碍切换模式。
- [x] **消息列表会话行支持左滑操作 + 标为未读 + 隐藏/删除会话**：`WorkspacePreferences` + `InboxController` 支持本机隐藏会话（来新消息自动重新显示）与手动标为未读；`ConversationRow` 新增左滑快捷按钮（置顶 / 标为已读未读 / 免打扰 / 隐藏）并同步到长按菜单。
- [x] **单聊顶部补齐「聊天详情 `···`」入口**：`ChatScreen` 单聊顶部新增 `···` 详情弹窗，支持查看联系人资料、**会话内搜索聊天记录（点击跳转高亮）**、置顶/免打扰开关与会话媒体快捷预览入口。
- [x] **聊天页体验细节对齐**：
  - [x] 图片发送支持多选批量发图（`GetMultipleContents`，单次最多 9 张并带进度反馈）
  - [x] 朋友圈发视频读取真实视频时长（`MediaMetadataRetriever`，去除硬编码 `10` 秒）
  - [x] 聊天卡片与快捷交互补齐：长按菜单接入撤回拍一拍（`recall_pat`）、富卡片展开（`expand_card`）、多图相册组（`media_group_info`）、从名片直接加好友（`prepare_card_friend` → `send_friend_request`）
  - [x] 双击文本气泡全屏阅读（`MessageBubble.onDoubleClick` + `FullscreenTextReaderDialog`，同时在长按菜单提供「全屏阅读」入口）
- [x] **通讯录顶部布局对齐**：`ContactsScreen` 精简顶部栏为「添加朋友 / 刷新」，并将「新的朋友（带红点） / 群聊与发起群聊 / 联系人标签」收纳为列表顶部固定分组入口行。

---

## Batch 4 — P1 进阶聊天工具、扫码、位置、资料与设置对齐

- [x] **真实相机「扫一扫」**：新增 `discover/QrScannerScreen.kt`（Camera2 实时预览 + ZXing 二维码/条码解码 + 相册选图识码 + 链接/名片解析），已接入发现页、消息页顶部快捷菜单与 `WorkspaceShell`。
- [x] **会话媒体库（Conversation Media Shelf）**：新增 `chat/ConversationToolsPanels.kt` 的 `ConversationMediaShelfDialog`（按图片 / 视频 / 文件 / 链接 / 日期分组浏览），接入 `ChatScreen` 单聊/群聊信息弹窗。
- [x] **聊天记录/媒体批量导出与一键存相册**：`ConversationToolsPanels.kt` 实现 `BatchExportDialog`（导出文本/媒体清单）与 `MediaStore` 一键保存至系统相册，并接入 `ChatScreen` 多选工具栏。
- [x] **`@我` 提及历史快速跳转**：`ConversationToolsPanels.kt` 实现 `MentionHistoryDialog`，检索群聊中提及本人的消息并一键滚动跳转高亮。
- [x] **图片 OCR 文字识别**：`RichMessagePanels.kt` + `ChatScreen.kt` 接入图片文字识别/提取流程与一键复制/转发。
- [x] **个人资料编辑与多端在线设备管理**：新增 `settings/ProfileDevicesPanels.kt`，支持 `own_account_nickname` / `get_own_profile` / `mod_own_profile` / `mod_pat_suffix` / `upload_hd_head_img` 资料与头像编辑，以及 `get_online_info` + `ext_device_action`（锁定/静音/下线）多端设备管理，接入「我」与「账号与连接」。
- [x] **实时位置共享与地图选点**：新增 `chat/LocationToolsPanels.kt`（`LocationManager` + `get_poi_list` + Canvas 坐标网格选点 + `track_room_enter`/`refresh`/`exit` 实时位置共享 + `LocationViewerDialog` 外部地图导航），接入聊天 `+` 面板（`send_location`）、聊天位置气泡点击与朋友圈真实经纬度选点。
- [x] **云笔记富媒体块编辑器**：`CloudNoteEditorScreen.kt` + `CloudFavoritesScreen.kt` + `InboxController.uploadFavoriteNote` 支持插入图片、视频、文件、语音（PCM→WAV）与位置块，通过 `0600` 临时文件 + SHA-256 + 缩略图 FD 数组对接 Rust `favorite_notes.rs`。
- [x] **外观与多任务设置对齐**：`AppPreferences.kt` + `SettingsScreen.kt` + `ChatScreen.kt` + `WorkspaceShell.kt` 支持聊天壁纸预设、气泡样式圆角与实时预览、全局网页/小程序浮窗最小化胶囊；「开发者自检」已由 `BuildConfig.DEBUG` 门控仅调试版可见。

---

## Batch 5 — P1/P2 多人通话、系统集成与生态子模块深化

- [x] **多人音视频会议通话**：`call_bridge.c` + `CallNative.kt` + `RustSession.kt` + `InboxController.kt` + `CallController.kt` + `CallScreen.kt` + `WorkspaceShell.kt` 完整桥接 `xm_session_take_conference_video` 等 7 个群视频 FFI、`xm_call_audio_preview_new`、`create_conference`/`join_conference` 与 `call_diagnostics`，支持群聊发起/加入音视频会议、参会人画面切换条与实时通话诊断。
- [x] **联系人增量同步**：`WorkspacePreferences.kt` 持久化 `contact_cursor`，`InboxController.kt` 接入 `conversation_contacts`、`contact_changes` 与 `contact_change_lookup` 增量更新目录名称缓存。
- [x] **系统级集成**：
  - [x] `AndroidManifest.xml` + `MainActivity.kt` + `WorkspaceShell.kt` 注册并消费 `ACTION_SEND` / `ACTION_SEND_MULTIPLE` 系统分享接收 Intent，弹窗选择联系人/群聊直接发送文本、图片与文件
  - [x] 新增 `widget/LiteTalkAppWidgetProvider.kt`、`res/layout/widget_litetalk_inbox.xml`、`res/xml/litetalk_widget_info.xml` 实现桌面未读消息与快捷会话小组件（支持点击直达对应会话）
- [x] **发现页生态深化**：
  - [x] 视频号接入 `InboxController.fetchChannelsMedia`（`MediaNative.CHANNELS` / `xm_session_fetch_channels_into`）与 `fetchChannelsCover`（`channels_cover`），`FinderScreen` 升级双击暂停/播放、左右滑动快进退 HUD 与多倍速播放控制
  - [x] 新增 `discover/TingPlaybackService.kt` 前台媒体服务（`FOREGROUND_SERVICE_MEDIA_PLAYBACK`）与通知栏播控，`TingScreen` 接入后台持续播放状态同步
  - [x] 发现页补齐「扫一扫」、「附近的人」（定位 + `lbs_find_nearby`）与「摇一摇」（加速度传感器 + `shake_match`）入口
- [x] **小程序运行时增强**：`MiniProgramRuntime.kt` + `MiniProgramScreen.kt` 接入 `miniprogram_attr_lookup` 与 `miniprogram_attr_batch`，补齐多页路由栈（`navigateTo`/`redirectTo`/`navigateBack`/`reLaunch`/`switchTab`）与原生 JSAPI 桥接（`getSystemInfo`、`setNavigationBarTitle`、`showToast`、`Storage`、剪贴板）。
- [x] **PiliPlus（B 站 Tab）深化**：`PiliPlusApi.kt` + `PiliPlusTabScreen.kt` 升级多轨道同步滚动 Canvas 原生弹幕引擎、扫码 + SESSDATA/Cookie 登录态管理、动态 / 私信 / 番剧分区与完整播放/弹幕设置面板。

---

## Batch 6 — Build 145（`agent-wechat` v4.14.0）对齐

> 基于合并提交 `dbd8b0cf`（含上游 `26e515ec` / `b983a537`）与 `android/app/src/main/cpp/*.c` 符号核查生成。当前 Android 引用的全部 Rust FFI 符号均已存在，无断链风险；新增 JSON 字段（`partial_text`、`quote_body`、`quote_partial_text`、`is_sender`）均带 `#[serde(default)]`，保持向后兼容。

- [x] **部分文字引用回复（文本与媒体，含入站展示与全媒体出站）**：已在 `MessageActionState.kt`、`ChatActionRequests.kt`、`MediaUploadController.kt`、`MediaSendRequests.kt`、`InboxController.kt` 与 `ChatComposerTray.kt` 透传 `partial_text` / `quote_body` / `quote_partial_text`（覆盖文本、图片/原图、视频/原画视频、语音与表情）；`MessageContent.kt` 补齐入站 `embeddedQuote.partialText`（含前后截断省略号）展示；`MessageActionSheet.kt` 与 `ChatScreen.kt` 新增「引用部分文字」入口、`PartialQuotePickerDialog`（已补全 `AlertDialog`/`TextButton` 导入）与 `PendingQuoteBar` 部分引用提示（对齐 iOS `ChatConversationUI.swift` 与 Rust `text_send.rs` / `session_ffi.rs`）。
- [x] **1v1 高清 24fps 视频上行 & 旧版 type-50 VoIP 语音来电**：`CallVideoEngine.kt` 仅对 1v1 直连通话（`hd = !active.isConference`）启用 `720×1280 @ 24fps / 1.1 Mbps` 上行编码（群会议与回退路径保持 `480×640 @ 15fps / 450 kbps`，对齐 Rust `call_video.rs` 与 iOS `CallVideoSender.swift` 的 `hdDirect`）；旧版 type-50 VoIP 语音来电由 Rust `call_voice/legacy.rs` 与 `call_notifications.rs` 统一投递为 `voice` 事件，已复用 `CallController.handleSyncCallEvents` 接听链路。
- [x] **好友专属 / 自定义彩铃（RingBack）**：新增 `call/RingBackManager.kt` 并接入 `CallController.kt`（含 `close()` 释放），使用 `{"action":"mobile_feature","feature":"ringback_action","params":...}` 信封、`op = "my"` / `"friends"` 分页与 `cat1_ext.rs` camelCase 字段（`ringId` / `audioUrl` / `friendUsername` / `startTs` / `endTs`），支持账号隔离持久化缓存、好友专属彩铃优先匹配、`MediaPlayer` 区间循环播放与系统默认铃声降级，来电接听/取消/结束自动停铃（对齐 iOS `WorkspaceNotifications.swift`）。
- [x] **朋友圈新动态提示与已读同步**：新增 `moments/MomentsFeedReadState.kt`（按账号持久化 `feedReadThrough`、`latestFriendPostTime`、`hasUnreadFriendFeed` 与 `reconcileRemoteFeedRead`），在 `DiscoverEcosystemScreens.kt`（补全 `ownAccount` / `LocalContext` 与 `loadForAccount`）朋友圈入口展示红点指示；在 `MomentsScreen.kt`（补全 `LocalContext`）加载到快照后记录好友动态并推进 `max(maxFriend, nowSec)` 已读边界；在 `InboxController.kt` 同步页中消费 `momentFeedRead` 对齐跨端已读，并在收到 `momentsPending` 时后台刷新检测新好友动态（对齐 iOS `MomentsPanel.swift` / `DiscoverAndMeTabs.swift` / `NativeWorkspace.swift`）。
- [x] **微信指数（`wxindex`）与小程序 WeUI 扩展库复核**：确认 Rust 侧 `ecosystem_ext.rs` 与 `wechat-ext-miniprogram` 修复已共享；Android `GlobalSearchRows.kt` 已具备 `kind == "wxindex" || item.indexValue != null || item.indexSeries.isNotEmpty()` 识别与 `WxIndexResultCard` 渲染；小程序侧注记：iOS `MiniProgramJSAPIRouter.swift` 新增 `openBusinessView(businessType == "weappGetPhoneNumber")` 回退原生取号及 `parentAppId` 回退 `metadata.appId`，Android 轻量 `MiniProgramRuntime.kt` 暂未包含双运行时 `openBusinessView` / `openEmbeddedMiniProgram` 路由，后续按需补齐。
- [x] **评估 `f46f011b` 精简模块（已完成盘点，暂不盲目回滚 1.6 万行）**：以下模块目前仅保留数据/请求/存储层，缺少与 iOS 对应的独立 UI 面板，后续按业务优先级决定恢复或收口（已于 Batch 7 按需恢复并接线核心面板）：
  - `topstory/`（缺 `TopStoryPanel`、`TopStorySheets`，保留 12 个 Model/Requests/Store 文件）
  - `emojistore/` / `stickers/`（缺 `EmojiStorePanel`、`StickerHost`、`StickerPanels`，保留 9 个数据/日志/流程文件）
  - `search/`（缺 `GlobalSearchLanding`、`GlobalSearchPanel`，保留 `GlobalSearchModel/Controller/Rows`、`MessageSearchScreen`）
  - `services/`（缺 `CareQuickCallPanel`、`InvoiceTitlesPanel`、`MeServicesPanel`，保留 `RedPacketCoversPanel`、`SubscribeMsgPanel` 及数据层）
  - `moments/` / `favorites/`（缺 `MomentsInteractions*`、`MomentsMediaViews`、`MomentsRetention*`、`LocalFavoritesScreen`、`ChatRecordFavoriteDialog`、`FavoriteManagePanels`）
  - `privatechat/`（已删除 `PrivateConversation*`、`PrivateKeyStore`、`PrivateVault`，保留 `PrivateChatScreen` / `PrivateMessageCodec` / `PrivateMessageVault` 且已完成 Swift JSON 转义互通修复）

---

## Batch 7 — 二级 UI 面板恢复接线与小程序路由补齐

- [x] **`services/` 服务中心面板恢复与接线**：恢复 `MeServicesPanel.kt`、`CareQuickCallPanel.kt`（支持直接触发 `CallController.startOutgoingCall`）与 `InvoiceTitlesPanel.kt`，协同既有 `RedPacketCoversPanel.kt`、`SubscribeMsgPanel.kt` 与 `CardAndWeRunPanel.kt`，通过「我 → 更多微信服务」接入 `DiscoverEcosystemScreens.kt` / `WorkspaceShell.kt`。
- [x] **表情商店与本地表情桥接恢复接线**：恢复 `stickers/StickerHost.kt`（桥接至当前 `UploadPushNative`）与 `emojistore/EmojiStorePanel.kt`；接入「我 → 表情商店」，并在 `ChatComposerTray.kt` 的 `StickerPickerTray` 接入 `EmojiStoreLibrary` 已安装专辑与「商店」全屏弹窗入口。
- [x] **本机收藏、聊天记录存本机与云端标签目录管理**：恢复 `favorites/local/LocalFavoritesScreen.kt`、`favorites/local/ChatRecordFavoriteDialog.kt` 与 `favorites/FavoriteManagePanels.kt`（移除已废弃的 `FavoriteCreator` 旧函数）；接入「我 → 本机收藏与草稿」、聊天多选底栏「存本机」，以及 `CloudFavoritesScreen.kt` 顶栏「标签目录管理」按钮。
- [x] **看一看与搜一搜完整面板恢复接线**：恢复 `search/GlobalSearchLanding.kt`、`search/GlobalSearchPanel.kt`、`topstory/TopStorySheets.kt` 与 `topstory/TopStoryPanel.kt`，并在 `DiscoverEcosystemScreens.kt` 将 `DiscoverSubRoute.TopStory` / `DiscoverSubRoute.GlobalSearch` 切换至完整面板。
- [x] **小程序子小程序栈、`referrerInfo` 与 `openBusinessView` 路由**：在 `MiniProgramRuntime.kt` 新增 `referrerAppId` / `referrerExtraData`（`referrerInfo`）及 Build 145 同款 `weappGetPhoneNumber` 回退逻辑；在 `MiniProgramScreen.kt` 维护最多 5 层 `launchStack`，实现 `navigateToMiniProgram`、`openEmbeddedMiniProgram`、`navigateBackMiniProgram`、`openBusinessView`（含 `queryString` 拼接）与返回手势逐层出栈。
