# LiteTalk for Android

The Android port shares LiteTalk's Rust protocol core with the iOS app and
replaces only the presentation layer. The repository is now split so that one
checkout builds both clients:

```
ios/          SwiftUI app, Xcode project, Swift tests
android/      Gradle project, Kotlin/Compose app, JNI bridge   ← this directory
rust/         shared protocol core (xiaomei-protocol-bridge + patched crates)
Fixtures/     shared test fixtures the Rust core embeds
docs/         architecture notes and the Android feasibility report
```

## Status: Build 145 parity + Android feature batches + Track 1–3 integration (2026-12-26)

Updated 2026-12-26. Android independently connects through the shared Rust core.
This integration branch (`feat/android-parity-integration`, based on `dev2ios @
2c755576`) merges the baseline Android compile fixes and Track 1–3 work:
Rust→Android JNI bridges and bounded remote image cache, PiliPlus Media3 and
reachable search/settings fixes (six-tab WBI paging and the new settings page
remain D0 unreachable), bundled offline mini-programs, on-device Chinese OCR,
and MediaStore/SAF batch media export. The source tree now covers five-tab shell,
rich messaging/media/calls/contacts/groups/Moments/favorites/payments/WebView/
mini-programs/PiliPlus/OCR/export in source, with remaining parity gaps tracked in
the detailed [source and acceptance matrix](../docs/android/PARITY.md). **D0–D4
evidence levels**: D0 not implemented/unreachable · D1 source-wired (no current
HEAD device evidence) · D2 host unit tests · D3 device-instrument snapshot only
(2026-12-21 M26) · D4 live-account online acceptance (none yet). All acceptance
boxes remain unchecked; full iOS parity is not claimed.

### Current host verification on this branch (not a device pass)

- `cargo test --workspace` (in `rust/`): **811 passed / 0 failed / 0 ignored**
  after fixing the inherited `dev2ios` `chat_migration.rs` test compile error
  (`MigrationCoordinator::default()`).
- `ANDROID_HOME=/opt/homebrew/share/android-commandlinetools ./gradlew testDebugUnitTest assembleDebug assembleRelease compileDebugAndroidTestKotlin`:
  **BUILD SUCCESSFUL**; `TEST-*.xml` reports 107 files / **1,420 tests / 0
  failures / 0 errors / 0 skipped** (second-round full run before the Track 1
  late fix; that late fix was verified by targeted test + compile only, not a
  clean full rerun); `androidTest` 50 files / 571 `@Test` compile (compiled
  only, not run on a device).
- Debug APK: `app/build/outputs/apk/debug/app-debug.apk`, **99,635,359 bytes
  (95.02 MiB)**, arm64-v8a (clean rebuild; +33,276 B vs first-round 99,602,083 B).
- Release APK: `app/build/outputs/apk/release/app-release-unsigned.apk`,
  **87,634,192 bytes (83.57 MiB)**, arm64-v8a unsigned.
- Scripts: `python3 ../android/scripts/check_feature_action_bindings.py` (OK),
  `python3 ../android/scripts/i18n_translations.py --check` (OK),
  `git diff --check` (clean).
- **Track 1 late visibility fix:** Track 1's final commit `c338a523` (aligned
  Moments publish visibility wire to `friends/only_me/visible_to/hidden_from`
  plus `MomentVisibilityWireTest`) was omitted from the initial integration
  cherry-pick set. It is now included on `dev2ios` as equivalent commit
  `f86b630d` (source `c338a523`). Targeted verification only:
  `./gradlew :app:testDebugUnitTest --tests 'dev.agentwechat.litetalk.moments.MomentVisibilityWireTest'`
  (2 tests / 0 failed) and `./gradlew :app:compileDebugKotlin :app:assembleDebug`
  (BUILD SUCCESSFUL); no clean full cargo/gradle test rerun.
- Static counts at this HEAD: main Kotlin 339 files / 112,386 lines;
  `androidTest` 50 files / 571 `@Test`; host `src/test` 107 files / 1,422 `@Test`
  (one new file with 2 `@Test` from the Track 1 late fix).
  Track 1 removed the 0-reference legacy `calls/`、`payments/`、`notify/` packages
  and their tests.

This is compilation, host-unit and static verification only. It is **not** a
device-instrument run and **not** live WeChat online acceptance.

### 2026-12-19 baseline snapshot (historical)

At the 2026-12-19 baseline, `assembleDebug` and `assembleDebugAndroidTest`
succeeded and every suite in the then-current `androidTest` source tree (33
suites, 348 tests) had a device pass on Samsung RFCW70RX3VA. The table below is
that historical snapshot, not the current tree:

| Instrumented suite | Device-passed tests |
| --- | ---: |
| MessageStoreTest | 15 |
| CloudFavoritesModelTest (includes 6 text-create journal tests) | 15 |
| MomentsModelTest (includes 6 author-page tests) | 14 |
| ContactsModelTest | 9 |
| ContactDirectoryStoreTest | 6 |
| MessageSearchTest | 5 |
| AppPreferencesTest | 5 |
| MessageFileReaderTest | 5 |
| MediaBridgeTest | 4 |
| MediaReaderTest | 4 |
| MediaReaderVideoTest | 7 |
| MessageContentTest | 7 |
| InboxControllerTest | 3 |
| FeatureRequestBindingTest | 9 |
| HostCallbackTest | 8 |
| SessionBridgeTest | 2 |
| chat/ChatActionRequestsTest | 25 |
| chat/ChatActionRequestsBatch2Test | 14 |
| chat/MessageActionStateTest | 30 |
| chat/TypingIndicatorControllerTest | 8 |
| chat/MediaDownloadStateTest | 12 |
| chat/MediaViewerLogicTest | 14 |
| favorites/FavoritesAutoLoadTest | 16 |
| moments/MomentsAutoLoadTest | 12 |
| settings/AppPreferencesAutoDownloadTest | 6 |
| settings/AutoDownloadPolicyTest | 9 |
| workspace/AutoDownloadPrefetchTest | 8 |
| workspace/ConversationFilterTest | 11 |
| workspace/DirectoryMetadataBatchTest | 12 |
| workspace/ReadReceiptTest | 9 |
| workspace/ThreadPreferencesTest | 18 |
| workspace/WorkspacePreferencesTest | 7 |
| pyui/PyPrimitivesTest (Compose) | 19 |
| **Total** | **348** |

How the 348 were run in the 2026-12-19 snapshot, and what that evidence does not cover:

- The 32 non-Compose suites (329 tests) passed in one uninterrupted
  `am instrument` run.
- `PyPrimitivesTest` uses `createComposeRule`, which needs the app in the
  foreground. Its 19 tests passed in three segments (5 + 1 + 13) because two
  whole-package runs were interrupted when another app took the foreground and
  the app had to be released. No test failed; the split is foreground
  contention, not a product result.
- `cargo test --workspace` in `rust/` passed 536 tests at that 2026-12-19
  snapshot (370 protocol bridge, 60 favorites, 52 compat, 48 moments, 4
  payments, 2 rpc), 0 failed. Later snapshots: 2026-12-20 (34 suites / 351
  instrument tests, Rust 796) and 2026-12-21 M26 (61 suites / 734 instrument
  tests, host 1,395, Rust 796); the current integration branch host run is
  811 Rust tests / 1,420 host unit tests, with no new device run.
- One test source was corrected in this round: `ReadReceiptTest` passed
  positional arguments that landed in `ChatRow.delivery` after that field was
  added, so it now uses named arguments. No production code was changed for it.

Compilation is not a device pass, and no acceptance checkbox is marked complete
on that basis. These suites exercise local state, request construction and
boundary rejection; they do not prove any online send, forward, favorite write
or typing delivery.

Earlier hardware evidence on Samsung SM-F9460 / Android 16 / arm64 included the
native loopback, Keystore callbacks, WXGF 32×24 software-HEVC fallback, real QR
enrollment, and resume with an empty sync response. It did not prove a populated
inbox. A malformed synthetic route only exercised rejection UI and was removed.
The latest recorded full device snapshot remains **2026-12-21 M26** (59
non-Compose suites 713 tests + Compose 2 + PyPrimitives 19 = 61 suites / 734
tests on SM-F9460 / Android 16 / arm64 / RFCW70RX3VA); it covers only that
snapshot, not the current HEAD. Instrument tests cover local state, request
construction, receipt parsing, permission/boundary rejection and Compose
semantics; they do **not** prove any live-account send, forward, favorite write,
Moments publish, payment, call, media download, migration or notification flow.

### Current capability map (2026-12-26 integration, D1 unless noted)

- **Shell & navigation:** five tabs (消息 / 通讯录 / 发现 / PiliPlus / 我) in
  `WorkspaceShell.kt`; sign-in/QR/alias/account operations; zh/en/system language
  preferences and settings pages (`D1`). iOS-style standalone Favorites/Moments
  pages are reached through Discover/Me entries rather than one-to-one tabs.
- **Messaging & storage:** SQLite timeline/cursor/outbox/drafts, local search,
  event-driven foreground push (`start_push`/`takePushEvents`/`drainPush` with
  polling fallback; Track 1 `setPushWake`/`reprojectDeferred` wrappers remain
  uninvoked D0), quote/partial quote, recall/pat,
  mentions, typing, media/file/voice/sticker sending, forwarded records,
  Markdown/LaTeX, translation/OCR (chat image OCR local-first with explicit
  remote fallback; reachable Settings → 图片 OCR 与翻译 `TranslatePanel`), and
  batch media export (`D1`/`D2`; no media lease hides image/video candidates and
  disables gallery mode, with SAF-only file export). Moments streaming media
  matches the returned receipt, including an independent SHA-256 recomputation
  of the landed file. Background delivery is an opt-in
  `LiteTalkSyncService` (`dataSync` foreground service, ~15 s passive tick), not
  FCM/vendor push; leaving the foreground still pauses the session.
- **Calls & peripherals:** 1:1 audio/video, conference `create_conference`/
  `join_conference`, Telecom ConnectionService, incoming/outgoing RingBack and
  settings, Hearing-Aid assistant, PiP UI (`D1`). **PiP foreground-service
  keepalive is still missing**: Track 1 deleted the 0-reference
  `calls/video/CallVideoForegroundService.kt` that was never registered in the
  Manifest; registering/starting it is a follow-up.
- **Reactions & favorites:** Moments rich composer/interactions/sealed archive
  (`MomentsSealedArchive`), cloud favorites management/notes, and local
  favorites source (`D1`). Some standalone panels (`LocalFavoritesScreen`,
  `FavoriteCatalogScreen`, `EmojiStorePanel`, `MeServicesPanel`, `TopStoryPanel`,
  `GlobalSearchPanel`, `StickerHost`) exist in source but their main entry
  points were removed by `1e1cca60` and are currently unreachable.
- **Ecosystem:** Official Accounts + GetA8Key WebViewer, `web/` and `webview/`
  dual-track kept intact (Track 1 non-destructive decision), Channels/TopStory
  prefix streaming, Ting, text status, WeRun/CardPack, global search, QR scanner
  basics (`scanner/`; no new UI wiring merged by Track 1), Mini Program host and
  PiliPlus (`D1`).
- **Mini Programs (Track 3):** built-in offline assets for Silent Earth (3 files)
  and HowToLiveBetter (52 files): 3,248,875 bytes (3.10 MiB) uncompressed,
  1,547,512 bytes (~1.48 MiB) compressed in APK, loaded under the
  `https://appassets.androidplatform.net/miniprogram/` secure origin; explicit
  web fallback never silent; host polish and 4 unsupported capabilities
  explicitly degraded (Mini Game WebGL, RTMP live-pusher, native map overlay,
  real-time cloud DB Watch). `wx.cloud` covers init/callFunction/CRUD/file URLs
  over `operateWXData`; still no dual-thread logic/render isolation.
- **On-device OCR & translation (Track 3):** `com.google.mlkit:text-recognition-chinese:16.0.1`
  for offline Chinese OCR plus one-tap translation; timeout/cancel and honest
  unavailable fallback. It is reachable in two places: long-press a chat image
  (local ML Kit first; unavailable/failed/timeout shows a clear message and an
  explicit "改用远端识别" upload fallback) and Settings → 图片 OCR 与翻译
  (`TranslatePanel`, with back). Fixed OCR job-generation races, edit-during-
  translation overwrite, decoded-bitmap recycling on replace/clear/dispose/stale
  loads, ML Kit recognizer close on cancellation/timeout (`OcrTaskRunner`
  fake-callback tests assert a single close and timeout/cancel results),
  EXIF 5/7 transform order and EXIF OOM explicit failure contract (matrix +
  androidTest bitmap coverage).
  Contributes ~13.0 MiB uncompressed on arm64-v8a (11,064,544 B native +
  2,490,310 B bundled models; 13,019,224 bytes / 12.42 MiB compressed in this
  APK). Remote `ocr_image`/`voice_transcribe` remain available.
- **PiliPlus (Track 2):** Media3/ExoPlayer 1.5.1 (`media3-exoplayer`,
  `media3-exoplayer-dash`, `media3-exoplayer-hls`, `media3-ui`) replaces
  VideoView. Reachable `PiliPlusTabScreen` playback supports Bilibili DASH
  direct tracks (`.m4s` etc.) as merged `ProgressiveMediaSource` video/audio
  sources via `MergingMediaSource` — **not** MPD; only a real `.mpd` uses
  `DashMediaSource`, and Bilibili MPD manifest support is not claimed. `durl` /
  separately fetched `streamUrl` stay as explicit fallbacks with visible
  `onError` retry/web-play UI. Live HLS/FLV are classified explicitly, the live
  danmaku window follows `danmakuSpeed*1000`, and gesture/dataSaver switches
  drive controller touch-hide/timeout and ≤480P low-bandwidth selection.
  Reachable search is the legacy four-tab (video/live/bangumi/article) fixed
  page-1 non-WBI search. **D0 unreachable:** six-tab paginated WBI search
  (`PiliPlusSearchScreen`) and the new advanced settings page (`PiliPlusSettings`)
  live in the uncalled `PiliPlusTab` stack; the old/new PiliPlus subsystems are
  not merged in this round (L14 follow-up). HTTP media/data sources refuse
  cross-protocol redirects so Cookie/Referer are never replayed over https→http;
  the legacy PiliPlus API manually follows only validated HTTPS redirects and
  drops Cookie cross-origin; the new `PiliPrefs` default quality uses the
  canonical `pili_player_default_qn` key with legacy migration. Settings persist
  player/danmaku/gesture/dataSaver preferences; playback speed and sleep timer
  remain session-local. gRPC is deliberately not added on
  Android (REST+JSON+lightweight Protobuf danmaku reader; comment
  translation/search deferred).
- **Track 1 JNI & cache:** Rust→Android JNI bridges/wrappers completed for
  moments streaming media, push wake, deferred reprojection, direct-route
  interfaces, and video-stream detail + signal refcount. Per owner safety
  fallback, the new `setPushWake`/`releasePushWake`/`reprojectDeferred`/
  `prepareDirectProfile`/`isDirectProfile`/`openVideoStream` wrappers have **no
  production call sites (D0)**; `InboxController` keeps existing `start_push`/
  `takePushEvents`/`drainPush` and `AccountConnectionPanels` keeps existing
  `UploadPushNative` route management. The wake registry is mutex-protected,
  video-stream error buffers are cleared/NUL-terminated, and the wake callback
  safety relies on Rust holding its wake mutex across callback/removal. Build 144
  bounded remote image cache (default 24 MiB / 128 entries / 8 MiB per image)
  replaces emoji/official/topstory/avatar and `services/ServicesUi.kt` image
  loading; redirects are followed manually hop-by-hop with HTTPS/host validation
  (pure fetcher-driven unit tests cover 301/302 https→https, relative Location,
  https→http rejection, non-HTTP schemes and hop-limit), and bounded reads
  reject zero-read loops.
- **Track 1 late visibility fix:** Track 1's final commit `c338a523` was not in
  the initial integration cherry-pick set; it is now included on `dev2ios` as
  equivalent commit `f86b630d` (cherry-picked from `c338a523`). It aligns
  Moments publish visibility wire values in `MomentsWritePanels.kt` to
  `friends/only_me/visible_to/hidden_from` (matching Rust
  `moments::accepts_publish` and iOS `MomentsComposer`; previously
  `public/private/include/exclude` were rejected with `invalid_visibility`) and
  adds `MomentVisibilityWireTest` (2 `@Test`). Verified by targeted test and
  `compileDebugKotlin :app:assembleDebug` only; no clean full rerun.
- **CI workflow:** `.github/workflows/release-android-apk.yml` was added by Track
  1 and hardened in the second review round: read-only build job
  (`contents: read`, `persist-credentials: false`) separated from a
  `contents: write` publish job restricted to manual `workflow_dispatch` on
  `refs/heads/dev2ios`; `release_tag` passed via `env` and validated against a
  whitelist regex; all actions pinned to commit SHAs; publish runs are never
  cancelled by concurrency. It has **not been run on any remote**. No push, PR
  or release has been made for this integration branch.
- **Integration wiring:** `ChatScreen.kt` now passes its existing `readFile`
  callback into `ConversationMediaShelfDialog` (commit `141653f8`) so the Track 3
  SAF directory batch-export path can stream ordinary chat files instead of
  skipping them. MediaStore export still skips ordinary files by design.
  Android 8/9 (API 26–28) MediaStore saves request `WRITE_EXTERNAL_STORAGE`
  (manifest maxSdkVersion=28) with a SAF alternative; `IS_PENDING` publish
  updates are checked, early cancellation cannot stick in `Cancelling`, and SAF
  cleanup failures are recorded in the result summary.

## Prerequisites

| Tool | Version used here | Notes |
| --- | --- | --- |
| JDK | 17 | `kotlin.jvmToolchain(17)` |
| Android SDK | compileSdk/targetSdk 36 | `local.properties` → `sdk.dir` |
| Android NDK | 28.2.13676358 | pinned in `app/build.gradle.kts` |
| Gradle | 8.13 | wrapper in `gradle/wrapper` |
| Rust | 1.93.1 (repo `rust-toolchain.toml`) | `rustup target add aarch64-linux-android` |

`local.properties` is machine-specific and ignored by Git; write
`sdk.dir=/path/to/android-sdk` (this machine uses
`/opt/homebrew/share/android-commandlinetools`).

## Build

```sh
cd android
./gradlew assembleDebug            # arm64-v8a
./gradlew assembleDebug -Plitetalk.abis=arm64-v8a,x86_64   # add emulator ABI
```

Additional ABIs need their Rust targets first:

```sh
rustup target add x86_64-linux-android armeabi-v7a --toolchain 1.93.1
```

`-Plitetalk.abis` accepts `arm64-v8a`, `x86_64`, and `armeabi-v7a`; the mapping
to Rust triples lives in `app/build.gradle.kts`.

## How the shared core reaches Android

```
rust/  (xiaomei-protocol-bridge)
  │  cargo build --release -p xiaomei-protocol-bridge
  │      --target aarch64-linux-android        (Gradle task :app:cargoBuild)
  ▼
android/app/build/rust/<abi>/libxiaomei_protocol_bridge.a
  ▼
app/src/main/cpp/jni_bridge.c   thin hand-written JNI shim over the C ABI
  ▼
lib/arm64-v8a/libxiaomei.so
  ▼
Kotlin: dev.agentwechat.litetalk.native.XmNative
```

Deliberate choices, and why they differ from a "just port the Swift code"
approach:

- **No Rust `jni` crate.** The JNI layer is hand-written C compiled by the NDK
  (`app/src/main/cpp/jni_bridge.c`), so the shared crate keeps one plain C ABI
  (`xm_*`) for both platforms and the Android build adds no Rust dependency.
  The iOS app links the same archive through its own C header.
- **Per-ABI archives under `build/rust/<abi>/`**, selected in CMake with
  `${ANDROID_ABI}`, because AGP passes a single configure pass for all ABIs.
- **Static, `--release`, `-C link-arg`-free.** Symbols keep their `xm_` names;
  the Kotlin shim calls them through `@JvmStatic external fun`.
- **NDK linker is authoritative.** AGP links the JNI library with
  `-Wl,--no-undefined`, which is what caught the one real portability bug: the
  patched `wechat-platform` crate called `renameat2` through bionic, whose
  wrapper only exists from API 30. That crate now issues the syscall directly
  and falls back to `link(2)` on kernels older than 3.15, matching the musl
  path it already had.

## Host callbacks the core needs (Android side)

The Rust core is synchronous and platform-agnostic; where iOS calls
VideoToolbox or the Keychain, Android answers through the same C function
names, implemented in `jni_bridge.c` on top of Kotlin:

- **WXGF (HEVC) still decode — `xm_decode_wxgf_still`.** Rust parses the WeChat
  container, validates the VPS/SPS/PPS and hands over the slice NAL units.
  `WxgfStillDecoder` feeds them to `MediaCodec` (`video/hevc`), converts the
  decoder's `YUV_420_888` image to RGB888 and scales it into the canvas bound
  the Rust caller allows. The iOS implementation lives in
  `rust/crates/protocol-bridge/src/wxgf_decode.c` and is only built for
  ios/macos; the Android half of that contract is the C hook plus the Kotlin
  class. `rust/crates/protocol-bridge/src/build.rs` is unchanged. Decoder
  selection: hardware HEVC components refuse pictures below their minimum size
  at `configure`, so candidates are ordered by `isFormatSupported` and a
  software decoder takes small stills over (see Status). `lastFailure` records
  why the most recent decode returned null; the hook itself never throws.
- **Remembered session vault — `xm_vault_status|load|save|delete`.** The Rust
  side (`session_vault.rs`) now compiles its "platform store" backend on
  Android too. `AndroidKeystoreVault` generates a non-exportable AES-256-GCM
  key in Android Keystore and stores the ciphertext in app-private
  SharedPreferences under a per-slot key (`litetalk.vault.v1`). Return codes
  match what the Rust mapping already understands from iOS (`-25300` missing,
  `-26275` invalid). `LiteTalkApplication` installs the Context at startup; if
  it is missing the vault reports unavailable instead of throwing.
- **`xm_preview_picture`.** New C ABI entry (mirrored by
  `XmNative.previewPicture`) so the future UI can ask the core for a preview
  JPEG of arbitrary still bytes, WXGF included; the Rust side calls the same
  `pictures::preview` the iOS app uses.

Everything above runs on hardware — see Status for what is and is not verified.

## Session and QR enrollment (M1)

`dev.agentwechat.litetalk.native.RustSession` owns one `xm_session` handle.
Calls serialize on a lock, run on `Dispatchers.IO`, and are capped at the 2 MiB
reply limit the Rust side enforces. `close()` is idempotent: it revokes the
session through `xm_session_cancel` at once (which unblocks an in-flight call)
and frees the handle on a single daemon thread after the last call drains, so
the UI thread never waits on native teardown. `RustSession.discover` prepares a
DNS-only direct profile (`xm_session_prepare_direct_discovery`) and creates a
discovery session from a 16-byte installation id kept in
`SharedPreferences` (`installation.uuid`).

`login/LoginController` drives enrollment: `begin` with `qr_refreshes = 0`,
one `poll` per second while the QR is live, then `finish` after approval, which
in discovery mode returns the verified account and its paired route without
writing credentials. Nothing is accepted automatically: only the explicit
"确认保存此账号" button sends `accept_discovered`, and the account may not
overwrite an existing local record. Because JNI calls are blocking, a call
deadline is enforced by an IO watchdog that closes the session rather than
relying on `withTimeout` alone. The screen cancels enrollment when the activity
leaves `RESUMED`, when the keyguard is up, or on `ACTION_SCREEN_OFF`, and never
logs replies or credentials.

## Compose surface and signed-in workspace (M2)

`MainActivity` offers saved-account selection and per-device aliases, appearance
(system/light/dark), language and text-size preferences, permission status/
system-settings links, and the QR entry. Native diagnostics remain available.
Malformed preference types fall back through `AppPreferences`; `AppPreferencesTest`
was included in the 2026-12-21 M26 device run, but the current HEAD has no new
device run.

`InboxController` reopens the accepted route/vault binding, resumes from its
persisted SQLite cursor, then atomically commits each sync page and cursor before
publishing it. It retains the foreground session, catches up in batches of 50
pages, consumes `start_push`/`foreground_sync`/`takePushEvents`/`drainPush`, and
falls back to a three-second sync when caught up. Track 1 `setPushWake` /
`reprojectDeferred` wrappers remain uninvoked (D0). Leaving the foreground still
pauses the connection; background delivery requires the user to enable the
opt-in `LiteTalkSyncService` (`dataSync` foreground service, ~15 s passive tick).
There is no FCM or vendor push, so process-kill/offline delivery is not provided.

`MessageStore` scopes records by account/thread, retains opaque projections and
read/deferred/recall metadata, and records outbox attempts before submission.
Uncertain submissions recover as `needs_review`, never automatic resend. Queued
startup work becomes not submitted; safe terminal rows can restore text to a draft
without overwriting newer input. A per-thread draft persistence actor drains on
dispose. Chat history uses keyset reads with a 1000-message window and a separate
100-row per-thread outbox window. Search pages 50 results up to 1000 and can open,
scroll to and highlight a target in the latest 1000-message range.

`ChatScreen` renders selectable safe card metadata and explicit unsupported states.
It now wires rich messaging (quote/recall/pat/mentions/media/voice/stickers/
forwarded records), media shelf batch export, translation/OCR, and the
conversation tools panels. Chat image long-press OCR now tries local ML Kit on
the decrypted bitmap first, shows an explicit failure/unavailable/timeout prompt,
and lets the user choose remote `ocr_image` upload fallback; the full
`TranslatePanel` (text / offline image OCR / web translation) is reachable from
Settings "图片 OCR 与翻译" with a back handler; decoded OCR bitmaps are recycled
on replace/clear/dispose/stale loads, ML Kit closes its recognizer on cancellation/
timeout, and EXIF OOM now reports a failure instead of silently returning an
unrotated bitmap. Static image and finalized voice reads are bound to
current stored messages and the active account/session. `MediaReader` admits
bounded static previews and PCM WAVE; recall/payload or lease changes invalidate
previews. Text-send wiring exists, but actual online sending is unverified.
Account connection panels cover saved-device status, route refresh/coverage/TCP
probe via existing `UploadPushNative` management calls (the new RustSession
`isDirectProfile`/`prepareDirectProfile` wrappers remain D0 with no production
caller), logout journal and removal (`D1`), while these flows still need current
HEAD device/online acceptance.

## M3 — read features and guarded text favorite creation

Contacts support directory paging, classification/search, names/details, labels,
OpenIM and partial roster reads, plus friend requests, contact writes (remark/
description/tags/privacy/block/delete), group creation and group management
(`D1`; see the capability map above). `ContactDirectoryStore` is an account-
isolated SQLite presentation cache with allowlisted profile fields and
timestamps: a complete ordinary-directory snapshot may remove absent ordinary
IDs; partial OpenIM reads only merge. Cached data never grants send authority or
proves current membership. Its six cache tests passed in earlier device runs.

Cloud favorites support read paging/details and filtering of loaded records.
Pure-text create is wired through `CloudFavoriteCreate`: account-scoped durable
journal, persist-before-call, one in-flight operation and uncertainty lockout.
`CloudFavoritesScreen` additionally wires save-link, edit text/link, tags and
batch tags, attachments and `fetchAsset`; `CloudNoteEditorScreen`/`FavoriteNotes`
wire structured cloud-note editing and upload. Its six journal/state tests were
part of earlier device runs, but no actual cloud mutation was performed for
acceptance; local favorites source exists but its standalone entry is currently
unreachable (`D1`/wiring gap).

Moments support feed/refresh/more/details and separate author pages with exact
unsigned cursors, account/author validation and stale-response cancellation.
`MomentsWritePanels` wires rich posting (links/articles/music/Ting/mini-program/
Channels + visibility/location; visibility wire values are
`friends/only_me/visible_to/hidden_from` after the Track 1 late fix
`c338a523`→`f86b630d`), likes/comments/replies/deletions and the interactions
inbox; `MomentsSealedArchive` wires Keystore-sealed retained archive;
`InboxController` + Track 1 JNI wire moments streaming media downloads.
Fourteen earlier model/state tests passed on device, but current-HEAD real online
content, mutation and media delivery remain unverified (`D1`).

## M4 — bounded ordinary-file reads and explicit export

`MessageFileReader` admits only current stored ordinary-file projections up to
32 MiB. `xm_session_fetch_file_into_bounded` authenticates the message-bound plan
and enforces the admitted byte bound at the plaintext sink. A private staging file,
exact verified receipt, length and independently recomputed SHA-256 must agree
before the result can be offered. There is no independent file-offer/preflight ABI;
local metadata admission alone is not authenticated authority.

`MessageFileDialog` wires explicit download and Storage Access Framework
`CreateDocument` export. Choosing a destination does not start a copy; export is
explicit and lifecycle/cancellation cleanup removes incomplete artifacts. The
five-test MessageFileReader suite covers admission/name/receipt/JNI boundaries and
passed on device. Real network download, SAF provider behavior,
cancellation/recall/lease transitions and end-to-end export remain open.
Media sending (picture/original/video/original/voice/file/from-FD/sticker),
sticker picker/maker source, bounded remote image cache, and Track 3 batch media
export (MediaStore + SAF directory with progress/cancel/cleanup) are now source-
wired; integration commit `141653f8` passes `readFile` at the `ChatScreen` media
shelf call site so SAF can stream ordinary files. Second-round fixes add the
API 26–28 `WRITE_EXTERNAL_STORAGE` manifest/runtime flow with SAF fallback,
`IS_PENDING` update result validation, early-cancel completion fallback,
recorded SAF cleanup failures, and candidate/mode gating when no media lease is
available (SAF-only ordinary-file export). A full task center and device/
online export acceptance are still missing (`D0`/`D1`).

For subsequent device checks, use `adb install -r` for both APKs and run
`adb shell am instrument -w dev.agentwechat.litetalk.test/androidx.test.runner.AndroidJUnitRunner`.
This updates the app without the uninstall performed by the connected-test
task. Do not run a test reinstall against a valuable enrollment without a
separate test device or application id.

## M5 — forward, favorite writes and typing indicator (request level)

`ChatRequests.forwardPlan` classifies every selected row (text, photo, video,
file, sticker, rich card, record, contact, location, web link) and picks the
request the Rust core accepts: single text uses `send_forward_text` (16 KiB cap),
a single contact/location/web card uses `send_saved_card_forward`, a single
record uses `send_saved_record_forward`, a single `separate` rich card uses
`send_saved_rich_forward`, and media or any multi-row selection uses
`send_combined_forward`. Contacts cannot be combined and a kind-87 rich card
without url/title/des cannot be combined, so those selections are refused
instead of being sent in a shape the core would reject. Media rows must pass
`MediaNative.forwardSourceEligible` on the source lookup; an expired or
unsupported source is blocked with a reason. The target picker is host-provided
(`InboxScreen`).

`runFavorite` dispatches on `favoriteDecision` to the text, link, location,
chat-image and chat-video `cloud_favorite_write` constructors. Delete,
edit-text, edit-link, set-tags, batch-delete and batch-add-tags constructors
exist in `ChatRequests`, and `CloudFavoritesScreen` now exposes edit-text,
edit-link, single delete and tag/batch-tag entry points; batch-delete UI and the
catalog/batch panels still need wiring, and no online mutation is verified.

`TypingIndicatorController` (5 s refresh, 6 s idle stop) drives
`InboxController.sendTyping` → `send_typing` as best effort; a failure never
blocks input or sending.

All three have request-construction/state coverage (Track 1–3 add more host
  tests: 1,420 host unit tests on this branch), but no online forward, favorite
mutation or typing delivery has been observed on a device. Static host test
count is now 1,422 after the Track 1 late `MomentVisibilityWireTest` (targeted
run only).

## Roadmap

The 2026-12-21 M26 device run (61 suites / 734 tests) is the last recorded
full device baseline; 2026-12-22–26 feature batches and Track 1–3 are source-
wired but have no current-HEAD device records. Compilation ≠ device pass ≠
online acceptance.

1. **Current-HEAD device regression:** build `assembleDebug` +
   `assembleDebugAndroidTest`, install with `adb install -r`, and record the new
   suite/test/failure counts (do not reuse the 734-test M26 snapshot).
2. **Track 1 follow-up:** verify moments streaming media incl. independent
   SHA-256 mismatch rejection, bounded remote image cache limits, manual
   redirect hop validation and cleanup; wire the D0 wrapper-only `setPushWake`/
   `reprojectDeferred`/`isDirectProfile`/`prepareDirectProfile`/`openVideoStream`
   flows only when a tested product caller is added; implement/register PiP
   foreground-service keepalive; verify web/ + webview/ dual-track and scanner
   basics.
3. **Track 2 follow-up:** device-test PiliPlus Media3 playback (DASH direct
   tracks, durl/`streamUrl` fallback, HLS/FLV), cross-protocol redirect refusal,
   onError retry, speed/danmaku/sleep timer/gesture/dataSaver settings behavior
   and the reachable four-tab search; six-tab paginated WBI search and the new
   settings page remain D0 unreachable (wire them or remove them explicitly);
   converge the old/new PiliPlus subsystems (L14); live Bilibili login/playback/
   WeChat share; keep gRPC iOS-only and evaluate comment translation/search later.
4. **Track 3 follow-up:** device-test both bundled mini-programs, the four
   explicit unsupported-capability degradations, synchronous `wx.*` APIs/storage
   JSON types, runtime local-asset isolation and retry teardown; on-device chat
   OCR local-first path + explicit remote fallback, Settings `TranslatePanel`
   entry, EXIF 5/7 bitmap orientation, bitmap recycle/ML Kit cancellation/EXIF
   OOM messaging, permission/timeout/missing-runtime degradation and one-tap
   translation; and MediaStore (including API 26–28 permission flow)/SAF batch
   export including ordinary-file `readFile` streaming, no-lease gating, cancel
   and cleanup-failure reporting.
5. **Online acceptance matrix:** real WeChat account send/recall/forward/favorite
   write/Moments publish/payment/call/LAN migration/notifications, recorded with
   commit, device, API, account type, expected/actual and redacted logs.
6. **Deferred wiring gaps:** chat migration `ChatMigrationScreen` must persist
   drained `messages`/`mediaImports` through `onImportBatch`/`onCacheMedia`;
   Discover Moments red dot (`MomentsFeedReadState`); unreachable standalone
   panels (`LocalFavoritesScreen`, `FavoriteCatalogScreen`, `EmojiStorePanel`,
   `MeServicesPanel`, `TopStoryPanel`, `GlobalSearchPanel`, `StickerHost`) either
   reattach entry points or be explicitly removed; mini-program dual-thread logic/
   render isolation, WebGL mini-games, RTMP live-pusher, native map/camera overlay
   and real-time cloud DB Watch remain D0. Deferred review items: remote image
   cache singleflight (second-review L10 optional optimization), old/new PiliPlus
   subsystem convergence (L14), third-party built-in asset LICENSE/attribution
   (L-04), hardcoded Chinese i18n sweep (L-05), NotificationCenter alert-policy
   equivalence tests (L-10), and broader P0/P1 device coverage (Media3 playback,
   non-zero-handle JNI, Track 3 UI/I/O, MiniProgram WebView/JSAPI, Track 4
   historical wiring gaps).

## Feasibility background

`docs/android/FEASIBILITY.md` holds the pre-change assessment: which parts are
portable, which are iOS-only (Keychain, UNUserNotificationCenter, AVFoundation,
App Intents, SwiftUI-specific presentation), and the risk table for the
protocol core. Its "iOS-only" list is being worked down: the Keychain and the
VideoToolbox WXGF decoder now each have an Android implementation of the same
host callback, as described above.
