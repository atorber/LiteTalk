## 第 145 版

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
  - 在 `README.md` 与 `README.zh-CN.md` 顶部补充醒目的中英文风险提示与免责声明。

## Build 145

- **Upstream Sync (`agent-wechat` v4.14.0) & Calls/VoIP:**
  - Synced `rust/Cargo.lock`, `rust/Cargo.toml`, and protocol crates to upstream `agent-wechat` v4.14.0.
  - Added HD 24fps 1-on-1 video call uplink (`CallVideoSender.swift`, `call_video.rs`), incoming legacy type-50 VoIP voice call support (`call_voice/legacy.rs`, `call_notifications.rs`, `call_signaling.rs`, `WorkspaceCalls.swift`, `CallFeatureUI.swift`), and improved call outcome parsing & friend-exclusive/custom ringtone playback.
- **Chat Partial-Text Quoted Replies & Moments Feed Sync:**
  - Added partial-text quoted replies for text and media messages (`ChatConversationUI.swift`, `message_projection.rs`, `text_send.rs`, `PictureModel.swift`, `StickerModel.swift`, `VideoModel.swift`, `VoiceModel.swift`).
  - Ported Moments new-feed indicator and read-state sync (`MomentsPanel.swift`, `DiscoverAndMeTabs.swift`, `WorkspaceNotifications.swift`).
- **WeChat Index (`wxindex`) Search & Native Trend UI:**
  - Fixed WeChat Index search routes (`S1S_VERTICAL/22`, `VERTICAL/14`, and `H5ExtTransfer` `mmpcwebsearch`) and JSON parsing (ignoring search section count, supporting `subItems[0]` type `1058`, JSON-string arrays, and `group_wxindex`) in `ecosystem_ext.rs` and `OfficialAccountsAndSearchPanels.swift`.
- **Mini Program WeUI Extended Library (`wxfa43a4a7041a84de`):**
  - Fixed extended library detection, cached attribute refresh, dual-profile download, `client_js_ext_info` parsing, and split-package script synthesis (`wechat-ext-miniprogram`, `MiniProgramJSAPIRouter.swift`) so `weui-miniprogram` components and styles render cleanly.
- **Documentation & Risk Notice:**
  - Added a prominent bilingual Disclaimer & Risk Notice to `README.md` and `README.zh-CN.md`.
