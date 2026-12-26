# Android read-only media bridge integration

Status: JNI plumbing and offline instrumentation cases only. No UI or RustSession entry is wired by this change. No Gradle execution, Android runtime test, authenticated download or preview success is claimed.

## Host integration required

1. Add `media_bridge.c` as a separate translation unit to the existing `xiaomei` target in `app/src/main/cpp/CMakeLists.txt`. Do not include it textually in `jni_bridge.c`. It has its own includes, C ABI declarations and JNI macro; it uses no shared globals/JNI_OnLoad.
2. Add methods inside the existing RustSession class. Dispatch blocking work on Dispatchers.IO, take `lifetime.read`, check `!closed.get()`, and invoke MediaNative with the existing `handle` while that lock remains held until JNI returns. Never return/capture the handle for deferred work. Follow the existing `calls` ordering where admission mutates session state. Session close can cancel concurrently, but sessionFree must remain behind `lifetime.write`.
3. Create a fresh `MediaNative.Transfer` for each host job. Retain it until JNI returns. Install a coroutine cancellation handler which calls `transfer.cancel()` and do a post-return cancellation check before exposing results. Always close the transfer in finally. Closing while JNI runs cancels and defers native free until return; it does not join the fetch. Cancellation is cooperative at Rust checkpoints, not an immediate interrupt and not account cancellation.
4. Open a fresh app-private cache/staging file with exclusive creation and mode 0600, O_RDWR, offset zero, initially empty. Keep the original ParcelFileDescriptor open for the entire call and allow no competing reader/writer. The native boundary duplicates and checks it (regular, own uid, private permissions, single link, empty, not append, offset zero). Rust makes its own duplicate. Only the host closes its original FD. Duplicates share the open-file offset; seek to zero after verified completion before playback. This boundary cannot prove path privacy, exclusive access or safety from an app-internal racing writer: host ownership is mandatory.
5. Reserve aggregate memory/disk budget and concurrent-job capacity before work. Local `offer(control, false)` calls xm_media_prefetch_reservation, but does not reserve a global budget. Rust enforces per-offer admission/integrity. Max control is 2 MiB; FD receipts max 4096 bytes; picture JSON preview max 2 MiB; voice JNI copy max 16 MiB (caller should pass a smaller appropriate cap). A post-download maximum only bounds copying; it is not a network budget. FD media limits remain the shared Rust variant limits.
6. Parse the exact Rust envelope. Reject null, `kind:error`, missing receipt, wrong receipt kind, bad digest/length, cancellation or stale host account/job. Attachment receipt is `verifiedFile`, video is `verifiedVideo`, original picture is `verifiedPicture` (or `verifiedTranscodedPicture` / `verifiedForwardStandard` for those explicitly requested flags; see session_ffi.rs); file byteCount and sha256 nesting differs between variants. Discard partial staging files on every failure and do not publish or autoplay them. Voice may return a small JSON error envelope instead of audio bytes. Validate that before decoder use.
7. Associate operations/results with an immutable host account/job identity. None of these shared media functions takes a foreground generation. Do not invent one or convert a session pointer to a job token. Registry transfer IDs are independent, positive, process-local monotonic IDs; never reuse or persist them. One fetch is admitted per transfer. Max 64 simultaneously live transfer slots. Invalid/stale transfer IDs are safe no-ops/rejections; arbitrary nonzero session pointers are not safe to probe. Only pass an owned live session under its lifetime lock.

## Exact integer handling

Rust u64 values cross JNI as all 64 bits of Long. Use `.toULong()` to interpret offers/progress. Original picture offer 0 means unavailable, `-1L` / ULong.MAX_VALUE means available without announced size. Transfer progress stage is `(packed shr 56)`, bytes are `packed and 0x00ff_ffff_ffff_ffffuL`. Preserve u64 server IDs, reservation and byte lengths as exact decimal JSON integers/strings according to the shared schema; do not pass through Double or truncate to Int. Kotlin org.json's Long cannot represent unsigned values above Long.MAX_VALUE; serialization must preserve the original decimal value or use an exact-number writer.

## Shared JSON forms

These are descriptions of existing Rust input structs, not authority to synthesize account material. Use message-bound packets stored by the app.

- file: `{thread, server_id, packet}`
- video: `{thread, server_id, packet, copy, standard_cap?}` (copy uses shared Rust CopyKind)
- original picture: `{thread, server_id, packet, transcoded?, forward_standard?}`
- picture preview: `{media:{thread,server_id,packet}, variant, reservation?}`
- voice: `{media:{thread,server_id,packet}, reservation?, encoded?}`
- original offer: `{account,image:{thread,server_id,packet}}`
- prefetch reservation: `{account,media:{thread,server_id,packet},kind,limit?}`

All input structs deny unknown fields. `packet` is the stored message packet in standard base64; `thread` and `server_id` are strings. Picture `variant` is `thumbnail`, `standard`, `original`, or `video_poster`; video `copy` is `standard` or `original`. Optional integer reservation/cap fields are u64. Original flags default false and must not both be true. Preserve source message binding instead of accepting URLs or media credentials from callers.

Success envelope examples (the dynamic key repeats kind):

```json
{"kind":"verifiedFile","verifiedFile":{"byteCount":123,"sha256":"..."}}
{"kind":"verifiedVideo","verifiedVideo":{"file":{"byteCount":123,"sha256":"..."},"format":"..."}}
{"kind":"verifiedPicture","verifiedPicture":{"file":{"byteCount":123,"sha256":"..."},"format":"..."}}
```

For the explicitly selected transcoded/forward-standard modes, both outer kind and payload key change to `verifiedTranscodedPicture` / `verifiedForwardStandard`. Error is `{"kind":"error","error":"..."}`. Require the precise requested mode's kind. `format` is shared Rust output, not the filename supplied by another app.

Picture preview success has `kind:image` and either `imagePreview` (standard-base64 still) plus `previewLimited` (boolean), or `pictureMotion:{frames:[{image:<base64>,milliseconds:<integer>}],cycles:<integer|null>}`. A motion result does not contain imagePreview. The host must explicitly implement bounded motion playback or show an admitted first frame; do not assume every preview is a JPEG or a single image.

Voice defaults `encoded:false`, yielding verified WAVE bytes, not JSON; with encoded:true the shared path can preserve encoded SILK and the host needs that decoder. Session errors yield a JSON error envelope, malformed input yields null. For initial Android playback, request encoded:false and require a valid bounded RIFF/WAVE header before decoding. The iOS caller detects a leading `{` small envelope (1..512 bytes) and parses kind:error first.

Protocol evidence: session_ffi.rs structs at 511..605, read_result at 1654, file/video receipts at 1821/1867, picture receipts at 1953, picture read at 2230, voice C reply at 6005. pictures.rs Preview::into_reply at 49 and Variant at 67; videos.rs CopyKind at 23. Line locations refer to the reviewed source snapshot.

## Unsupported paths

No media sending, credential export/copy, new session, Channels or sticker download API is exposed. Moments prepared-media jobs are exposed as the same two-phase contract iOS uses: `prepareMomentsMedia` admits a frozen one-shot `MomentsMediaJob` on the session queue while the borrowed session lifetime lock is held, then `momentsMediaJobInto` downloads into an owned private file without holding a session pointer. The host validates the bounded refusal envelope and the `verifiedFile` receipt (`MomentsMediaReceipt`), frees the job exactly once (`MomentsMediaJob.close`), and keeps the Transfer live through the download. This bridge does not fake support through the general session JSON call.

## Validation

`MediaBridgeTest.kt` is an Android instrumented offline test: zero session, bad FD before fake-pointer dereference, invalid/stale transfer ID, local malformed/oversized offer, and unsigned packed progress. It does not create a session, request DNS, authenticate or access the network. Run it after CMake integration on an Android target. Existing Android app compilation is needed to check Kotlin/JNI linkage.

Independent C syntax check passed with clang, C11, `-Wall -Wextra -Werror` and JDK17 JNI headers on macOS. `git diff --check` passed. This is not an NDK cross-build or runtime validation.

## Session-bound preview reader

`native/MediaReader.kt` exposes `suspend read(session, storedMessageSnapshot, account, Kind.IMAGE|VOICE)` returning owned `Image(bitmap,limited)` or `Voice(wave)`. On dismissal/replacement, remove the image from UI first, then close the result to release its budget lease. Image.close never recycles a delivered bitmap: RenderThread may still hold it, so GC owns reclamation. Only rejected, never-delivered decodes are recycled immediately. No automatic playback occurs. Result classes deliberately have no data-class copy API: budget ownership must not be duplicated.

Projection evidence: lib.rs:547 uses `msg.server_message_id` for row `id`; :644..649 projects `attachedVoice`; :673..679 projects `attachedImage` (there is no attachedPicture field). pictures.rs:267..277 projects `variants` and `protectedPacket`. voices.rs:131..145 projects `durationMS`/`protectedPacket` or a pending/cancelled `streamState`. The reader only accepts exact string `id`/`threadID`, canonical base64 protectedPacket <=24 KiB, and a finalized supported attachment. It prefers thumbnail, then standard; original-only images and motion previews are explicit Unsupported results. Rust local preflight authenticates account/thread/server-ID/packet binding before a network read.

Budget policy: at most 2 retained/in-flight results and 64 MiB reserved globally; each image reserves 40 MiB, each voice 32 MiB through Result.close. This is an active-result admission limit, not a hard bound on actual GC heap usage: closed results may remain in RenderThread or other references until reclaimed. This intentionally permits only one image result, or two voices, at a time. Image preflight reservation <=12 MiB, voice <=4 MiB. Static image encoded bytes <=1 MiB, dimensions <=4096 per edge and <=4,000,000 pixels; decode bounds first, decode once, request ARGB_8888, check actual allocation <=16,000,000 bytes. JNI image envelope <=2 MiB. Motion is rejected before base64/frame decoding; no unbounded frame allocation/playback is present. Voice maximum is 44+300*16000*2 bytes. Canonical RIFF/WAVE is PCM mono 16 kHz signed 16-bit, exact RIFF/data sizes, fmt size16, align2, byteRate32000; format verified against pinned wechat-protocol silk.rs:160..180 (revision 90baeb1002cf9ec213f9c27367e248b13fab45de).

Cancellation is registered with suspendCancellableCoroutine.invokeOnCancellation before entering the blocking session helper. Its handler calls Transfer.cancel immediately from the cancelling thread; it does not wait for the IO worker/finally. The synchronous JNI block is drained before finally closes the transfer. The reader checks ensureActive before/after decoding and before return, and closes results when cancellation drops a withContext result. No account-wide cancel is used.

Host integration: capture the current account ID and UI/session generation plus the immutable account-scoped stored row before calling read on its existing session. Check those identities before admission and again after read; close and discard a result if they changed. Serialize admission with the controller's current queue; do not hold a UI mutex required by account close or cancellation across the call. On UI replacement, cancel the old coroutine, await/drain where appropriate, and close its previous result before opening another image (budget is retained through display). Render returned Bitmap only while its result remains open; consume Voice.wave only after explicit user playback action. Generic read errors must not fall back to an arbitrary URL, another account or a fresh session.

`MediaReaderTest.kt` adds offline projection/schema, exact u64-ID preservation, canonical base64 and WAVE-header rejection tests. It does not invoke session/network. Android runtime execution remains the integrator's check; no Gradle task was run by this agent.
