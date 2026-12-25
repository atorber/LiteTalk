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

## Status: Shared Rust core (`agent-wechat` v4.14.0 / Build 145) & Batches 1–7 parity

Updated 2026-12-25. Android independently connects through the shared Rust core
in `../rust/` and now implements Batches 1–7 of the iOS parity roadmap (see
[`../ANDROID_IOS_PARITY_TODO.md`](../ANDROID_IOS_PARITY_TODO.md)):

- **Messaging & sync**: Event-driven foreground push (`start_push` / `foreground_sync` / `foreground_heartbeat`), SQLite timeline & cursor, local message search, typing indicators, partial-text quoted replies across text, image, video, voice, and sticker messages (outgoing & incoming `embeddedQuote.partialText` display), recall & pat recall, forwarded-record nested avatars/media, conversation media shelf, batch export & Save to Gallery, `@me` mention history, OCR, and rich Markdown/LaTeX rendering.
- **Media, Favorites & storage**: Multi-image sending (up to 9), original image & original video sending, hold-to-talk / slide-to-cancel voice recording with waveform, full Emoji Store (`EmojiStorePanel`, `EmojiStoreLibrary`, `StickerHost`) integrated in Me & the chat sticker tray, per-account LRU disk media cache (`AccountMediaCache`, 128 MiB / 512 items) with automatic prefetch, Moments & Cloud Favorites media viewing, rich-block cloud note editing, `FavoriteCatalogScreen` tag catalog management, and device-only `LocalFavoritesScreen` + chat multi-select `ChatRecordFavoriteDialog`.
- **Calls & RingBack**: Incoming `callEvents` wiring (including legacy type-50 VoIP voice calls via Rust `call_voice/legacy.rs`), 1:1 HD 720p@24fps video uplink (with 480p@15fps fallback; group conferences stay 480p@15fps), multi-party conference calls (`create_conference` / `join_conference`, 7 conference video FFI hooks & audio preview), call diagnostics, Care Quick Call direct dialing (`CareQuickCallPanel`), and persisted per-account / friend-exclusive RingBack interval playback (`RingBackManager`).
- **Contacts, Moments, Services & Discover**: Incremental contact sync, Pinyin initial search, New Friends requests & badges, Moments unread dot & `momentFeedRead` / `momentsPending` sync, full `MeServicesPanel` (WeRun, Red Packet Covers, Invoice Titles, Subscribe Messages, Care Quick Call), full `TopStoryPanel` & `GlobalSearchPanel`, Camera2 + ZXing QR scanner, Channels streaming/cover loading, Ting foreground playback service (`TingPlaybackService`), Nearby People & Shake, Mini Program runtime (`miniprogram_attr_*`, page stack, child Mini Program launch stack with `referrerInfo`, `navigateToMiniProgram` / `openEmbeddedMiniProgram` / `navigateBackMiniProgram`, `openBusinessView` with Build 145 `weappGetPhoneNumber` fallback), PiliPlus (Bilibili) tab with Canvas danmaku, location picker / live location sharing, profile & multi-device management, desktop AppWidget, and system `ACTION_SEND` / `ACTION_SEND_MULTIPLE` share receiver.
- **Remaining Android vs iOS UI gaps**: Secondary standalone `MomentsRetention*` / `MomentsMediaViews` / `PrivateConversation*` files removed in `f46f011b` remain replaced by the slimmer `MomentsScreen` and `PrivateChatScreen` (`PrivateMessageCodec` matches iOS JSON escaping), and Mini Games / Skyline / built-in demos remain iOS-only.

### Baseline hardware instrumentation evidence (2026-12-19)

Before Batches 1–6 were added, `assembleDebug` and `assembleDebugAndroidTest`
succeeded and every suite then in `androidTest` (33 suites, 348 tests) passed on
Samsung RFCW70RX3VA (the table below is preserved as that baseline snapshot; it
does not yet cover the newer Batch 1–6 features or live-account online flows):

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

How the 348 were run, and what that evidence does not cover:

- The 32 non-Compose suites (329 tests) passed in one uninterrupted
  `am instrument` run.
- `PyPrimitivesTest` uses `createComposeRule`, which needs the app in the
  foreground. Its 19 tests passed in three segments (5 + 1 + 13) because two
  whole-package runs were interrupted when another app took the foreground and
  the app had to be released. No test failed; the split is foreground
  contention, not a product result.
- `cargo test --workspace` in `rust/` passes 536 tests (370 protocol bridge,
  60 favorites, 52 compat, 48 moments, 4 payments, 2 rpc), 0 failed.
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
No new real message sending, network media download, cloud mutation, populated
Moments content, or online process-restart recovery is claimed here. The current
scope still lacks media sending, stickers, calls, private conversations, complete
notifications/background push, and most contact/group/favorites/Moments/payment
writes. Large WXGF, other vendors/API levels and emulator ABIs need device evidence.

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
(system/light/dark), text-size preferences, permission status/system-settings
links, and the QR entry. Native diagnostics remain available. Malformed preference
types fall back through `AppPreferences`; the new regression suite is compiled
but not device-run.

`InboxController` reopens the accepted route/vault binding, resumes from its
persisted SQLite cursor, then atomically commits each sync page and cursor before
publishing it. It retains the foreground session, catches up in batches of 50
pages and syncs every three seconds when caught up. Leaving the foreground closes
the connection. This is polling, not a completed long-lived push/background design.

`MessageStore` scopes records by account/thread, retains opaque projections and
read/deferred/recall metadata, and records outbox attempts before submission.
Uncertain submissions recover as `needs_review`, never automatic resend. Queued
startup work becomes not submitted; safe terminal rows can restore text to a draft
without overwriting newer input. A per-thread draft persistence actor drains on
dispose. Chat history uses keyset reads with a 1000-message window and a separate
100-row per-thread outbox window. Search pages 50 results up to 1000 and can open,
scroll to and highlight a target in the latest 1000-message range.

`ChatScreen` renders selectable safe card metadata and explicit unsupported states.
Static image and finalized voice reads are bound to current stored messages and
the active account/session. `MediaReader` admits bounded static previews and PCM
WAVE; the dialog exposes explicit preview/play actions. Recall/payload or lease
changes invalidate previews; these UI/network transitions still need end-to-end
verification. Text-send wiring exists, but actual online sending is unverified.
Device approval, route refresh and full authorization-removal flows remain open.

## M3 — read features and guarded text favorite creation

Contacts support directory paging, classification/search, names/details, labels,
OpenIM and partial roster reads. `ContactDirectoryStore` is an account-isolated
SQLite presentation cache with allowlisted profile fields and timestamps: a
complete ordinary-directory snapshot may remove absent ordinary IDs; partial
OpenIM reads only merge. Cached data never grants send authority or proves current
membership. Its six cache tests passed on device.

Cloud favorites support read paging/details and filtering of loaded records.
Pure-text create is wired through `CloudFavoriteCreate`: account-scoped durable
journal, persist-before-call, one in-flight operation and uncertainty lockout.
Its six journal/state tests are part of the 70 device-passed tests, but no actual
cloud mutation was performed for acceptance. Other favorite edits/deletes and
structured notes remain open.

Moments support feed/refresh/more/details and separate author pages with exact
unsigned cursors, account/author validation and stale-response cancellation.
Fourteen model/state tests passed on device; real online content and media remain
unverified. Posting, likes/comments mutations and durable Moments archives are
not complete.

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
Video/original-image FD plumbing is not a complete product download flow. Media
sending, sticker pipelines and a full cache/task center are still missing.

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
exist in `ChatRequests` but have no UI entry yet.

`TypingIndicatorController` (5 s refresh, 6 s idle stop) drives
`InboxController.sendTyping` → `send_typing` as best effort; a failure never
blocks input or sending.

All three are covered by request-construction and state tests only. No online
forward, favorite mutation or typing delivery has been observed on a device.

## Roadmap

1. **M1 — session foundation:** QR/Keystore/native session paths have historical
   hardware evidence; complete recovery and account-management edge cases remain.
2. **M2 — messaging foundation (partial):** SQLite timeline, cursor/outbox/drafts,
   text-send wiring and local search exist; online populated-message and send/
   restart acceptance, unread behavior and full receive scheduling remain open.
3. **M3 — features (partial):** contacts/favorites/Moments reads, author pages,
   settings and guarded text-favorite creation are wired; full content/media and
   mutation acceptance and all remaining iOS feature groups are tracked in PARITY.
4. **M4 — files/media (partial):** bounded ordinary-file staging/SAF export plus
   explicit image/voice readers exist and their regression suites now have
   device passes; network/lifecycle/export acceptance is still required.
5. **M5 — forward/favorite/typing (request level):** classification, request
   construction and host wiring exist with device-passed tests; no online
   forward, favorite mutation or typing delivery is verified.

## Feasibility background

`docs/android/FEASIBILITY.md` holds the pre-change assessment: which parts are
portable, which are iOS-only (Keychain, UNUserNotificationCenter, AVFoundation,
App Intents, SwiftUI-specific presentation), and the risk table for the
protocol core. Its "iOS-only" list is being worked down: the Keychain and the
VideoToolbox WXGF decoder now each have an Android implementation of the same
host callback, as described above.
