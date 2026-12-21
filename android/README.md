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

## Status: M2 messaging foundation, M3 reads, M4 bounded files, M5 forward/favorite/typing wiring and message actions, M6 group-management and contact-write dialogs, M7 Moments interaction writes, M8 Moments interaction inbox, M9 Moments publishing, M10 media sending, M11 friend requests and group creation, M12 sticker library, M13 cloud favorite management and cloud notes, M14 voice and group calls (request/UI level), M15 private conversations (protocol + UI level), M16 notification alerts and background receive (request/UI level), M17 payment cards, red-packet claims, transfers and group collection detail (request/UI level), M18 in-app WeChat web viewer (GetA8Key + WebView, request/UI level), M19 account logout journal, route refresh and diagnostics (request/UI level), M20 interface language (system / Simplified Chinese / English, host tests only), M21 Moments share links and forwarded record entries (host tests only), M22 Moments media browsing (grid, viewer, album save; host tests only), M23 dev2ios surfaces: five workspace tabs, Discover and Me, PiliPlus, official accounts, profile, QR scanner, search and mini programs (host tests only), M24 mentions, Markdown/LaTeX, paste composer, Moments retention, media cache, local favorites, video calls, text status, card wallet, emoji store, services, radar / group directory, chat migration, translation, TopStory and location (host tests only), M25 Channels video download, verification and playback (host tests only), M26 device acceptance run on Samsung SM-F9460 / Android 16: 59 non-Compose suites 713 tests, ContactWriteDialogsTest 2, PyPrimitivesTest 19 by method

Updated 2026-12-21. Android independently connects through the shared Rust core.
It now has a SQLite message timeline and cursor, text outbox and controlled durable
drafts, local message search, read-only contacts/cloud favorites/Moments (including
author pages), settings and account selection, inert rich-card text, explicit
static-image/voice previews, and a bounded ordinary-file download/SAF export path.
These are partial implementations; full iOS parity remains open. See the detailed
[source and acceptance matrix](../docs/android/PARITY.md). After merging PR #2, the first
action-porting batch adds real Chat menu forms for pat, group notes, contact cards, link
sharing and music sharing (request construction and UI wiring only; online delivery is not
verified; see PARITY sections 15-16). The second action-porting batch adds a
group-management dialog from the chat header (snapshot, group name / my nickname /
announcement / remark, invite or remove members, saved-to-contacts, QR view, leave)
and contact-detail dialogs for remark, Moments privacy and contact removal. These
cover request construction and UI state machines only; online delivery is not
verified (see PARITY section 17).

M7 adds versioned Moments interaction writes: like/unlike, comment and reply,
delete own comment and delete own post, each gated on the version of a freshly
read detail and locked for a fresh read after any unconfirmed outcome (see
PARITY section 18). Publishing a post and the interaction inbox are still open.
PARITY section 18). M8 adds the interaction inbox on top of a local ledger
(see PARITY section 19). Publishing a post is still open.
M9 adds Moments publishing (text, 1-9 images, one video, friends/only-me
visibility) through the JNI publish channel with a durable one-shot ledger
(see PARITY section 20). M10 adds media sending to a chat: pictures (groups
of up to 9), one video, ordinary files and voice recording, all through the
same outbox and receipt rules as text (see PARITY section 21). M11 adds friend
finding and requests (with a local anti-duplicate journal), the new-friend list
fed by sync pages, and group creation from selected contacts (see PARITY
section 22).

Per the current instruction to defer hardware testing until every feature is
aligned, the M7-M14, M16 and M17 tests are only compiled so far and M18 / M19 / M20 / M21 / M22 / M23 are checked by host tests only: no device run and no
online Moments, media, friend/group, sticker, favorite or notification delivery is
claimed. M15 and M16 have host evidence: the M15 codec opens the Swift test
vectors in 「:app:testDebugUnitTest」 and the Swift side opens what Android sealed,
and the M16 alert policy runs its vectors in the same task. Everything that
touches the Keystore, biometrics, notifications, the foreground service or the
UI is compile-only.

`assembleDebug` and `assembleDebugAndroidTest` succeed. Every suite in the
`androidTest` source tree as of the last device run (37 suites, 397 tests) has
at least one recorded device pass on Samsung RFCW70RX3VA (see the rerun note
below); the suites added afterwards (MomentsWriteRequestsTest,
MomentsInteractionsModelTest, MomentsInteractionsControllerTest, the Moments
publish suites, chat/MediaSendRequestsTest, contacts/FriendRequestsTest and
contacts/FriendRequestLedgerTest) compile but have no device pass:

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
| FeatureRequestBindingTest | 15 |
| contacts/GroupManagementRequestsTest | 16 |
| contacts/ContactWriteRequestsTest | 12 |
| contacts/ContactWriteDialogsTest (Compose) | 2 |
| HostCallbackTest | 8 |
| SessionBridgeTest | 2 |
| chat/ChatActionRequestsTest | 35 |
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
| workspace/AvatarCacheTest | 3 |
| workspace/ConversationFilterTest | 11 |
| workspace/DirectoryMetadataBatchTest | 12 |
| workspace/ReadReceiptTest | 9 |
| workspace/ThreadPreferencesTest | 18 |
| workspace/WorkspacePreferencesTest | 7 |
| pyui/PyPrimitivesTest (Compose) | 19 |
| **Total** | **397** |

How the 397 were run, and what that evidence does not cover:

- The 35 non-Compose suites (376 tests) passed in one uninterrupted
  `am instrument` run.
- `ContactWriteDialogsTest` (2 Compose tests) passed in a separate foreground
  run. After the device reconnected, `PyPrimitivesTest`'s 19 Compose tests were
  re-run by method and all 19 passed in this round: four passed in a five-method
  group before the fifth stalled (that method then passed alone), eleven of the
  remaining fourteen passed in single-method runs, and the last three timed out
  at 30 s of screen sleep and passed after `svc power stayon usb`. This is
  method-segmented evidence, not one continuous run; grouped Compose runs
  stalled in this environment.
- `cargo test --workspace` in `rust/` passes 796 tests (470 protocol bridge,
  92 compat, 62 favorites, 98 miniprogram, 65 moments, 4 payments, 5 rpc), 0 failed.

Compilation is not a device pass, and no acceptance checkbox is marked complete
on that basis. These suites exercise local state, request construction and
boundary rejection; they do not prove any online send, forward, favorite write
or typing delivery. The message action forms cover request construction and seed
validation only, without an online send receipt or animation test. The batch-B
group-management and contact-write dialogs cover request construction and UI
state guards only, without online acceptance.

Compiled-only suites added since (not counted in the 397):

| Compiled-only suite | Tests |
| --- | ---: |
| moments/MomentsWriteRequestsTest | 16 |
| moments/MomentsInteractionsModelTest | 9 |
| moments/MomentsInteractionsControllerTest | 11 |
| chat/MediaSendRequestsTest | 18 |
| moments/MomentsPublishRequestsTest | 22 |
| moments/MomentsPublishLedgerTest | 18 |
| moments/MomentsPublisherTest | 14 |
| contacts/FriendRequestsTest | 19 |
| contacts/FriendRequestLedgerTest | 8 |
| stickers/StickerLibraryTest | 21 |
| stickers/StickerLibraryJournalTest | 15 |
| favorites/FavoriteManagementTest | 40 |
| favorites/FavoriteNotesTest | 26 |
| favorites/FavoriteCreatorTest | 20 |
| native/FavoriteAssetReaderTest | 8 |
| calls/CallRequestsTest | 14 |
| calls/CallNoticesTest | 7 |
| calls/CallActionLedgerTest | 5 |
| privatechat/PrivateMessageCodecTest | 9 |
| privatechat/PrivateVaultTest | 7 |
| privatechat/PrivateKeyBlobTest | 1 |
| privatechat/PrivateEnvelopeAndWavTest | 3 |
| PrivateThreadDestructionTest | 2 |
| payments/PaymentRequestsTest | 20 |

Host-only suites (run without a device with ":app:testDebugUnitTest", passed 2026-12-21): "test/java/dev/agentwechat/litetalk/privatechat/PrivateMessageCodecInteropTest" — 2 tests; "test/java/dev/agentwechat/litetalk/notify/MessageAlertsTest" — 12 tests; M18 (2026-12-21): "test/java/dev/agentwechat/litetalk/web/WebPolicyTest" — 5, "test/java/dev/agentwechat/litetalk/web/WebA8KeyRequestsTest" — 6 and "test/java/dev/agentwechat/litetalk/web/WebNavigationTest" — 6 tests; M19 (2026-12-21): "test/java/dev/agentwechat/litetalk/workspace/RouteBindingsTest" — 7, "test/java/dev/agentwechat/litetalk/workspace/AccountLogoutJournalTest" — 9 and "test/java/dev/agentwechat/litetalk/settings/AccountOperationsTest" — 8 tests; M20 (2026-12-21): "test/java/dev/agentwechat/litetalk/i18n/AppLanguageTest" ; M21 (2026-12-21): "test/java/dev/agentwechat/litetalk/moments/MomentShareLinkTest" — 6 and "test/java/dev/agentwechat/litetalk/chat/ForwardedRecordsTest" — 9 tests; M22 (2026-12-21): "test/java/dev/agentwechat/litetalk/moments/MomentsMediaTest" — 11 tests; M23 (2026-12-21): official 8 files / 133 tests, piliplus 7 / 78, profile 2 / 67, miniprogram 4 / 76, scanner 3 / 24, search 3 / 29 and "test/java/dev/agentwechat/litetalk/workspace/QrResultRoutingTest" — 4 tests; M24 (2026-12-21): richtext 3 / 119, translate 4 / 93, status 4 / 87, composer 5 / 73, topstory 6 / 61, migration 4 / 61, location 3 / 56, emojistore 5 / 52, wallet 3 / 47, mentions 5 / 45, mediacache 2 / 43, radar 2 / 40, services 6 / 40, calls/video 5 / 37, favorites/local 3 / 18 and "test/java/dev/agentwechat/litetalk/moments/MomentsRetentionTest" — 15 tests. M25 (2026-12-21): "test/java/dev/agentwechat/litetalk/channels/ChannelsPlaybackTest" — 7 tests.

Earlier hardware evidence on Samsung SM-F9460 / Android 16 / arm64 included the
native loopback, Keystore callbacks, WXGF 32×24 software-HEVC fallback, real QR
enrollment, and resume with an empty sync response. It did not prove a populated
inbox. A malformed synthetic route only exercised rejection UI and was removed.
No new real message sending, network media download, cloud mutation, populated
Moments content, or online process-restart recovery is claimed here. The current
scope still lacks calls, private conversations, complete
notifications/background push, and most contacts/group/favorites/Moments/payment
writes beyond the bounded batch-B dialogs. Large WXGF, other vendors/API levels
and emulator ABIs need device evidence.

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

## M6 — group management and contact writes (request/UI level)

The chat header now opens `GroupManagementDialog` for a bound room. It loads an
`open_group_management` snapshot (version and roster), then builds versioned,
fresh-operation writes for group rename, my nickname, announcement set/clear,
remark, invite or remove members, saved-to-contacts and leave. `group_qrcode`
is displayed as an image only (no save/expiry flow). Local validators mirror the
upstream announcement limits (length, bidi and newlines) and roster/role rules.

Contact detail now exposes dialogs for remark, Moments privacy (chat-only / hide
my Moments / hide their Moments) and contact removal. Both groups use `open_*` →
`submit_*` with an operation id; after `needs_review`, `approvalRequired`, a
partial non-terminal outcome, a malformed reply or an exception, the dialog
locks further writes and asks for a fresh read instead of retrying. The contact
flows require closing and reopening the dialog to reload the baseline.

Files: [GroupManagementRequests.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/GroupManagementRequests.kt), [GroupManagementDialog.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/GroupManagementDialog.kt), [ContactWriteRequests.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/ContactWriteRequests.kt), [ContactWriteDialogs.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/ContactWriteDialogs.kt), plus the [ChatScreen.kt](app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) header entry and [ContactsScreen.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsScreen.kt) detail entries.
New tests: contacts/GroupManagementRequestsTest (16), contacts/ContactWriteRequestsTest (12), contacts/ContactWriteDialogsTest (2, Compose), FeatureRequestBindingTest (15, +3).

No online group or contact mutation was exercised. In particular, no permission
change, server readback, group leave delivery, privacy-setting combination, QR
expiry/save, contact label browse/completion or contact-delete local-history
semantics is claimed. All acceptance boxes remain unchecked.

## M7 — Moments interaction writes (request/UI level)

The Moments detail now carries a write panel next to the read actions. Every
write echoes the `version` of the detail that was just read, plus a fresh
lowercase UUID operation, into a `moments_submit` intent
(`like` / `unlike` / `comment` / `delete_comment` / `delete_post`). The panel
only offers like when `liked` is `false`, unlike when it is `true`, and refuses
both when the service did not report a like state, because the core rejects a
mismatched like state instead of guessing.

Replies carry the target's `username`, `id` and `id2` verbatim and are only
offered when that triple still identifies exactly one comment in the loaded
detail; a comment without any id cannot be replied to. Deletion is limited to
own comments (or any comment under an own post) and own posts.

`accepted` applies the returned snapshot/post and unlocks editing. Anything
else - `not_submitted`, `needs_review`, `rejected`, an `approval_required`
envelope, a mismatched or malformed reply, or an exception - locks the panel
and asks for a fresh detail read; the app never retries on its own. A write
interrupted by backgrounding or closing the detail also locks and reports an
unknown result instead of resubmitting.

Files: [MomentsWriteRequests.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsWriteRequests.kt), [MomentsWritePanel.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsWritePanel.kt), plus [MomentsScreen.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt) and [MomentsModel.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsModel.kt) for the new comment/post fields and the state lock.
New tests: moments/MomentsWriteRequestsTest (16) and MomentsModelTest (17, +3).
They compile; they have not been run on a device yet.

Not implemented in this batch: publishing (text/images/video, visibility,
location and media upload). The interaction inbox with unread/read marking
landed in M8. `moments_forget` has a constructor but no UI entry.

## M8 — Moments interaction inbox (local ledger)

The Moments tab header now carries an inbox entry with an unread badge. The
inbox is built from a local ledger, not from a server-side notification list:
the shared Rust core has no action that reads that list, so the client
accumulates the `interactions` of every `moments_sync` reply into a SQLite
blob (`moments_interactions`, MessageStore schema v3) together with the sync
cursor.

- One `moments_sync` per trigger; `has_more` is not chased. The request carries
  only the host-injected `generation` plus the base64 cursor when one exists,
  never an account. A reply whose cursor decodes to nothing while the ledger
  holds a cursor, a foreign `kind` or account, a missing body, or a base64
  cursor above 4096 bytes is rejected and leaves memory and ledger untouched.
  A failed ledger commit does the same.
- Merging de-duplicates by interaction id, keeps the newest 300 and counts as
  unread only entries from other people that are newer than the stored
  read-through watermark; own interactions never raise the badge.
- Local-first marking: the ledger is committed before memory changes, so a
  failed commit keeps the unread state and sends no protocol. `moment_notices_read`
  is sent only when the watermark actually advances and stays within
  `now + 300 s`; an unconfirmed or failed reply keeps the local read and says
  other devices have not confirmed. Clear only empties the local list and
  keeps cursor and watermark.
- Opening an entry marks it read locally first, then opens the post detail by
  id; an id that is not a canonical non-zero u64 reports an invalid target
  instead of loading a placeholder post.

Files: [MomentsInteractionsModel.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsInteractionsModel.kt), [MomentsInteractionsController.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsInteractionsController.kt), [MomentsInteractionsScreen.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsInteractionsScreen.kt), plus [MessageStore.kt](app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt) (v3 ledger with an optimistic prior-blob check), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (host), [WorkspaceShell.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) and [MomentsScreen.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt) wiring.
New tests: moments/MomentsInteractionsModelTest (9) and moments/MomentsInteractionsControllerTest (11). They compile; they have not been run on a device yet.

Not covered: the remote read watermark that arrives with message pages
(`momentNoticesRead`, `readControls` op 7) is not consumed, nothing triggers a
background sync, the tab itself has no badge (only the Moments header), and
whether the `moments` snapshot inside a sync reply is identical to a feed
reply was not confirmed. Publishing is still open.

## M9 — Moments publishing (one-shot ledger + JNI publish channel)

The Moments header has a compose entry. It opens a composer for text, 1-9
images or one video (not both), with friends / only-me visibility. The post is
sent through the new `publishMoment` JNI bridge in one native call (control =
`{generation, intent}`, media passed as byte arrays), which the Rust core
guards as a one-shot write: an operation is recorded before any network I/O,
so the same operation can never be published twice.

- Pictures are always re-encoded to JPEG (4 B..4 MiB) by 2400/1800/1200
  steps; a PNG is never uploaded as-is. Video is not transcoded: only MP4 up
  to 16 MiB and 120 s is accepted, with a poster frame generated at 0 s
  (320/260/200 long edge, 4 KiB..192 KiB).
- The durable ledger (`PreferencesMomentsPublishJournal`, SharedPreferences,
  128 KiB cap) records prepared → submitting → outcome for one pending post per
  account. `createdAt` is reserved strictly monotonic and at most 60 s ahead; a
  clock that jumped backwards locks publishing until the system time is fixed.
- `accepted` or `accepted_sync_pending` clears the draft and the list refreshes;
  `not_submitted` / `rejected` undo the reservation and keep the draft;
  `needs_review`, an exception, or an interrupted wait locks the entry and asks
  the user to confirm the result in the official client before unlocking. A
  record found in `submitting` after a restart is downgraded to `needs_review`
  and stays locked.
- A confirmation dialog asks "Only publish this post once?" before sending.

Files: [MomentsPublishRequests.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsPublishRequests.kt), [MomentsPublishLedger.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsPublishLedger.kt), [MomentsPlatformContext.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsPlatformContext.kt), [MomentsOutgoingMedia.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsOutgoingMedia.kt), [MomentsComposer.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsComposer.kt), plus [MomentsScreen.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsScreen.kt) (entry and published notice), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (`publishMoment`), [WorkspaceShell.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) (transport) and the JNI bridge ([jni_bridge.c](app/src/main/cpp/jni_bridge.c), [XmNative.kt](app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt), [RustSession.kt](app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt)).

Not covered: location, share cards, visible_to / hidden_from visibility, remind
users, a media upload progress indicator, and online delivery. The tests
compile; they have not been run on a device.

## M10 — Media sending (pictures / video / file / voice)

The chat composer has attachment entries for pictures (up to 9, multi-select),
one video, a file and voice recording (16 kHz mono PCM, at most 60 s, runtime
RECORD_AUDIO permission). They reuse the text outbox: SQLite stores only the
control metadata (the bubble shows "[图片]" / "[视频]" / "[文件] name" /
"[语音] n″"), the bytes go straight to the native call and are never stored.

- Pictures are downscaled and re-encoded to JPEG ≤ 4 MiB (2400/0.89 →
  1800/0.80 → 1200/0.73). A group of N ≥ 2 shares `image_group_id` and
  `image_group_count` and is submitted one by one; the group stops at the
  first non-accepted item, and nothing is retried automatically.
- Video is not transcoded: non-MP4, over 16 MiB, or outside 1..120 s is
  rejected with a reason. A poster frame is generated as for Moments.
- Voice is captured with AudioRecord in one take; PCM must have an even length
  and stay within 3 200..1 920 000 bytes. It is sent as one message, not as
  SILK segments.
- Receipts map exactly like text: `accepted`, `rejected`, `not_submitted`,
  `needs_review`; a null reply is `needs_review` and the notice says the result
  is unconfirmed, not that it failed.

Files: [MediaSendRequests.kt](app/src/main/java/dev/agentwechat/litetalk/chat/MediaSendRequests.kt), [ChatOutgoingMedia.kt](app/src/main/java/dev/agentwechat/litetalk/chat/ChatOutgoingMedia.kt), [ChatScreen.kt](app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) (attachment menu, pickers, recording), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (send functions), [InboxScreen.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt) (wiring) and [AndroidManifest.xml](app/src/main/AndroidManifest.xml) (RECORD_AUDIO).

Not covered: stickers (request construction exists, no UI), HEIC/HEVC
conversion, original-quality or HD image sending, progress, SILK segments,
resume of interrupted uploads, and online delivery. The tests compile; they
have not been run on a device.

## M11 — Friend requests, new friends and group creation

The Contacts tab header gains three entries. Every request reuses the shared
Rust actions that already exist; nothing here adds a protocol implementation
and no online delivery is claimed.

- **添加朋友 (FriendPanels.kt):** `discover_friend` with the Rust query alphabet
  (1..512 bytes, alphanumerics plus `_`/`-`, optional leading `+`); multiple
  matches are listed as separate candidates with a source description. The
  chosen candidate gets an optional greeting (≤4096 bytes, no control or
  bidi characters) and, for `@openim` peers, the two WeCom privacy switches.
  A local journal keyed by the Rust `target_key` rule blocks another request to
  the same peer while one is `submitting` or already `accepted` / `added` /
  `needs_review`. Each submission is sent exactly once; malformed replies and
  `approval_required` fall to `needs_review` and lock the peer.
- **新的朋友 (IncomingFriendsPanel.kt):** the list is the `friendRequests`
  projection persisted from sync pages (MessageStore v4, newest 200). Rust also
  projects our own outgoing requests (`incoming=false`, `eligible=false`),
  which are shown but not actionable. Accept can carry the privacy switches;
  reject and reply are sent once each. `@openim` verification messages cannot
  be replied to (Rust `reply_packet_target` rejects them); reply text is
  ≤1024 bytes and rejects control / bidi characters because Rust `safe_text`
  would silently strip them. Delete removes the local row only.
- **发起群聊 (GroupCreationDialog.kt):** direct contacts sorted by name, pick
  2..40, optional group name (≤512 bytes, trimmed, no control or bidi
  characters). `create_chatroom` is sent once; `created` with a canonical
  roomID (`@chatroom` suffix, non-empty, no `@`) jumps to that thread, while
  `not_submitted` (even with approvalRequired) / `rejected` / `needs_review`
  only report and never retry.

Files: [FriendRequests.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/FriendRequests.kt), [FriendRequestLedger.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/FriendRequestLedger.kt), [FriendPanels.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/FriendPanels.kt), [IncomingFriendsPanel.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/IncomingFriendsPanel.kt), [GroupCreationDialog.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/GroupCreationDialog.kt), [ContactsScreen.kt](app/src/main/java/dev/agentwechat/litetalk/contacts/ContactsScreen.kt) (entries and back stack), [MessageStore.kt](app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt) (v4 `friend_requests` table), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (`friendRequestRows` / `forgetFriendRequest`) and [WorkspaceShell.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) (wiring).

Not covered: query rate limiting, expired / already-handled server replies,
member lookup failure on group creation, online delivery and any device run.

## M12 — Sticker library, sending and sticker maker (request/UI level)

The chat attachment row gains a 表情 entry that opens a full-page panel with
收藏 / 已添加 / 发现 tabs, a pack detail and a local maker. Everything reuses
the shared Rust `sticker_library` control plane; no protocol implementation was
added and no online delivery is claimed.

- **收藏 (saved):** `sticker_library` `saved` lists the WeChat favourite
  stickers. A tile loads its original bytes through `xm_session_library_sticker`
  (16 MiB bound) and only a decoded still frame is displayed; sending always
  uses the original bytes after `xm_sticker_can_send`. 移至首位 / 上移一位 /
  下移一位 / 从收藏移除 send `move_saved` / `remove_saved` with the current
  order as `expected_order`.
- **已添加 / 发现:** `packs` pages the added packs and the discoverable catalog
  (`more` continues the cursor); a pack row opens `detail` with its entries and
  添加 / 移除 sends `set_pack`. `reconcile` is the only command that carries the
  current foreground `generation`; every other command would be rejected by Rust.
- **表情制作:** PickVisualMedia image (≤12 MiB source) → `xm_make_sticker` with
  edge 160/240/320/512 → `xm_session_save_prepared_sticker`, using the content
  MD5 as the sticker id, so the produced GIF lands in favourites.
- **台账:** each write is registered in a per-account journal first. The same
  object key allows one pending operation and one operation is sent exactly
  once; `accepted` clears the record only when the reply really satisfies the
  edit (`StickerEdit.verified`), `not_submitted` / `rejected` clear it, and
  `needs_review` keeps it until a later read reconciles it.

Files: [StickerLibrary.kt](app/src/main/java/dev/agentwechat/litetalk/stickers/StickerLibrary.kt), [StickerLibraryJournal.kt](app/src/main/java/dev/agentwechat/litetalk/stickers/StickerLibraryJournal.kt), [StickerHost.kt](app/src/main/java/dev/agentwechat/litetalk/stickers/StickerHost.kt), [StickerPanels.kt](app/src/main/java/dev/agentwechat/litetalk/stickers/StickerPanels.kt), [ChatScreen.kt](app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) (entry), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (`stickerHost` / `stickerJournal`), [InboxScreen.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt) (wiring) and the JNI additions in [jni_bridge.c](app/src/main/cpp/jni_bridge.c), [XmNative.kt](app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt) and [RustSession.kt](app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt).

Not covered: sticker pack archive download / extraction
(`xm_session_download_sticker_pack`), saving a sticker from a received message
(`save_received` has a constructor but no message-menu entry), animated preview,
and any device or online run.

Tests: compile-only [StickerLibraryTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/stickers/StickerLibraryTest.kt) 21 and [StickerLibraryJournalTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/stickers/StickerLibraryJournalTest.kt) 15.

## M13 — Cloud favorite management, assets and cloud notes (request/UI level)

收藏页从只读分页加单条编辑，扩到标签目录、批量写入、链接收藏、云笔记与附件导出。全部复用共享 Rust 的
`cloud_favorite_catalog` / `cloud_favorite_tag_index` / `cloud_favorite_write` 与
`xm_session_favorite_upload` / `xm_session_fetch_favorite_into`，**没有新增协议实现，也没有在线验收**。

- **标签目录：** `cloud_favorite_catalog` 读取 (revision, rows) 后按 `rename` / `delete` / `bind` / `unbind` / `create`
  编辑；每次编辑带读取到的 revision，任何 `needs_review`、畸形回执或异常都锁定面板，只能重新读取目录再继续，
  不自动重试。标签名沿用 Rust 规则（非空、≤80 字节、已 trim、不含逗号与控制字符）。
- **批量写入：** 多选 2–10 条走 `delete_batch`，2–20 条走 `add_tags_batch`（每条 1–12 个标签，每个 ≤80 字节）。
  目标按 id 严格递增排序后提交，回执里的 `deleteResults` / `tagResults` 逐项展示。
- **链接收藏：** `save_link` 新建、`edit_link`（id + sequence）整体替换标题与地址；标题 ≤256 字节，地址 ≤8192
  字节、不含空白或控制字符、必须带 `://`。
- **云笔记：** 新建（`favorite_notes::Request` 的 `create`）与编辑（`edit` 带 id/sequence/revision）。编辑前先经
  `xm_session_fetch_favorite_into` 取回 kind 为 `body` 的原件，用严格 HTML 解析器还原段落与媒体锚点
  （`<p>` / `<br/>` / `<object id>`，其余标记一律判为只读），保留的非正文附件以锚点原样送回，所以编辑不会丢附件。
- **附件导出：** 详情里列出 `rich.assets` 中可导出的 image / video / file，逐项按 (id, sequence, revision, index,
  thumbnail) 下载到私有缓存再流式写入 SAF 目标；回执必须是 `verifiedFile`，字节数与 SHA-256 都要与本地文件一致。
- **标签索引补全：** 只为 `tags == null` 且未删除的行按每批 ≤20 条调用 `cloud_favorite_tag_index`，命中后并进
  筛选与搜索；整批失败即停止，不反复重试。
- **台账：** 新建/编辑沿用按账号的提交 journal（`favorite-create-` + 账号摘要，≤64 KiB）。同一草稿指纹只提交一次，
  `submitting` 中断或回执不明一律落 `needs_review` 并锁定，必须人工核对后才能解锁。

Files: [FavoriteManagement.kt](app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteManagement.kt), [FavoriteNotes.kt](app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteNotes.kt), [FavoriteManagePanels.kt](app/src/main/java/dev/agentwechat/litetalk/favorites/FavoriteManagePanels.kt), [CloudFavoriteCreate.kt](app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoriteCreate.kt), [CloudFavoritesScreen.kt](app/src/main/java/dev/agentwechat/litetalk/favorites/CloudFavoritesScreen.kt), [FavoriteAssetReader.kt](app/src/main/java/dev/agentwechat/litetalk/native/FavoriteAssetReader.kt), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (`uploadFavoriteNote` / `readFavoriteAsset`), [WorkspaceShell.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt) and the JNI additions in [jni_bridge.c](app/src/main/cpp/jni_bridge.c), [media_bridge.c](app/src/main/cpp/media_bridge.c), [XmNative.kt](app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt), [MediaNative.kt](app/src/main/java/dev/agentwechat/litetalk/native/MediaNative.kt) and [RustSession.kt](app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt).

Not covered: note media upload (`upload` blocks; this revision only sends text and keeps existing media by anchor),
link preview cards, location cards inside notes, collection of a chat record into a favorite, local per-account
favorites, and any device or online run.

## M14 — Voice calls, incoming banners and group calls (request/UI level)

聊天附件行的「通话」入口、列表顶部的来电横幅与全屏通话页都已接入共享 Rust 的
dial_voice_call / answer_call / decline_call / voice_call_state / end_voice_call /
create_conference / join_conference / invite_conference_members 与 xm_session_take_call_audio，
**没有新增协议实现，也没有在线验收**。

- **呼出与接听：** 直聊（非群、非文件传输、非自己）才允许呼出；dial_voice_call 带
  peer / confirmed_peer / created_at。前台同步页的 callEvents 驱动来电横幅
  （voice / video / cancelled / conference / conference_cancelled），横幅可接听、拒接或加入群通话；
  事件按 id 去重、过期丢弃、consumed 不回放。
- **轮询与终态：** 每次通话每 320 ms 调 voice_call_state（busy 时 160 ms 后重试），最长 65 分钟；
  终态（ended / not_submitted / relay_unavailable / peer_busy / peer_declined / declined / no_answer /
  unconfirmed）时按 peerOutcome、phase、terminalReceipt、diagnostic 与邀请摘要拼接文案。
- **实时音频：** ready 时经 xm_session_take_call_audio 取得端口，由本机
  AudioRecord / AudioTrack（16 kHz 单声道 PCM16、320 样本帧）收发；麦克风默认静音，解除静音后
  采集 generation 随每次 unmute 变化。通话中可静音、切换扬声器、邀请群成员。
- **群通话：** 群会话可 create_conference（成员 ≤40），通话中 invite_conference_members
  （45 秒内未回执即视为未确认，不再重发）；名册与邀请摘要按回执展示。
- **台账：** 每通电话先在按账号的 journal 里 reserve(id)，同一 id 不重复提交；拒接也先落台账再发
  decline_call。中断或结果不明的操作保留到人工确认（acknowledgeInterrupted）。

Files: [CallRequests.kt](app/src/main/java/dev/agentwechat/litetalk/calls/CallRequests.kt), [CallActionJournal.kt](app/src/main/java/dev/agentwechat/litetalk/calls/CallActionJournal.kt), [CallAudioEngine.kt](app/src/main/java/dev/agentwechat/litetalk/calls/CallAudioEngine.kt), [CallNotices.kt](app/src/main/java/dev/agentwechat/litetalk/calls/CallNotices.kt), [CallController.kt](app/src/main/java/dev/agentwechat/litetalk/calls/CallController.kt), [CallUi.kt](app/src/main/java/dev/agentwechat/litetalk/calls/CallUi.kt), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (callController, callEvents), [InboxScreen.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt) (banner + call screen), [ChatScreen.kt](app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) (onStartCall) and the JNI call-port additions in [jni_bridge.c](app/src/main/cpp/jni_bridge.c), [XmNative.kt](app/src/main/java/dev/agentwechat/litetalk/native/XmNative.kt) and [RustSession.kt](app/src/main/java/dev/agentwechat/litetalk/native/RustSession.kt).

Not covered: video decoding / camera capture (V03), picture-in-picture and the in-call foreground
service (V05), conference video ports, Bluetooth / audio-focus / echo handling, and any device or
online run.

Tests: compile-only [CallRequestsTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/calls/CallRequestsTest.kt) 14, [CallNoticesTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/calls/CallNoticesTest.kt) 7 and [CallActionLedgerTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/calls/CallActionLedgerTest.kt) 5.
## M15 — Private conversations (protocol + UI level)

A direct chat with an ordinary contact can be switched to private mode from the chat
header (「私密模式」). The switch is stored on this device only and replaces the chat page
with the private-conversation page. **No device run yet**: the protocol is verified on the
host; the Keystore, biometric and UI paths only compile.

- **Pairing:** each side creates a P-256 identity in AndroidKeyStore behind a strong
  biometric gate (no device-credential fallback), exchanges public-key cards as text
  (「XME1:」 cards), confirms the peer card after checking the fingerprint, and can reset
  pairing. A card that was not issued for this exact account pair is rejected.
- **Envelope:** ".xmepriv" files follow the iOS format byte for byte: magic "XMEP", a JSON
  header (pair digest, fromFirst, id, length, two HPKE encapsulations and two wrapped
  content keys), then AES-GCM chunks of 256 KiB bound to the SHA-256 of the prefix.
  Envelope ≤16 MiB, payload ≤15 MiB.
- **Sending and reading:** text (≤64 KiB), pictures, video, files and 16 kHz mono voice are
  sealed locally and sent as ordinary file messages. Incoming envelopes are retained in the
  per-thread vault, opened after unlock and previewed: text inline, images decoded, voice and
  video played from the vault's temporary directory, which is cleared when leaving.
- **Gates:** private threads are hidden from message search; envelopes cannot be exported,
  forwarded or opened from the normal chat page; the private page sets "FLAG_SECURE" and
  locks whenever it leaves the foreground.
- **Destruction:** a biometric-gated destroy deletes the local ciphertext records, the
  pairing and the wrapped key, and removes the thread's messages up to the cutoff from the
  local store. It never deletes the peer's copy or the server-side file.

Interop evidence (host, 2026-12-21): [PrivateMessageCodecInteropTest.kt](app/src/test/java/dev/agentwechat/litetalk/privatechat/PrivateMessageCodecInteropTest.kt)
runs with ":app:testDebugUnitTest" (2 tests, both pass) against
[private-message-kat.json](app/src/androidTest/assets/private-message-kat.json), which
[generate_private_kat.swift](scripts/xme-interop/generate_private_kat.swift) produces with
CryptoKit. Android opens all three Swift vectors for both parties (602 / 594 / 600 641
bytes; the last one spans three chunks). The test also writes the envelopes Android seals to
"build/outputs/xme-android-sealed.json", and [verify_android_sealed.swift](scripts/xme-interop/verify_android_sealed.swift)
opens them for both parties: "ALL ANDROID-SEALED ENVELOPES OPEN".

Files: [PrivateMessageCodec.kt](app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateMessageCodec.kt), [PrivateKeyStore.kt](app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateKeyStore.kt), [PrivateVault.kt](app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateVault.kt), [PrivateConversationController.kt](app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateConversationController.kt), [PrivateConversationScreen.kt](app/src/main/java/dev/agentwechat/litetalk/privatechat/PrivateConversationScreen.kt), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (privateHost, setPrivateMode), [InboxScreen.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt), [ChatScreen.kt](app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) (onPrivateMode), [MessageSearchScreen.kt](app/src/main/java/dev/agentwechat/litetalk/search/MessageSearchScreen.kt), [MessageStore.kt](app/src/main/java/dev/agentwechat/litetalk/storage/MessageStore.kt) (destroyThreadMessages) and [MainActivity.kt](app/src/main/java/dev/agentwechat/litetalk/MainActivity.kt) (FragmentActivity for BiometricPrompt).

Not covered: card QR codes, stickers inside private chats, recall or retry of a private send,
thumbnails, group or OpenIM chats, and any device or online run.

Tests: compile-only [PrivateMessageCodecTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/privatechat/PrivateMessageCodecTest.kt) 9, [PrivateVaultTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/privatechat/PrivateVaultTest.kt) 7, [PrivateKeyBlobTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/privatechat/PrivateKeyBlobTest.kt) 1, [PrivateEnvelopeAndWavTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/privatechat/PrivateEnvelopeAndWavTest.kt) 3 and [PrivateThreadDestructionTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/PrivateThreadDestructionTest.kt) 2; host-run PrivateMessageCodecInteropTest 2.

## M16 — Notification alerts and background receive (request/UI level)

**No device run yet**: the wiring below only compiles. The alert policy itself has
host evidence: [MessageAlertsTest.kt](app/src/test/java/dev/agentwechat/litetalk/notify/MessageAlertsTest.kt)
runs in `:app:testDebugUnitTest` (12 tests; its first two vectors come from the iOS
`CoreBoundariesTests`).

- **Alert policy:** `MessageAlerts` is a line-by-line port of the iOS
  `MessageAlertPolicy`. Once a sync page is committed, the newest incoming row that is
  still unread, arrived inside the window (from 2 s before this receive round began, at
  most 120 s ago, at most 10 s ahead) and is neither muted, being read nor unavailable
  decides the result. A key is judged once per round, so a late or skipped message is
  never alerted twice. Own messages, system notices, pats, call records and rows that do
  not count as unread never alert.
- **System notifications:** posted only while the app is not visible and the account has
  background receive turned on. One notification per conversation (a newer one replaces
  the older one; it is cancelled when the conversation is opened), title = conversation
  name, body 「发来一条新消息」, never the message text. Tapping it opens that conversation.
  A new Moments interaction notifies with its summary (「赞了你的朋友圈」, or the comment
  text); several arrive as 「朋友圈新互动」.
- **Background receive:** the switch 「离开后继续接收消息」 in Settings is stored per
  account and is off by default. With it on, leaving the app starts a `specialUse` foreground
  service that shows a low-priority 「正在接收消息」 notification with a 「停止接收」 action
  and holds a partial wake lock. The service owns no session: `InboxController` keeps the
  existing sync loop running and treats the app as foreground while it is visible, while
  receive has been requested or while the service runs. In the background the loop polls
  every 15 s (3 s in the foreground) and syncs Moments interactions once a minute. 「停止接收」
  pauses receiving until the app is next visible; the service is also stopped when the
  switch is turned off or the connection fails. For such an account the Back button moves
  the app to the background instead of tearing the session down.
- **Foreground:** with the app visible nothing is posted to the system; the existing
  in-app notice remains the only surface there.

Files: [MessageAlerts.kt](app/src/main/java/dev/agentwechat/litetalk/notify/MessageAlerts.kt), [MessageNotifier.kt](app/src/main/java/dev/agentwechat/litetalk/notify/MessageNotifier.kt), [ReceiveService.kt](app/src/main/java/dev/agentwechat/litetalk/notify/ReceiveService.kt), [AppPreferences.kt](app/src/main/java/dev/agentwechat/litetalk/settings/AppPreferences.kt) (backgroundReceive), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (onAppVisibilityChanged, deliverAlerts, syncMomentsInBackground), [MomentsInteractionsController.kt](app/src/main/java/dev/agentwechat/litetalk/moments/MomentsInteractionsController.kt) (onFresh), [WorkspaceShell.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/WorkspaceShell.kt), [MainActivity.kt](app/src/main/java/dev/agentwechat/litetalk/MainActivity.kt) (notification tap, Back), [SettingsScreen.kt](app/src/main/java/dev/agentwechat/litetalk/settings/SettingsScreen.kt) and [AndroidManifest.xml](app/src/main/AndroidManifest.xml).

Not covered: the Rust passive-push entry points (enter/resume passive push, wake callback,
event bits), Doze and vendor battery policies beyond the battery-optimisation prompt,
in-app banners, sound/LED/DND options, badges, quick reply, and the account scope of the
tap PendingIntent.

Tests: host-run MessageAlertsTest 12; notification posting, the service and the wiring are
compile-only.

## M17 — Payment cards, red-packet claims, transfers and group collection detail (request/UI level)

**No device run yet**: the wiring below only compiles.

- **Entry:** tapping a transfer, red-packet or group-collection card in a chat opens
  `PaymentDetailDialog` (the card was text-only before). The target is parsed from the row
  payload's `applicationMessage.paymentCard` plus `paymentKey` / `paymentRole`; a row without a
  valid 64-hex key, a recalled row or an empty payload has no entry.
- **Red packet:** the dialog first runs `red_packet` `check`. The cover decides the action:
  「拆红包」 only while `outcome == available`, 「查看领取明细」 while `canViewDetail`, and the iOS
  wording for refused / real-name / intercepted / phone / not-submitted / unknown. Opening is a
  one-shot write: `PaymentJournal` reserves the key per account before the request, so the same
  red packet is never opened twice; opened / settled / refused and the other definite outcomes
  resolve it, while an unknown or interrupted reply stays pending and is shown as 「领取结果待核实」.
  `detail` loads more claims with `page.offset` / `beforeTimestamp`; a detail receipt only promotes
  the cover (`receiveStatus == 2` → opened, `hbStatus` 4–6 → settled).
- **Transfer:** `transfer_query` reads `status_desc` / `trans_status` (2000 pending, 2001 accepted,
  2002 refunded, 2003 expired, 2004 delayed, 2005 closed), the fee in cents and both parties.
  「确认收款」 and 「退还」 are offered only to the receiving side with a valid packet and
  `retcode == 0 && transStatus == 2000`; the refund asks for confirmation, and after either action
  the dialog re-queries instead of trusting the click.
- **Group collection:** `mobile_feature` `group_aa_detail` (peer, msg_id, packet_base64) returns the
  bill, progress, role amounts and the payer list (the own row shows 「我」); a non-zero `retcode`
  shows `retmsg`.
- **Signing key:** the WCPaySign key lives in the AndroidKeyStore (`WcPaySignKey`, AES-256-GCM,
  never logged). When the service answers `signing_key_not_configured` / `invalid_signing_key` the
  dialog asks for a 32-hex key, validates and saves it before re-querying; the value is trimmed,
  blank removes it and the default key is written on first read, as on iOS.
- **Service errors:** a `kind: error` reply is shown as 「服务返回错误：<reason>」; a malformed reply,
  a key mismatch or a missing body is `invalid_reply` and never counts as success.

Files: [PaymentRequests.kt](app/src/main/java/dev/agentwechat/litetalk/payments/PaymentRequests.kt), [PaymentCards.kt](app/src/main/java/dev/agentwechat/litetalk/payments/PaymentCards.kt), [PaymentDetailDialog.kt](app/src/main/java/dev/agentwechat/litetalk/payments/PaymentDetailDialog.kt), [PaymentJournal.kt](app/src/main/java/dev/agentwechat/litetalk/payments/PaymentJournal.kt), [WcPaySignKey.kt](app/src/main/java/dev/agentwechat/litetalk/payments/WcPaySignKey.kt), [ChatScreen.kt](app/src/main/java/dev/agentwechat/litetalk/chat/ChatScreen.kt) (card tap), [InboxController.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxController.kt) (paymentHost / paymentJournal) and [InboxScreen.kt](app/src/main/java/dev/agentwechat/litetalk/workspace/InboxScreen.kt).

Not covered: sending red packets, initiating transfers or a wallet; the sync `payment` state updates
and local payment observations; cards synced by older versions without a protected packet; WCPay
payment-password flows; and any online verification.

Tests: compile-only [PaymentRequestsTest.kt](app/src/androidTest/java/dev/agentwechat/litetalk/payments/PaymentRequestsTest.kt) 20.


## M18 — In-app WeChat web viewer (GetA8Key + WebView, request/UI level)

Tapping a chat message that carries a web link (attached link cards and the
`url` of a forwarded rich record) and the 「在应用内打开网页」 button under a cloud
favorite's link now open `WeChatWebScreen` instead of leaving the app. The viewer
resolves the URL through the shared `web_a8key` request (`platform: android`,
scene 1 direct chat / 2 group chat / 14 favorites, optional `friend_username`,
`referer`, `cookie_base64`, `language`); the host injects `generation`. The reply
is strictly validated (`WebA8KeyRequests`): up to 32 headers, bounded values, an
explicit `actionCode`. The WebView then loads the resolved URL with the returned
`userAgent` and `httpHeaders` only on the resolving main-frame host; navigation
to another host that needs an upgrade is resolved again (`WebNavigation`), and a
same-host request that arrives without the headers is reloaded with them. Cookie,
DOM storage and HTTP auth are partitioned per account (`WebSession` clears them on
account switch). 「weixin110」 interception and `actionCode 4` show the iOS banners
with 「直接加载」 / 「浏览器打开」; a failed load shows 「重试」 that re-resolves with
`force`. Non-web schemes are blocked, `tel:` / `mailto:` / `sms:` ask before leaving
the app, `weixin://` profiles and mini programs show a notice instead of a dead
page. Moments, local favorites and merged-forward records do not open links yet.

Tests: host-only `:app:testDebugUnitTest` [WebPolicyTest.kt](app/src/test/java/dev/agentwechat/litetalk/web/WebPolicyTest.kt) 5,
[WebA8KeyRequestsTest.kt](app/src/test/java/dev/agentwechat/litetalk/web/WebA8KeyRequestsTest.kt) 6,
[WebNavigationTest.kt](app/src/test/java/dev/agentwechat/litetalk/web/WebNavigationTest.kt) 6 (passed 2026-12-21).
`:app:compileDebugKotlin` and `:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL;
`check_feature_action_bindings.py` unchanged (21 with account, 37 without generation).
Nothing here was run on a device and no online page load is claimed.




## M19 — Account logout journal, route refresh and diagnostics (request/UI level)

`AccountsScreen` now carries the iOS `AccountLogoutJournal` semantics. 「退出登录」 on an
online account asks between 「向微信提交退出并断开本机」 and 「仅断开本机」. The submit path
writes a `submitting` record to SharedPreferences (`logout_journal/account.<lowercase>`)
before the single `logout` request (`account`, `operation`); the Rust reply
`{logout: {account, operation, outcome, credentialsCleared, serviceCode}}` is accepted only
when its account / operation match the pending intent and its shape is verified
(`confirmed` ⇔ `serviceCode 0`, `rejected` ⇔ non-zero, `unknown` / `not_submitted` carry no
code), otherwise the record degrades to `unknown`. The journal never stores credentials.
An unresolved record blocks restoring that account (`InboxController.restore` reports
「…请重新扫码确认本机授权后再连接。」) and the record is cleared only after a successful
`accept_discovered`. 「仅断开本机」 and 「移除」 do a best-effort `forget` first and record
`local_only` (retained when `forget` failed); 「移除」 also drops the `RouteStore` binding.

「刷新路由」 re-resolves the bootstrap addresses with `xm_session_refresh_direct_profile`,
keeps the stored vault binding, and only replaces the route when
`xm_session_direct_profiles_match(fresh, vault)` still describes the same enrollment;
「诊断」 shows the `xm_session_direct_route_coverage` bits and the short / long
connect-and-close result of `xm_session_probe_direct_routes`. Both go through new
`XmNative` / `jni_bridge.c` entries. Leaving or refreshing the current account is reported
through `WorkspaceShell.onLoggedOut` / `onRouteRefreshed` so the shell drops the selection
or reconnects with the refreshed route.

Tests: host-only `:app:testDebugUnitTest` [RouteBindingsTest.kt](app/src/test/java/dev/agentwechat/litetalk/workspace/RouteBindingsTest.kt) 7,
[AccountLogoutJournalTest.kt](app/src/test/java/dev/agentwechat/litetalk/workspace/AccountLogoutJournalTest.kt) 9,
[AccountOperationsTest.kt](app/src/test/java/dev/agentwechat/litetalk/settings/AccountOperationsTest.kt) 8 (passed 2026-12-21; 8 files / 55 tests in the task).
`:app:compileDebugKotlin` and `:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL;
`check_feature_action_bindings.py` unchanged (21 with account, 37 without generation;
`logout` keeps its own `account` field and takes no `generation`). Nothing here was run on a
device and no online logout, route refresh or probe is claimed.


## M20 — Interface language (system / Simplified Chinese / English, host tests only)

Every user-visible string under `app/src/main/java` now goes through `tr()` — 2200 call
sites in 81 files covering 1809 distinct keys, keyed by the Chinese source text. `tr`
returns the Chinese source text when the language is Chinese and otherwise looks the key
up in the generated English table, falling back to the Chinese text when a key is missing;
`{0}`-style placeholders are substituted by argument index in both languages. The language
is chosen in Settings → 「语言」 (跟随系统 / 简体中文 / English), stored by `AppPreferences`
under the `language` key and applied in `MainActivity.onCreate` before `setContent`; `tr`
reads a snapshot state, so switching recomposes the whole tree. `values-en/strings.xml`
gives the launcher name `LiteTalk` while the Chinese resources keep 小而美.

Display text that used to be frozen at class-initialisation time was made lazy: the
`const val` notices became getters, and the seven enums that carried a display label in
their constructor (`MediaFileAction`, `ContactCategory`, `FriendRequestOutcome`,
`PrivateKind`, `AutoDownloadLimit`, `ConversationCategory`, `AppLanguage`) now keep the
raw Chinese text and translate it in a `title` / `label` getter.

`android/i18n/english.json` (1826 entries) is the translation table; its keys are the
Kotlin literal bodies, so the generated map has exactly the runtime keys.
`android/scripts/i18n_translations.py` regenerates `i18n/EnglishStrings.kt` and refuses to
write when a source key has no translation, a translation is blank or its placeholders
differ (`--check` verifies the committed file). 234 entries are the iOS
`Localizable.xcstrings` English strings verbatim; 17 entries are reached only through the
enum raw labels, which a source scan cannot see.

Tests: host-only `:app:testDebugUnitTest`
[AppLanguageTest.kt](app/src/test/java/dev/agentwechat/litetalk/i18n/AppLanguageTest.kt) 9 —
default Chinese, `AppLanguage.of`, table lookup with fallback, placeholder order including
`{10}`, malformed placeholders, table hygiene, no Chinese left in enum labels under
English, and a source scan asserting that every `tr()` literal in `src/main/java` has an
English entry (9 files / 64 tests in the task, passed 2026-12-21). `:app:compileDebugKotlin`,
`:app:compileDebugUnitTestKotlin` and `:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL;
`i18n_translations.py --check` passes; `check_feature_action_bindings.py` unchanged (21 with
account, 37 without generation). Nothing here was run on a device: no locale switch on
hardware, no screenshot and no English notification or background title is claimed.

## M21 — Moments share links and forwarded record entries (host tests only)

Two more places hand a WeChat web address to the in-app viewer, so the W06 entry list
now covers Moments and merged forward records as well.

- `moments/MomentShareLink.kt` validates a share card's address the way iOS `LinkCard`
  does: an article address must be `https://mp.weixin.qq.com/s…` with only the known
  query names, other cards fall back to a normalized `web_url`, and anything else is
  not tappable. `MomentsModel` projects `shareUrl` / `shareSubtitle`, and `MomentsScreen`
  opens the viewer with `WebScene.Moments` from the feed, the author page and the
  detail sheet.
- `chat/ForwardedRecords.kt` reads the `attachedForward.items` projection (camelCase
  keys, the iOS-style `linkURL` spelling too, at most 200 items and 4 nesting levels).
  The record card lists the first five items (sender and headline) and makes a
  validated `linkUrl` tappable; the tap goes through `ChatScreen`'s `onOpenLink`, so it
  opens in `WeChatWebScreen` with the chat's scene.

Tests: host-only `:app:testDebugUnitTest`
[MomentShareLinkTest.kt](app/src/test/java/dev/agentwechat/litetalk/moments/MomentShareLinkTest.kt) 6 and
[ForwardedRecordsTest.kt](app/src/test/java/dev/agentwechat/litetalk/chat/ForwardedRecordsTest.kt) 9 —
article address accept and reject, address normalization and escaping, non-http and
malformed authority rejection, openable fallback, iOS wording; projected items, both
link key spellings, non-http links rejected, nested flattening and link count, depth
and item caps, rows without a record (11 files / 79 tests in the task, passed
2026-12-21). `:app:compileDebugKotlin`, `:app:compileDebugUnitTestKotlin` and
`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL; `i18n_translations.py --check`
passes (1841 entries); `check_feature_action_bindings.py` unchanged (21 with account,
37 without generation). Nothing here was run on a device. Still open: full record
expansion, avatars and media inside a forwarded record (S15), and the local favorites
entry, which depends on F09.

## M22 — Moments media browsing (grid, viewer, album save; host tests only)

Posts, author pages and the detail sheet now show the media a Moments post
actually returned instead of the old "media not viewable" placeholder.

- `moments/MomentsModel.kt` projects `media[]`, comment `images[]` / `emojis[]` and
  `media_issue` with the iOS validity rules (dimensions 1..32768, 64-hex cache
  key, index < 128, ≤2 source hosts, reason ≤ 64); `mediaMatched` / `mediaNotice`
  flag unmatched metadata instead of failing the whole post.
- `moments/MomentsMedia.kt` builds the Rust control `{account, generation, post,
  version, index, preview[, comment_index, comment_kind]}` and checks the
  `verifiedFile` receipt (1..32 MiB, 64-hex sha256, kind image/video/sticker).
  Error envelopes take the iOS `MomentMediaFailure` wording: `[M-<STAGE>] HTTP n
  · CDN n · host` diagnostics with the transient route/dns/connect rule, and the
  fixed text for media_format, media_no_source, media_limit, not_approved, busy
  and cancelled.
- `native/MediaNative.fetchMomentsInto` + `media_bridge.c` expose
  `xm_session_fetch_moments_into` (legacy synchronous wrapper) into an empty
  regular file descriptor; `native/MomentsMediaReader.kt` runs it under the
  session lease, verifies length and sha256 and deletes the temp file when the
  result is closed; `InboxController.readMomentMedia` / `momentsMediaTransport`
  is the single download channel.
- `moments/MomentsMediaViews.kt`: `MomentMediaGrid` follows the iOS grid (single
  image ≤ 228 dp, four items in two 182 dp columns, otherwise three 272 dp
  columns, nine visible until "Show all"), tiles download the 320 px preview and
  keep 48 decoded thumbnails in an LruCache; `MomentMediaViewer` pages through
  the items with a full-size download (1600 px image or `VideoView`), retry, and
  `MomentAlbumSave` writes to Pictures/Movies through MediaStore on API 29+ or
  offers "Save to Files". `MomentCommentMedia` renders comment images and
  stickers the same way.
- `MomentsScreen` / `WorkspaceShell` wire the transport; without one the old
  notice is shown.

Tests: host-only
[MomentsMediaTest.kt](app/src/test/java/dev/agentwechat/litetalk/moments/MomentsMediaTest.kt) 11 —
control shape and rejection, comment targets, receipt validation for every
rejection, iOS failure wording and transient rule, error envelope, validity rules
and aspect ratios, unmatched metadata notice, viewer targets, display policy,
album helpers (12 files / 90 tests in the task, passed 2026-12-21).
`:app:assembleDebug` and `:app:assembleDebugAndroidTest` BUILD SUCCESSFUL (the
native bridge compiles); `i18n_translations.py --check` passes (1888 entries);
`check_feature_action_bindings.py` unchanged (21 with account, 37 without
generation). Nothing here was run on a device: decoding, download and album
writes are unverified on hardware. Still open: WXGF/GIF/WebP/ISAAC64 originals
(P03), Channels video/live and mini-program card targets (P04), and the SQLite
local retention (P02).
## M23 — dev2ios surfaces: five workspace tabs, Discover and Me, PiliPlus, official accounts, profile, QR scanner, search and mini programs (host tests only)

The merged dev2ios branch added roughly 148k lines of iOS features. This
milestone ports the first tranche to Android at request/UI level and reshapes
the workspace to the iOS five-tab layout.

- `workspace/WorkspaceShell.kt` now has five tabs (Messages / Contacts /
  Discover / PiliPlus / Me), with the Moments-interaction badge on Discover.
  `workspace/DiscoverTab.kt` lists Moments (publish and media transports passed
  through), Scanner, Search, Official accounts and mini programs; the nine QR
  result kinds land on `workspace/QrResultPage.kt` (payment text, desktop-login
  confirmation, personal contact / group-or-biz via `web_a8key` + `discover_friend`,
  WeChat link / URL via `WeChatWebScreen`, mini program, migration, plain text).
  `workspace/MeTab.kt` hosts the `get_own_profile` header, personal QR, profile
  settings, privacy, online devices, favorites and settings.
- `scanner/` — `QrScannerScreen` with camera2 + zxing `core` 3.5.3 (CAMERA
  permission, non-required camera feature) and the iOS `QRKind.classify`
  nine-class classifier (`QrScanResult`).
- `search/` — `GlobalSearchPanel`: `global_web_search` paging, landing chips,
  recent queries and article / web result rows.
- `official/` — `OfficialAccountsPanel` / `OfficialAccountDetail`: business
  account list, feed, search, profile pager and follow toggle; article taps open
  `WeChatWebScreen`.
- `profile/` — `ProfilePanel` (own profile read/edit, avatar upload via
  PickVisualMedia), `PrivacyPanel`, `OnlineDevicesPanel`,
  `PersonalQrPanel` (`personal_qrcode`) and `DesktopLoginConfirmPanel`
  (`ext_device_login_confirm`).
- `piliplus/` — `PiliPlusTab`: recommendations, popular, ranking, live, bangumi,
  hot search, search, video detail with `VideoView`, danmaku and comments by
  calling api.bilibili.com directly (`HttpURLConnection`, WBI signing and
  cookie import kept from iOS); `PiliPlusSettings`, `PiliPlusVideoScreen`.
- `miniprogram/` — `MiniProgramDirectoryPanel`: usage list (recent/starred),
  search with paging / suggestions / history, launch + progress polling and
  `openableUrl` → in-app web; `MiniProgramRequests` / `Replies` / `State`
  cover `miniprogram_usage_list`, `miniprogram_search`, `miniprogram_launch`,
  `miniprogram_launch_progress`, `miniprogram_asset`, `miniprogram_bridge`,
  `miniprogram_attr_lookup`, `miniprogram_attr_batch` and
  `send_mini_program_card` (request builders only for the latter four).

Tests: host-only `:app:testDebugUnitTest` 40 files / 501 tests, 0 failures
(2026-12-21): official 8 files / 133, piliplus 7 / 78, profile 2 / 67,
miniprogram 4 / 76, scanner 3 / 24, search 3 / 29 and the new
`workspace/QrResultRoutingTest` 4. `:app:compileDebugKotlin`,
`:app:compileDebugUnitTestKotlin` and `:app:compileDebugAndroidTestKotlin` BUILD
SUCCESSFUL; `i18n_translations.py --check` passes (2321 entries);
`check_feature_action_bindings.py` unchanged (21 with account, 37 without
generation). Nothing here was run on a device: camera scanning, zxing decoding,
network calls, WebView and every write path are unverified on hardware.

Still open from the dev2ios surface: Channels, TopStory, Ting, text status, card
wallet, emoji store, services, radar, group directory, contact labels, chat
migration, translation and OCR, location sharing; the PiliPlus and mini-program
runtimes, the mini-program QR launch entry and the mini-program card send UI.
## M24 — alignment tranche: mentions, Markdown/LaTeX, paste composer, Moments retention, media cache, local favorites, video calls, text status, card wallet, emoji store, services, radar / group directory, chat migration, translation, TopStory and location (host tests only)

Second tranche of the merged dev2ios surface plus the remaining single-purpose
gaps. Everything is request/UI level and host-test only; no device was
attached for this milestone.

- `mentions/` — group @member / @all: `MentionRules.planSend` validates against
  the roster and builds `mentions` / `mention_everyone`; `ChatScreen` gained
  the 「提及成员」 entry, `MentionChips` and `MemberPicker` (`roster`). Local
  mention history index (sender name search) is present; the history screen is
  not wired to the UI.
- `richtext/` — `RichMessageParser` / `RichMessageContentView` for Markdown
  (headings, lists, code blocks, tables, quotes, rules) and `MathParser` /
  `MathFormulaView` for LaTeX; wired into `MessageContent` for plain-text
  messages.
- `composer/` — multi-attachment drafts (`AttachmentComposer`,
  `AttachmentDraftBar`), clipboard paste, draft store and `ComposerSendPlanner`
  (text + attachments in one batch, ordered submits); wired in `ChatScreen`.
- `moments/retention/` — `MomentsRetentionStore` (per-account snapshot, 500-post
  window, local delete without server delete); `MomentsScreen` restores the
  cached feed, remembers feeds/details and offers 「删除本机记录」.
- `mediacache/` — `MediaCacheStore`, `MediaCacheIndex` / `SqliteMediaCacheIndex`
  and `MediaCacheSettingsPanel` (per-account quota, usage, per-kind clear,
  retained originals protected); reachable from Settings → 媒体缓存.
  `LiteTalkApplication` forwards onLowMemory/onTrimMemory. No player or
  prefetch is connected to this store yet.
- `favorites/local/` — `LocalFavoritesScreen` (本机收藏 + note drafts + publish
  preview confirm; per-account store) and `ChatRecordFavoriteDialog` (chat record
  snapshot; external links need confirmation; direct media needs a download
  callback which is not supplied yet, so only text records can be saved from the
  multi-select bottom bar).
- `calls/video/` — MediaCodec decode to a Surface, Camera2 capture → MediaCodec
  encode and `xm_call_video_*` JNI, docked / fullscreen / floating presentation,
  foreground service and system PiP (API 31+ autoEnter, API 26–30 via
  `MainActivity.onUserLeaveHint`); `CallController` takes the video port on
  READY, closes the session on every teardown path, and mirrors mute state.
- `status/` — `TextStatusPanel` (text status list / publish / history / clear /
  social); `wallet/` — `CardAndWeRunPanel` (card pack list and WeRun rank /
  profile / like / history / step list / cover); `emojistore/` —
  `EmojiStorePanel`; `services/` — `MeServicesPanel` (WeRun, red-packet covers,
  invoice titles, service notifications, care call).
- `radar/` — `RadarFriendsPanel` (`radar_search_action` poll, add friend via
  discover / send friend request) and `GroupChatDirectoryPanel` (directory /
  directory_names / set_group_saved_to_contacts), entered from Discover and
  Contacts.
- `migration/` — `ChatMigrationPanel` over the seven `migration_*`
  mobile_feature actions with QR inspection / resolve, start / poll / cancel
  and accept-mobile; host-supplied `onImportBatch` / `onCacheMedia` callbacks
  are not supplied, so imports report zero.
- `translate/` — `TranslatePanel` (`translate_text`, `voice_transcribe`,
  `web_translate_h5`), language preferences and per-message translation store.
  No on-device OCR or speech recognition is included.
- `topstory/` — `TopStoryPanel` (friends / recommend / video feeds, wow,
  dislike, comments, co-like block list) entered from Discover.
- `location/` — `LocationPanel`, `LocationPickerPanel`, `LiveLocationPanel` and
  `TrackRoomController` (send_location / get_poi_list / track_room_*), wired to
  the chat attachment row and the chat screen.

Tests: host-only `:app:testDebugUnitTest` 101 files / 1388 tests, 0 failures
(2026-12-21). M24 added 887 tests: richtext 119, translate 93, status 87,
composer 73, topstory 61, migration 61, location 56, emojistore 52, wallet 47,
mentions 45, mediacache 43, radar 40, services 40, calls/video 37, moments
retention 15 and favorites/local 18. `:app:compileDebugKotlin`,
`:app:compileDebugUnitTestKotlin` and `:app:compileDebugAndroidTestKotlin` BUILD
SUCCESSFUL; `i18n_translations.py --check` passes (3101 entries);
`check_feature_action_bindings.py` unchanged (21 with account, 37 without
generation); `git diff --check` clean. Nothing here was run on a device.

Still open: Channels (视频号), Ting (听一听), contact labels, chat-migration
local import, on-device OCR / speech recognition, PiliPlus write actions, the
mini-program runtime, WeRun HealthKit-style step sources and several smaller
sub-panels listed in PARITY section 35.

## M25 — video playback: Channels video download, digest verification and in-app playback (host tests only)

Closes the last open row in PARITY (M02) at request/UI level. No device was
attached for this milestone; host tests and compile only.

- `channels/ChannelsPlayback` — pure model for a Channels video card:
  `source` / `sourceForRow` read `attachedLink.kind == "channels"` +
  `channelsPacket` (<= 32 KiB base64; `local-` server ids rejected), `control`
  builds `{thread, server_id, packet}` for `xm_session_fetch_channels_into`,
  `receipt` accepts only `verifiedFile` with 1..512 MiB and a 64-hex sha256,
  and `errorCode` / `messageFor` map Rust failures to UI wording.
- `channels/ChannelsPlaybackReader` — downloads through the new JNI bridge
  (`media_bridge.c` `fetchChannelsInto`, `MediaNative.fetchChannelsInto`,
  `RustSession.fetchChannelsInto`) into a private 0600 temp file, verifies the
  length and sha256, allows one download at a time, and deletes the file on
  `close()`.
- `channels/ChannelsPlaybackPanel` — download, verify, then `VideoView` with
  play/pause, retry on failure, 「保存到文件」 via `CreateDocument`, and notes
  that the temporary file is removed when the page is left.
- Wiring: `MessageContent` shows 「播放视频号视频」 on a `channels` link card;
  `ChatScreen` hosts `ChannelsPlaybackPanel` full screen via
  `channelsTransport`; `InboxScreen` passes
  `controller.channelsPlaybackTransport()`; `InboxController.readChannelsVideo`
  takes the current foreground lease and calls the reader.

Tests: host-only `test/java/dev/agentwechat/litetalk/channels/ChannelsPlaybackTest`
— 7 tests. `:app:testDebugUnitTest` -> 102 files, 1395 tests, 0 failures;
`:app:compileDebugKotlin`, `:app:compileDebugUnitTestKotlin` and
`:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL;
`i18n_translations.py --check` passes (3123 entries; +22 keys for this
section); `check_feature_action_bindings.py` unchanged (21 with account, 37
without generation); `git diff --check` clean. Nothing here was run on a
device.

Still open: Channels cover artwork, streaming preview (the file must finish
downloading first), background playback and a persistent cache for ordinary
chat video; Ting, contact labels, chat-migration local import, on-device OCR /
speech recognition, PiliPlus write actions, the mini-program runtime, WeRun
step sources and the remaining sub-panels listed in PARITY section 36.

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
6. **M6 — group management and contact writes (request level):** bounded
   group-management and contact-write dialogs exist with device-passed request
   and UI-guard tests; no online group or contact mutation is verified.
7. **M7 - Moments interaction writes (request level):** versioned like/unlike,
   comment/reply, delete-comment and delete-post writes with a lock-on-uncertain
   state machine; compile-only tests so far. Publishing remains open.
8. **M8 - Moments interaction inbox (local ledger):** sync-accumulated
   interaction list with an unread badge, local-first read marking and a
   remote watermark write; compile-only tests so far. Remote watermark
   consumption, background sync and a tab-level badge remain open.
9. **M9 - Moments publishing:** text / 1-9 images / one video with a durable
   one-shot ledger and the JNI publish channel; compile-only tests so far,
   location, share cards and the other visibility modes remain open.
10. **M10 - Media sending:** pictures, video, files and voice through the
   outbox with no stored media bytes; compile-only tests so far, stickers,
   transcoding and progress remain open.
11. **M11 - Friend requests and group creation (request level):** discover
   peers, send / accept / reject / reply friend requests with a local
   anti-duplicate journal, and create a chatroom from selected contacts;    compile-only tests so far, no online friend or group mutation is verified.
12. **M12 - Sticker library (request/UI level):** favourite stickers, added
    and discoverable packs, ordering / removal / pack membership writes and the
    local sticker maker behind a per-account journal; compile-only tests so far,
    pack archive download and online reads / sends remain open.
13. **M13 - Cloud favorite management and notes (request/UI level):** tag
    catalog, batch delete / append tags, link creation and editing, cloud note
    create and edit behind a per-account journal, verified attachment export and
    tag-index completion; compile-only tests so far, note media upload, local
    favorites and online mutation remain open.
14. **M14 - Voice and group calls (request/UI level):** outgoing and incoming
    voice calls with banners, 320 ms state polling, the local 16 kHz duplex audio
    engine, mute / speaker, group conference creation and member invites behind a
    per-account journal; compile-only tests so far, video, PiP, audio routing and
    online calls remain open.
15. **M15 - Private conversations (protocol + UI level):** mode switch, P-256 card
    pairing, the iOS-compatible ".xmepriv" envelope, per-thread vault, search and
    export gates, biometric unlock and local destroy; the codec has host interop
    evidence in both directions, the Keystore, biometric and UI paths are
    compile-only, and stickers, card QR codes and private recall remain open.

16. **M16 - Notification alerts and background receive (request/UI level):** the iOS
    alert policy ported with host tests, per-conversation system notifications only
    while background receive is on, and a `specialUse` foreground service that keeps the
    existing sync loop alive with a 「停止接收」 action; the Rust passive-push entry
    points and any device run remain open.
17. **M17 - Payment cards (request/UI level):** red-packet check / one-shot
    open / detail, transfer query, accept and refund, group-collection detail and
    the Keychain-backed WCPaySign key behind a per-account journal; compile-only
    tests so far, sending red packets / transfers and any online payment remain open.
18. **M18 - In-app web viewer (request/UI level):** `web_a8key` resolution with
    MicroMessenger UA, header injection and per-account WebView storage; chat
    links and cloud-favorite links only, Moments / merged-forward link entries,
    WeixinJSBridge, reader mode and any online page load remain open.

19. **M19 - Account logout journal, route refresh and diagnostics (request/UI level):**
    `logout` with a persisted terminal record, `forget`-backed local disconnect / removal,
    `refresh_direct_profile` gated by `direct_profiles_match` and coverage / probe
    diagnostics; automatic route refresh on network change, `begin_saved_device`
    re-confirmation UI and any online logout remain open.

20. **M20 - Interface language (host tests only):** `tr()` on every user-visible string
    with a generated English table (1826 entries) and a Settings language switch
    (跟随系统 / 简体中文 / English); device verification of the switch, a per-page review
    of the English wording and locale-aware formatting remain open.

21. **M21 - Moments share links and forwarded record entries (host tests only):**
    share-card addresses and forwarded-record `linkUrl` open in `WeChatWebScreen`;
    full record expansion with avatars and media, and the local favorites entry
    (F09), remain open.

22. **M22 - Moments media browsing (grid, viewer, album save; host tests only):**
    `media[]` and comment media are projected and downloaded through
    `xm_session_fetch_moments_into`; hardware decoding/download/album writes,
    WXGF/GIF/WebP originals, Channels and mini-program card targets, and local
    retention remain open.
23. **M23 - dev2ios surfaces (five tabs, Discover and Me, PiliPlus, official
    accounts, profile, QR scanner, search, mini programs; host tests only):**
    request/UI level without a device run; scanners, network, WebView and writes
    are unverified on hardware, and Channels / TopStory / Ting / text status /
    card wallet / emoji store / services / radar / chat migration / translation
    and OCR / location remain open.
24. **M24 - alignment tranche (mentions, rich text, composer drafts, Moments retention, media cache, local favorites, video calls, status, wallet, emoji store, services, radar, migration, translation, TopStory, location; host tests only):**
    request/UI level without a device run; cameras, MediaCodec, pip, network and
    writes are unverified on hardware, and Channels / Ting / contact labels /
    on-device OCR and speech remain open.
25. **M25 - Channels video playback (download, digest verification, in-app VideoView, save to file; host tests only):** `channels/ChannelsPlayback`, `channels/ChannelsPlaybackReader`, `channels/ChannelsPlaybackPanel`, JNI `fetchChannelsInto`, the `ChatScreen` / `MessageContent` entry. Remaining: cover artwork, streaming preview, background playback and a persistent cache for ordinary chat video.

## Feasibility background

`docs/android/FEASIBILITY.md` holds the pre-change assessment: which parts are
portable, which are iOS-only (Keychain, UNUserNotificationCenter, AVFoundation,
App Intents, SwiftUI-specific presentation), and the risk table for the
protocol core. Its "iOS-only" list is being worked down: the Keychain and the
VideoToolbox WXGF decoder now each have an Android implementation of the same
host callback, as described above.


## M26 — Device acceptance run (Samsung SM-F9460 / Android 16, 2026-12-21)

After the feature-alignment phase finished (the PARITY matrix has no 「未接入」 rows left),
the androidTest suite was run on the device again.

- `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest` and
  `:app:installDebug :app:installDebugAndroidTest` succeeded; `dumpsys package` showed
  versionName 0.1.0 with lastUpdateTime 2026-12-21 11:52:11 on RFCW70RX3VA.
- 59 non-Compose suites (everything except `pyui/PyPrimitivesTest` and
  `contacts/ContactWriteDialogsTest`) passed in one `am instrument` run: `OK (713 tests)`
  in 6.4 s.
- `contacts/ContactWriteDialogsTest` (Compose, 2 tests): `OK (2 tests)` in 3.4 s.
- `pyui/PyPrimitivesTest` (Compose, 19 tests) passed method by method: 15 passed in the
  first loop, four timed out at 60 s, three of those passed on a retry and the last one
  (`horizontalScroller_showsOnlyTheOverflowingDirection`) passed in a later single-method
  run (1.2 s). Running the whole class at once stalls at a random method in this
  environment (this round: current=9, `playBadge_isHiddenFromAccessibility`), matching
  earlier observations; so this is 19/19 by method, not one continuous run.
- The first full pass had 28 failures; they were fixed to match the iOS semantics
  (call ledger, Moments merge and ledger edge cases, private-codec fingerprint vector) and
  committed as 8589aed7. Two more test-side fixes followed after the device came back
  (879dc8ff): `MomentsInteractionsControllerTest` calls `start()` on the new controller,
  and `MomentsPublisherTest` asserts the intent's `mediaKind == "none"` and the ledger's
  `mediaCount == 0`.
- Host checks: `:app:testDebugUnitTest` 102 files / 1395 tests passed, `cargo test
  --workspace` 796 tests passed, `i18n_translations.py --check` 3123 entries,
  `check_feature_action_bindings.py` OK (21 with account, 37 without generation) and
  `git diff --check` clean.
- `svc power stayon usb` was enabled before the Compose runs. The device dropped off USB
  again right after the last run, so `svc power stayon false` could not be replayed (run it
  when the phone is reconnected; the setting only applies while USB is connected).

**Limits.** These instrumentation tests cover local state, request construction, receipt
parsing, permission/boundary rejection and Compose semantics. They are not an online
end-to-end acceptance: no real WeChat account was used to send messages, pay, call,
publish, migrate or fetch real media in this round. The 397 / 348 counts elsewhere in this
README describe earlier milestones.
