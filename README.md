# LiteTalk · 小而美

English | [简体中文](README.zh-CN.md)

> [!WARNING]
> **Disclaimer & Risk Notice**
>
> - **Not affiliated with Tencent or WeChat:** LiteTalk is an independent open-source project and is not affiliated with, endorsed by, or authorized by Tencent or WeChat.
> - **Account & Terms of Service risk:** Connecting to WeChat through an unofficial protocol implementation may violate WeChat's Terms of Service and carries the risk of security challenges, feature restrictions, or permanent account suspension. Use at your own risk and avoid using primary or critical accounts if you cannot accept this risk.
> - **Intended use & anti-abuse boundary:** This project is provided strictly for personal use, interoperability, and technical learning or research. It must **not** be used for bulk spam, fraud, impersonation, unauthorized data scraping, automated account farming, commercialized unauthorized automation or cloud-control services, or any other gray/black-market or unlawful activities.
> - **Sole user responsibility:** The authors and contributors assume no liability for any account restriction, data loss, damages, or legal consequences arising from the use, modification, or misuse of this software. Users and downstream integrators are solely responsible for complying with applicable laws and platform rules.

## Latest updates and impact

| iOS build | Changes | What it means for you |
| --- | --- | --- |
| **145 (2026-12-24)** | **Upstream `agent-wechat` v4.14.0 sync** (HD 24fps 1-on-1 video uplink, legacy type-50 VoIP voice call support, Moments new-feed indicator & read sync, partial-text quoted replies for text/media), **WeChat Index (`wxindex`) search routes & JSON parsing fixes**, **Mini Program WeUI extended library (`wxfa43a4a7041a84de`) detection & split-package synthesis fixes**, plus **bilingual Disclaimer & Risk Notice**. | 1-on-1 video calls stream sharper 24fps video and incoming legacy voice calls connect properly; you can quote partial text from messages; WeChat Index trend cards parse reliably; Mini Programs depending on `weui-miniprogram` render with full components and styles. |
| **144 (2026-12-21)** | **Full-repository memory-leak, Jetsam OOM & lifecycle hardening** (`BoundedRemoteImageFetcher` downsampling, `MusicArtworkCache` 32 MiB cap, Share Extension disk-backed `ImageIO` subsampling, Rust chunk-bounded HTTP/cache/migration reads & WebP `image::Limits`, PiliPlus background download `expirationHandler` pause protection, Mini Program `URLSession`/WebSocket teardown, `CallDeviceAudio`/`VoiceCapture`/`HearingAidController` `deinit` cleanup, and continuation/sleep-timer race fixes) plus **automated unsigned IPA GitHub Actions release workflow** and localization updates. | Long sessions, heavy media browsing, Share Sheet sharing, and background video caching no longer risk Jetsam OOM or background assertion kills; audio/network/file handles tear down cleanly without leaks. |
| **143 (2026-12-18)** | **Call audio & CallKit fixes** (default unmute on connect, CallKit audio/answer lifecycle + opt-in default, `AVAudioEngine` configuration-change recovery, persistent acknowledgement of interrupted call notices), **Channels/Top Story streaming video playback** (on-the-fly prefix decryption + cache pruning), **Text Status composer/history & profile sync**, **service-push/invoice parsing**, and **Mini Program route fallback**. | Calls transmit your voice immediately upon connecting without CallKit audio conflicts; interrupted-call prompts no longer repeat on every launch; Channels and Top Story videos stream directly without waiting for full download. |
| **142 (2026-12-18)** | Upstream 4.10.1; **HD image auto-download & background media recovery**, **Mark-as-Unread**, **New Friends + OpenIM (WeCom)**, **Red Packets / Transfers / Group Split Bill (AA)**, **LAN Chat History Import (macOS receiver protocol)**, **Moments/Ting/TopStory/Card IPA parity**, **Mini Program/Mini Game & built-in Mini Programs**, **full PiliPlus iOS port with Quick Share**, plus **Share & Widget Extensions** and crash fixes. | Photos load HD originals automatically and recover cleanly after returning from background; chats open directly at the latest message; mobile chat history can be imported over LAN; Bilibili browsing and one-tap video card sharing are available in the PiliPlus tab. |
| **141 (2026-12-14)** | Upstream 4.7.2; more reliable message storage and read sync, login recovery, call audio handling and Mini Program rendering. | Existing photos and stickers no longer reload when you send a message. Background voice calls are opt-in. |
| **112 (2026-12-08)** | Standalone decoupled iOS repository & modular Rust extension crates, **built-in authenticated WeChat WebViewer** (`GetA8Key`), **chat timeline scrolling & memory optimization** (`UITableView` cell recycling + O(1) media caches), **music & Ting cards**, **Moments rich-type parsing & publishing**, plus **sticker & concurrent media download fixes**. | Clicking links or Official Account articles anywhere in Chat, Moments, Favorites, or Forwarded records now opens inside LiteTalk's authenticated WebViewer instead of an external browser, enabling in-page reading, liking, and commenting. |
| **2026-12-03** | Major feature update: **Favorites & Notes** (cloud sync/search/originals/note editing + local favorites/drafts), **Moments** (timeline, archive, media, interactions, publishing), **Chat & Payments** (Markdown/LaTeX rendering, Red Packets & Transfers, Pat, Contact Card picker, Forwarded media loading, 250 ms visible-read tracking), **Stickers & Contacts** (grid sticker library, opaque cursor fix, Contact Labels), and **Calls/Background/Alpha sync**. | See the full breakdown below. Most new cloud write flows (Favorites, Moments, Payments, Pat) and Silent Mode sounds still require on-device verification against a live WeChat account. |
| **111** | New icon, English and Simplified Chinese language options, and system-controlled message and incoming-call sounds. | Choose a language in **Settings → Language**. The Home Screen name follows the language assigned by iOS. Silent Mode controls sound, not banners or badges. |
| **110** | Restored the server-scheduled heartbeat on an existing connection while iOS still allows background execution. | The connection can keep receiving message hints without short-link polling. The app does not reconnect in the background, and delivery is not guaranteed after iOS suspends it. |
| **109** | Added a chat settings shortcut for switching modes and Face ID–authorized removal of local private chat data. | Removal deletes this device's private chat data and pairing credentials, then returns the chat to Standard mode. It does not remove the other person's copy. |

### Build 145 (2026-12-24) Detailed Changelog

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
  - Added a prominent bilingual Disclaimer & Risk Notice covering non-affiliation, account/ToS risks, anti-abuse boundaries, and sole user responsibility in `README.md` and `README.zh-CN.md`.

### Build 144 (2026-12-21) Detailed Changelog

- **Memory Leak & Jetsam OOM Hardening:**
  - Added `BoundedRemoteImageFetcher` (streaming byte caps + `ImageIO` thumbnail downsampling), bounded `MusicArtworkCache` (`countLimit = 256`, `32 MiB` pixel cost), and disk-backed `ImageIO` subsampling (`36 MP` cap) in `XiaoeMeiShareExtension` to stay well under the 120 MB extension Jetsam limit.
  - Replaced unbounded HTTP response reads in Rust (`protocol-bridge` and `wechat-ext-miniprogram`) with chunk-bounded readers, enforced `image::Limits` (`4096 × 4096`, `64 MiB`) on WebP transcoding, bounded LAN migration voice & `.wxapkg` cache reads, and cleaned up temporary files on atomic-write failure.
- **Background Assertions, Network Sessions & Audio/File Lifecycles:**
  - Added an idempotent `expirationHandler` and per-job generation tokens to PiliPlus video downloads so background expiry pauses tasks cleanly for `Range` resume instead of triggering an iOS `RunningBoard` assertion kill; fixed `FileHandle` and `URLSession` teardown leaks and restricted DLNA discovery to private-LAN hosts.
  - Added weak delegate proxies and `invalidateAndCancel()` teardown across Mini Program HTTP/WebSocket sessions, balanced security-scoped file access, added `deinit` audio/speech teardown to `CallDeviceAudio`, `VoiceCapture`, and `HearingAidController`, and eliminated the `CallCaptureConverter` early-throw raw pointer leak.
- **Async Cancellation Races, Localization & CI Release Automation:**
  - Fixed sleep-timer generation races and cancellation-unaware `Task.sleep` side effects, added single-resume continuation gates for QR scanning, video frame capture, and HealthKit step queries, updated localization string catalogs, and added `.github/workflows/release-ipa.yml` for automated unsigned IPA release builds.

### Build 143 (2026-12-18) Detailed Changelog

- **Calls, Audio & CallKit:**
  - Automatically unmute the microphone when a call enters `.ready` (including video-call `cameraPort.updateMic(true)`), matching upstream behavior.
  - Increased Rust `CAPTURE_CAPACITY` (`4 → 12`) and iOS `CallCaptureConverter.inputCapacity` (`4096 → 8192`), enabled `.allowBluetoothA2DP`, explicitly cleared `isVoiceProcessingInputMuted`, and added `AVAudioEngineConfigurationChange` auto-recovery.
  - Fixed CallKit `CXStartCallAction`/`CXAnswerCallAction` audio configuration, `provider(_:didActivate:)` engine resume, and in-app `requestAnswerCall`, while changing `LocalCallKitCoordinator.enabled` default to `false` (opt-in in Settings).
- **Call Recovery Persistence:**
  - Added `CallDeclineJournal.acknowledgeInterrupted(now:)` so historical unconfirmed/interrupted call notices display at most once (while keeping the replay fence), and ensured `requestCallEnd` persists terminal receipts even if the call UI has already dismissed.
- **Channels & Top Story Streaming Playback:**
  - Added encrypted prefix keystream derivation (`finder_prefix_keystream_info`) and cache pruning (`prune_finder_video_cache`) in `protocol-bridge`, paired with `FinderVideoStreamLoader` (`AVAssetResourceLoaderDelegate`) in Channels and Top Story for direct streaming video playback.
- **Text Status, Service Push, Invoice & Mini Programs:**
  - Upgraded Text Status topic grid, composer sheet, and history loading (`TextStatusAndTingPanels.swift`) plus own-profile refresh (`DiscoverAndMeTabs.swift`).
  - Improved bank/service-push template summary & URL projection (`message_projection.rs`), invoice title KV parsing (`cat1_ext.rs`), link/Official Account panels, and Mini Program missing-route entry-page fallback while preserving query parameters (`wxapkg.rs`, `launch.rs`).

### Build 142 (2026-12-18) Detailed Changelog

- **Upstream Sync (4.10.1) & Stability:**
  - Synced `wechat-protocol`, `wechat-media`, and `wechat-calls` to upstream `4.10.1` (`c6e6c61e`), porting call routing updates, typing indicators, recall re-edit support, and message backfill.
  - Fixed app startup crash, composer input editing crash, and Release stack-frame pressure (`DemoStore` / `SyncPage`).
- **Chat, Media & Read State:**
  - Automatically download HD original images (instead of thumbnails only) and cleanly recover in-flight/cached media when returning from the background.
  - Entering a conversation now jumps directly to the latest message by default.
  - Added **Mark as Unread** (`StatusNotify`), fixed SILK voice message playback/decoding, improved media deduplication/streaming, and expanded AppMsg/template card parsing against the native WeChat IPA.
- **Contacts, New Friends & WeCom (OpenIM):**
  - Implemented the full **New Friends** flow (view requests, accept, reject, live status updates, and automatic post-accept greeting session).
  - Fixed detail-page bounce-back when tapping already-added friends, fixed enterprise/WeCom contact parsing, and expanded `openim_ext` to 18 OpenIM CGIs.
- **Payments & Financial Notices:**
  - Adapted native WeChat handling for **Red Packets**, **Transfers**, and **Group Split Bills (AA)** including reception, detail querying, status updates, and claimed/receipt notices.
- **LAN Chat History Import:**
  - Implemented macOS WeChat receiver-compatible **LAN Chat History Import** (`chat_migration.rs`) with full UI, QR inspection, and automatic local SQLite conversation/message import upon transfer completion.
- **Moments, Ting, Top Story & Ecosystem:**
  - Fixed Moments pull-to-refresh failure; aligned **Ting (听一听)** friend recommendations and audio hub against the native WeChat IPA; added **Top Story (看一看)** (`TopStoryPanel`).
  - Expanded iOS/macOS cross-protocol coverage across `cat1_ext` and `ecosystem_ext` (Text Status, Channels, Global Search, WeRun, CardPack, RingBack, Message Reminders, Batch Revoke, Deep Remarks, Friend Permissions, Receipt Address, and Invoice Title).
- **Mini Programs, Mini Games & Built-ins:**
  - Fixed recent Mini Programs persistence across app restarts, large package downloads & CDN fallback, lazy-load boot, dynamic script loading (`loadJsFiles`) & WebSocket handling, and Mini Game `UnityPlugin` / `qq-wxa-plugin` WebGL canvas boot.
  - Added built-in Chinese-translated Mini Programs (**Silent Earth / 寂静地球** and **HowToLiveBetter / 更好生活指南**).
- **PiliPlus Tab & iOS Extensions:**
  - Added a complete native SwiftUI port of **PiliPlus** (Bilibili) in the bottom tab bar with video/live/PGC/bangumi/article/dynamics/messages/history/favorites/watch-later/offline cache/danmaku/SponsorBlock/search/account/settings, landscape-default fullscreen playback with orientation switching, gesture & pull-to-refresh fixes, and one-tap video card sharing to WeChat contacts/groups with customizable Quick Share groups (selectable from recent chats).
  - Added `XiaoeMeiShareExtension` (iOS Share Sheet) and `XiaoeMeiWidgetExtension` (iOS Widgets).

### Build 141 (2026-12-14) Detailed Changelog

- **Chat and media:** Keep visible photos and stickers in cache while a message is queued, submitted, or acknowledged. New attachments no longer invalidate unrelated previews. Recall and deletion still remove the affected media from view.
- **Message sync:** Move pending inbox records and read-sync tasks into SQLite tables. Persist read results, deduplicate by message ID and timestamp, and recover from concurrent writes. Opening an active conversation marks it read; incoming messages in that conversation are also marked read.
- **Login and authorization:** Align recovery and renewal with upstream 4.7.2, protect Keychain writes against stale sessions, and distinguish disconnecting, signing out locally, signing out of WeChat, and deleting saved authorization. Optional QR confirmation on the local network is scoped to the chosen Wi-Fi address and scanner.
- **Calls:** Recover audio after supported interruptions or headset changes, with the microphone muted after recovery. Background voice is opt-in; background video still requires Picture in Picture.
- **Mini Programs:** Improve subpackage and page-script loading, tab navigation, image and icon rendering, and notification preference handling. Extend Mini Game and cloud compatibility; Mini Program-specific behavior still depends on the host APIs and service.
- **Upgrade and verification:** New authorization and pending-record formats can be migrated on write; older builds may not be able to read migrated data. Focused offline media and SQLite checks passed, and the development build was installed on an iPhone. Live-account behavior was not exhaustively verified.

### Build 112 (2026-12-08) Detailed Changelog

- **Built-in Authenticated WeChat WebViewer (`GetA8Key` + `WKWebView`):**
  - Implemented `GetA8Key` authorization across all 5 verified CGI routes (`minor-geta8key`, `mp-geta8key`, `pay-geta8key`, `geta8key`, `3rd-geta8key`) with WeChat desktop user-agent, redirect header re-injection, and `WeixinJSBridge` fallback.
  - Set `WeChatWebViewerCore` as the default in-app web viewer across Chat, Moments, Local Favorites, Cloud Favorites, and Forwarded records — supporting Official Account article reading, liking, and commenting without jumping to an external browser.
- **Chat Scrolling & Memory Optimization:**
  - Replaced `ScrollView + LazyVStack` with cell-recycling `ConversationTimelineTableView` (`UITableView` + diffable data source + `UIHostingConfiguration` + height caching + prepend anchor preservation).
  - Isolated composer draft state and inline media slots, upgraded `AutomaticMediaCache` / `MediaStillCache` to O(1) eviction, added `DemoStore.exactUnread` fast-path, and moved avatar image decoding off the main thread (`preparingForDisplay()`).
- **Music Cards, Ting & Moments Rich Types:**
  - Added chat music card parsing and sending (subtype `3` and `76`), inline audio player, and artwork cache.
  - Expanded Moments rich-type parsing & publishing (`contentStyle` links, Official Account articles, Channels video/live, music, Ting, Mini Programs, and LiteApps).
- **Standalone Architecture & Bug Fixes:**
  - Extracted LiteTalk iOS into a standalone repository with modular Rust extension crates (`wechat-ext-rpc`, `wechat-ext-moments`, `wechat-ext-payments`, `wechat-ext-favorites`, `wechat-ext-compat`) pinned to upstream `thisnick/agent-wechat` `4.0.0`.
  - Fixed sticker library download failures, concurrent media download contention, media group rendering, and Moments like/status projection.

### 2026-12-03 Detailed Changelog

- **Favorites & Notes (Cloud & Local):**
  - Full account-scoped WeChat cloud Favorites sync (stop/resume cursor, loop guard), filtering by type/date/tags, classic note summary search, opt-in note body search (up to 12 synced notes per tap without persisting bodies), and batch metadata backfill.
  - On-demand verified original downloads for standalone images, videos, short videos, files, and SILK voice notes; ordered read-only viewing and direct-entry original downloads for cloud Favorite chat records.
  - Guarded cloud writes with readback/sync-proof verification and no-retry protection: create text/webpage favorites, save chat text/links/1-to-1 media originals to cloud Favorites, single and batch (2–10) deletion and tag appending, plus structured cloud note editing (paragraphs, inline links, checklists/dividers, PDFs, saved locations, and HEIC/MOV-to-JPEG/MP4 compatible media).
  - Independent device-only **Local Favorites** and **Local Note Drafts** (text, links, media, PDFs, checklists, dividers, saved locations) with upload-profile check and reviewed cloud note publishing.
- **Moments:**
  - New **Moments** tab with timeline browsing, pull-to-refresh, pagination, and Keychain-sealed SQLite retained history archive (500-post active window).
  - 9-grid and expandable media viewer with full-size image/MP4 playback, Save to Photos, WXGF/GIF/WebP rendering, ISAAC64 decoding, shared article confirmation, and Channels single-video resolution.
  - Like/unlike, ordinary comments, delete-own-comment, delete-own-post (retaining local copy with label), and session-only composer supporting plain text, 1–9 photos, or single video with visibility selection (**Private** / **Friends**) and no-retry submission locks.
- **Chat, Rich Content, Payments & Pat:**
  - Added Markdown (headings, lists, code blocks, tables, blockquotes) and LaTeX math formula rendering (`RichMessageContentView` / `MathFormulaView`).
  - Added Red Packet (receive/open/detail) and Transfer (query/accept/refund) protocol and UI panels with event-driven read-only payment status and signing key settings.
  - Added **Pat** (拍一拍) sending, parsing, and wiggle animation, plus a **Contact Card Picker** for sending friend contact cards.
  - Upgraded **Forwarded Chat Records** with inline avatars, thumbnails, full-image previews, and on-demand video/file original downloads.
  - Refined read-state tracking (messages mark locally read only after 250 ms onscreen visibility, with offscreen unread counts on the jump-to-latest button), added chat preview JPEG saving and system paste for media attachments.
- **Stickers & Contacts:**
  - Rebuilt the composer sticker picker into a tabbed grid asset panel for Saved stickers and added packs, with coalesced pack caching, local sticker file import, and Saved sticker reordering/removal/diagnostics.
  - Fixed Saved sticker pagination to accept opaque-only cursors.
  - Added a **Contact Labels** panel in Contacts.
- **Calls & Background:**
  - Added `processing` and `fetch` background modes with locked-screen background hint notices and low-power-aware keepalive handling.

<img src="ios/App/Assets.xcassets/AppIcon.appiconset/AppIcon.png" width="112" alt="LiteTalk icon: an L in two overlapping chat bubbles">

**An independent SwiftUI chat client for iPhone that connects directly to WeChat.** It does not require a Mac, Hub, or desktop service to stay online. LiteTalk is not affiliated with or endorsed by WeChat or Tencent.

## Supported Features

- **Account, Login & Devices:** Sign in by scanning a QR code from another logged-in WeChat device (Keychain-persisted authorization), optional LAN QR confirmation, online device list, cross-device login confirmation (`extdeviceloginconfirm*`), profile editing (`profile_ext`), QR scanner, and personal QR code.
- **Core Messaging & Local SQLite Storage:** 1:1 chats, group chats, Official Accounts, Service Notifications, File Transfer Helper; SQLite inbox & pending outbox/read-sync persistence; read-status sync (`StatusNotify`, 250 ms visibility threshold), **Mark as Unread**, recall & recall re-edit, batch revoke, message reminders (`MsgRemind`), typing indicators, quoting, pat/tickle, jump-to-latest on open, and local history search.
- **Media & Rich Message Cards:** Automatic HD original image download & background recovery; WXGF/HEVC/GIF/WebP image decoding; SILK voice recording, playback, export, and voice-to-text; video & file download/sending; custom & store stickers/emojis + Sticker Maker; location & real-time location sharing; message translation; Markdown & LaTeX rendering; forwarded chat history viewer; Music/Ting cards, link/article cards, Mini Program cards, Channels cards, and AppMsg/template cards.
- **Contacts, Groups & WeCom (OpenIM):** Friend search, add/remove, New Friends (view/accept/reject/status sync/post-accept greeting), deep remarks (description, multiple phones, remark photos), contact labels, friend permissions (chat-only / hide Moments / don't see Moments), mobile contacts & radar search; full group management (details, announcements, nicknames, QR & revoke QR, invite approval, admin-only group name, group to-dos, special attention, group notes/接龙, facing chatroom); 18 WeCom/OpenIM CGIs for enterprise contacts & groups.
- **Moments:** Timeline & personal album browsing, incremental sync, Keychain-sealed SQLite retained archive (including deleted posts), 1–9 image/video/WXGF decryption & playback, posting (text/images/video/links/articles/Channels/music/Ting/Mini Program), likes, comments, deletion, visibility labels, shared memories, BGM, and album cover.
- **Favorites & Notes (Cloud & Local):** Full cloud Favorites sync, tag/type/date/summary filtering, on-demand note body search, verified original attachment downloads, guarded cloud writes (text/webpage/chat save, single & batch deletion, tags, structured cloud note editing with revisions), plus device-only Local Favorites & Local Note Drafts.
- **Payments & Financial Notices:** Receiving, querying, and opening Red Packets (`tenpay`), querying/accepting/refunding Transfers, Group Split Bill (AA) detail querying (`newaaquerydetail`), claim/receipt/expiry status updates, red packet covers, receipt addresses CRUD/parsing, and invoice titles.
- **Mini Programs, Mini Games & Built-ins:** 26 Mini Program CGIs, `wxapkg` unpacking/decryption/caching, public base library & subpackage/plugin resolution, WebView host runtime with JSAPI bridge, `wx.cloud.callFunction`, RTMP/video/picker/storage/network APIs, recent list persistence, diagnostic logs, experimental WebGL Mini Game runtime (`UnityPlugin` / `qq-wxa-plugin`), and built-in Mini Programs (**Silent Earth** & **HowToLiveBetter**).
- **WeChat Ecosystem Modules:** Official Accounts hub (`BizProfileV2`) & built-in authenticated WebViewer (`GetA8Key`), Channels (browsing, recommendation feeds, search, likes, comments, follows, favorites), Ting audio hub (playlists, custom playlists, song comments, stars, friend recommendations), Text Status (view/publish/likes/stats), Top Story (看一看) & global search, WeRun, read-only CardPack, WeChat call RingBack, Subscribe Messages, MassSend, and ForcePush.
- **VoIP Calls:** 1:1 voice & video calls (`wechat-calls`), audio interruption & headset recovery (muted on recovery), opt-in background voice, and iOS Picture-in-Picture (PiP) video.
- **LAN Chat History Migration:** Mac WeChat receiver-compatible LAN import from mobile WeChat (QR inspection, LAN transfer, and local SQLite conversation/message import).
- **PiliPlus Tab & Quick Share:** Complete SwiftUI Bilibili client in the bottom tab (home, hot/rank, PGC/bangumi, live streams, articles, dynamics, private/system messages, history, favorites, watch later, offline cache, danmaku, SponsorBlock, search, login/account, settings, landscape fullscreen player) with one-tap sharing of video cards to WeChat contacts/groups and Quick Share groups selectable from recent chats.
- **Local Private Chat, Languages & Extensions:** Optional device-bound encrypted 1:1 private chat between LiteTalk devices (`Settings` / chat settings, Face ID removal), English / Simplified Chinese switching (`Follow System / 简体中文 / English`), `XiaoeMeiShareExtension` (iOS Share Sheet), and `XiaoeMeiWidgetExtension` (iOS Widgets).

## Known Gaps & Partial Support

- **Android vs. iOS Feature & Depth Differences:** Both iOS and Android link the same Rust protocol core; Android is source-wired for Calls/RingBack/PiP/Hearing-Aid peripherals, Moments rich posting & sealed retained archives, prefix-decrypted Channels/Top Story streaming playback, and core PiliPlus capabilities—**except for the 2026-12-21 M26 device-instrument snapshot (61 suites / 734 tests, only that commit snapshot), these have not been re-verified on current HEAD or against a live WeChat account**. The 2026-12-26 integration branch `feat/android-parity-integration` (Track 1–3 merged, second review-fix round included) only ran host verification: `cargo test --workspace` 811 tests, Android host unit tests 1,412 tests, a successful `assembleDebug` (99,651,743 B debug APK) and `compileDebugAndroidTestKotlin`; there is no new device-instrument run and no online E2E acceptance. Remaining depth differences are concentrated in:
  - *Mini Program Host:* iOS runs a dual-runtime host (isolated Service logic + Page rendering layers, native component overlays, camera/RTMP live-pusher, maps, OffscreenCanvas/Worker, and full `wx.cloud`); Android uses a single-WebView host covering core local JSAPIs (including synchronous `getSystemInfoSync`/storage APIs with JSON value-type preservation), page stack, native phone-number consent, `wx.cloud` (`init` / `callFunction` / database CRUD / temporary file URLs over `operateWXData`; **no real-time Watch**), BLE central GATT, location, media picker, modals, and Rust bridge forwarding. **Track 3 bundles the built-in offline assets for Silent Earth (3 files) and HowToLiveBetter (52 files): 3,248,875 B uncompressed / 1,547,512 B compressed in the APK, served from the `https://appassets.androidplatform.net/miniprogram/` secure origin**, with explicit web fallback, runtime mini-programs denied local bundled assets, strict UTF-8 route decoding, WebView teardown before error retry, and explicit degradation for four unsupported capabilities (Mini Game WebGL, RTMP live-pusher, native map overlay, real-time cloud DB Watch). Still missing: dual-thread logic/render isolation, WebGL mini-game hosting, RTMP live-pusher, and native map/camera overlay components.
  - *PiliPlus Protocol Depth:* Both iOS and Android support recommendations, bangumi, dynamics, private messages, search, login, Protobuf segmented & Canvas danmaku, live-room WebSocket danmaku, SponsorBlock auto-skip, sleep timer, native article reading, HTTP `Range` resumable offline video caching with background keepalive (Android uses a `dataSync` foreground-service notification), and LAN DLNA casting; **Track 2 upgraded reachable Android playback to Media3/ExoPlayer 1.5.1: Bilibili DASH direct tracks (`.m4s` etc.) are played as merged progressive video/audio sources (`ProgressiveMediaSource` + `MergingMediaSource`), not as MPD; only a real `.mpd` uses `DashMediaSource` and Bilibili MPD manifest support is not claimed. `durl`/`streamUrl` remain explicit fallbacks with visible `onError` retry/web-play UI; live HLS/FLV are classified explicitly, the live danmaku window follows `danmakuSpeed*1000`, and reachable gesture/dataSaver switches control touch-hide timeout and ≤480P low-bandwidth selection.** Reachable search is the legacy four-tab (video/live/bangumi/article) fixed page-1 non-WBI search; **the six-tab paginated WBI search and new advanced settings page remain source-only and unreachable (D0) on the reachable `PiliPlusTabScreen` stack**. Android deliberately does not add gRPC (REST+JSON + a lightweight Protobuf danmaku reader cover the core experience; comment translation/search are deferred). iOS additionally includes HTTP/2 gRPC endpoints.
- **Android Integration Branch (2026-12-26):** Track 1 completed the Rust→Android JNI bridges (Moments streaming media download, push wake, deferred reprojection, direct-route interfaces, video-stream detail + signal refcount), added the Build 144 bounded remote image cache (default 24 MiB / 128 entries / 8 MiB per image), removed the 0-reference legacy `calls/`, `payments/`, `notify/` packages, and added `.github/workflows/release-android-apk.yml` (hardened with separate read-only build / restricted publish jobs, env-validated tag input and SHA-pinned actions; not run remotely); `web/` and `webview/` remain dual-track and no new scanner UI wiring was merged. The second review-fix round wires `setPushWake` registration/unregistration, local `deferredCommands()` reprojection and `isDirectProfile`/`prepareDirectProfile` validation into production flows, while `openVideoStream`/video-stream detail stays wrapper-only with no product caller (D0); it also mutex-protects the native wake registry and NUL-terminates video-stream error buffers. Track 3 bundled offline mini-programs, on-device Chinese OCR (`com.google.mlkit:text-recognition-chinese:16.0.1`, ~13.0 MiB arm64-v8a size increase) + one-tap translation, and MediaStore/SAF batch media export; chat image OCR now prefers local ML Kit with an explicit remote fallback, `TranslatePanel` is reachable from Settings, the integration commit passes the existing `readFile` callback at the `ChatScreen` call site so SAF can stream ordinary files, and Android 8/9 MediaStore exports handle `WRITE_EXTERNAL_STORAGE`/SAF fallback, checked `IS_PENDING` publishing, early-cancel completion and cleanup-failure reporting. The inherited `dev2ios @ 2c755576` 3-file/5-error compile break and `MiniProgramRuntimeTest` compile blocker are fixed on this branch. Deferred review items include third-party built-in asset LICENSE/attribution, hardcoded Chinese i18n sweep, NotificationCenter alert-policy equivalence tests, and broader device/P0-P1 coverage. All of this is source-wired (D1/D2) and host-verified only; every online acceptance box remains unchecked. See [`docs/android/PARITY.md`](docs/android/PARITY.md).
- **Live-Account & Automated Online CI Coverage Across 200+ Reverse-Engineered CGIs:** While the repository maintains an offline unit and state-machine test baseline (Rust workspace suites, Android host unit and instrumented tests, and iOS offline suites), automated integration tests against live WeChat gateways and exhaustive verification across diverse real accounts, risk-control states, and regions remain incomplete (especially for cloud writes in `cat1_ext`, `ecosystem_ext`, Moments edge cases, Favorites cloud writes, and OpenIM mutations).
- **Mini Program & Mini Game Compatibility:** On **iOS**, production Mini Programs using **Skyline** native rendering, complex async subpackages with dynamic external pageframe chunks (`loadJsFiles`), long-polling cloud functions, and heavy Unity/WebGL Mini Games still have host-API and rendering compatibility gaps compared to official WeChat. On **Android**, even with bundled offline built-in assets, the single-WebView host hits an earlier boundary and does not yet support dual-thread logic/render isolation, WebGL Mini Game hosting, real-time cloud database watch, or RTMP live-pusher / native map overlay components.
- **Chat History Migration Scope:** On **iOS** this implements one-way LAN import from mobile WeChat (acting as a macOS receiver) with local SQLite updates. On **Android**, the reachable `ChatMigrationScreen` only wires QR inspection, start/poll/cancel and LAN receiver transport; `poll`-returned messages/media are not yet consumed into MessageStore/media cache. Uncommon attachment/AppMsg record formats and edge-case transfer resume flows need broader live-device testing.
- **WeCom (OpenIM) & Ecosystem Parity:** Some OpenIM friend-acceptance/sync edge cases, Ting friend-recommendation nuances, and uncommon native WeChat template/card schemas still have partial parity.
- **Payments Limited to Receive & Query:** Payment support only covers receiving, querying, opening/accepting/refunding (with local anti-replay protection), and status notifications; there is no active payment initiation.
- **Mobile Background Execution & Offline Push Limits (iOS & Android):** Neither platform has access to official Tencent push channels. On **iOS**, third-party builds lack Tencent APNs/PushKit certificates, so background delivery only works while iOS keeps the existing connection alive. On **Android**, there is likewise no official WeChat FCM or vendor system push (MiPush / HMS / OPPO / vivo Push); background delivery requires the user to enable the `dataSync` foreground-service keepalive (Settings → Notifications & Background, ~15 s passive tick), and the session may still pause when the app leaves the foreground or the screen locks. If the process is killed by system battery optimization or background cleanup, messages cannot arrive offline until the app is reopened to sync.

## Unsupported Features

- **Outgoing Financial Transactions & Wallet Management:** Initiating/sending Red Packets, Transfers, or Group Split Bills (AA), scanning merchant QR codes to pay, and managing WeChat Pay wallet balance, bank cards, or biometric/signing-protected Tenpay write flows.
- **Multi-Party / Group VoIP Calls:** iOS supports 1:1 calls only and does not support group voice/video calls. Android source wires `create_conference` / `join_conference` and the conference video grid, but it lacks dual-device/online acceptance and is not yet listed as a stable supported feature.
- **Publishing Channels Videos & Hosting Live Streams:** Posting Channels feeds or broadcasting live video via Channels is not supported (Channels is read/interact only).
- **Account Registration & Security Lifecycle:** Registering new WeChat accounts, changing passwords, unfreezing accounts, real-name verification, and high-risk security recovery flows.
- **Always-On Official System Push Notifications:** Official Tencent-channel locked-screen remote push notifications (APNs/PushKit on iOS; WeChat FCM or vendor system push on Android) when the app is terminated or suspended by the OS.
- **Automatic Full Cloud History Backfill from Servers:** Downloading arbitrary years-old history directly from WeChat servers without using LAN Chat History Migration from another device.
- **Bidirectional PC/Mac Chat Backup & Legacy LBS Features:** Exporting LiteTalk history back to mobile/desktop WeChat backups, Nearby People, Shake, and Drift Bottle.
- **App Store / TestFlight Distribution:** Distributed only as source or unsigned IPA requiring your own Apple signing identity and provisioning profile.

## Build on a Mac

1. Install Xcode and Rustup; use the Rust version in [`rust-toolchain.toml`](rust-toolchain.toml) and add the `aarch64-apple-ios` target.
2. Open [`ios/XiaoeMei.xcodeproj`](ios/XiaoeMei.xcodeproj), select the **XiaoeMei** scheme, and choose your development team and iPhone. The product and bundle identifier retain their internal names so that upgrades keep existing local data.
3. Build and run on the device. A standard build needs no bundled account credentials. To try the app without signing into WeChat, use the **OfflineUI** test configuration.

See [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md) for architecture notes, protocol extension crates, and offline tests. The Android port lives in [`android/`](android/README.md) and links the same Rust protocol core.

## Acknowledgments

Thanks to [teest114514/agent-wechat-alpha](https://github.com/teest114514/agent-wechat-alpha), LiteTalk's immediate upstream, and to [thisnick/agent-wechat](https://github.com/thisnick/agent-wechat), the original Agent WeChat project, for their protocol work, client implementations, and ongoing fixes. LiteTalk reuses their Rust protocol and media code. Thanks to the contributors to both projects.

[MIT license](LICENSE)
