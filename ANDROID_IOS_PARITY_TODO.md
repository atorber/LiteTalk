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

- [ ] **真实相机「扫一扫」**：集成相机扫码能力（CameraX + 条码识别）并挂入发现页与消息页快捷入口。
- [ ] **会话媒体库（Conversation Media Shelf）**：按图片 / 视频 / 文件 / 链接 / 日期分类浏览单个会话的媒体资产。
- [ ] **聊天记录/媒体批量导出与一键存相册**（对齐 iOS `BatchExportPanel` / `PhotosMediaExport`）。
- [ ] **`@我` 提及历史快速跳转**（对齐 iOS `LocalMentionHistory`）。
- [ ] **图片 OCR 文字识别**（本地文字识别接入 `MessageTranslateOcrDialog`）。
- [ ] **个人资料编辑与多端在线设备管理**：支持修改本人昵称（`own_account_nickname`）及在线设备查看/下线管理。
- [ ] **实时位置共享与地图选点**：补齐发位置卡片、朋友圈真实经纬度选点与位置查看。
- [ ] **云笔记富媒体块编辑器**：支持在 `CloudNoteEditorScreen` 插入图片、语音、文件与位置附件（替换 `fds = null`）。
- [ ] **外观与多任务设置对齐**：支持聊天壁纸预设、更细致气泡/主题配置与全局浮窗切换；生产模式下隐藏/收拢「开发者自检」。

---

## Batch 5 — P1/P2 多人通话、系统集成与生态子模块深化

- [ ] **多人音视频会议通话**：桥接 `xm_session_take_conference_video` 等 7 个群视频 FFI、`xm_call_audio_preview_new` 与 `call_diagnostics`，补齐群聊音视频通话 UI。
- [ ] **联系人增量同步**：接入 `contact_changes` / `contact_change_lookup` / `conversation_contacts`。
- [ ] **系统级集成**：
  - [ ] `AndroidManifest.xml` 注册 `ACTION_SEND` / `ACTION_SEND_MULTIPLE` 系统分享接收 Intent
  - [ ] 添加桌面小组件（AppWidget）
- [ ] **发现页生态深化**：
  - [ ] 视频号接入 `xm_session_fetch_channels_into` / `channels_cover` 与更完善的播放器（ExoPlayer / 进退手势）
  - [ ] 听一听接入前台媒体服务与通知栏/锁屏播控
  - [ ] 发现页补齐扫一扫、附近/摇一摇等入口
- [ ] **小程序运行时增强**：接入 `miniprogram_attr_lookup` / `miniprogram_attr_batch`，扩展 JSAPI 路由与页面栈管理。
- [ ] **PiliPlus（B 站 Tab）深化**：补齐原生弹幕播放、账号登录态管理、动态/私信/番剧与完整设置项。
