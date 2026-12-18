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

## Status: M0 — the bridge is wired end to end

What is verified today:

- `./gradlew clean assembleDebug` produces `app/build/outputs/apk/debug/app-debug.apk`
  (arm64-v8a, ~41 MB) whose `lib/arm64-v8a/libxiaomei.so` carries the JNI
  entry points `Java_dev_agentwechat_litetalk_native_XmNative_loopbackCheck`,
  `…_demoPicture` and `…_buildTarget`, and resolves `xm_loopback_check` from
  the shared Rust archive.
- `python3 ios/Tests/BuildToolchainChecks.py` still passes, so the iOS side
  kept its pinned toolchain after the restructure.
- The two host callbacks the Rust core asks the app for also compile and link
  on Android: `xm_decode_wxgf_still` (MediaCodec) and the four `xm_vault_*`
  functions (Android Keystore), plus the new `xm_preview_picture` C ABI entry.
- **On hardware** (Samsung SM-F9460, Android 16, arm64-v8a, Snapdragon
  SM8550): after `adb install`, the Compose screen's native self-check reports
  `xm_loopback_check = 1`, `xm_demo_picture = 9018 bytes`, `ABI = aarch64`.
- **`./gradlew connectedDebugAndroidTest`** passes 8 instrumented tests
  (`android/app/src/androidTest/.../HostCallbackTest.kt`, fixtures come from the
  shared `Fixtures/` directory): loopback, demo picture, a real WXGF still
  (`Fixtures/static.wxgf`, a 32×24 HEVC picture) decoded to a JPEG/PNG preview
  through `xm_preview_picture`, unknown bytes producing no preview, and the
  Keystore vault round trip, per-slot isolation, ciphertext at rest and
  agreement between the Kotlin and JNI views.
- The hardware HEVC decoders on that phone (`c2.qti.hevc.decoder`,
  `OMX.qcom.video.decoder.hevc`) reject the 32×24 still at `configure` with
  `BAD_VALUE` in every colour format, so `WxgfStillDecoder` orders candidates by
  `CodecCapabilities.isFormatSupported` (API 29+) and hardware acceleration,
  and falls back to the software `c2.android.hevc.decoder` for small pictures.
  Larger stills take the hardware path.

What is **not** verified yet: nothing beyond the M0 surface is implemented — no
login, no message list, no session. The device run covers one arm64 phone; no
emulator or x86 image has been exercised, and no large (≥ 1000 px) WXGF still
has been decoded on hardware yet.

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

## Compose surface (M0)

`MainActivity` shows a single screen: ABI/library identification, a "run native
self-check" action that calls `xm_loopback_check` plus the demo picture decoder
on `Dispatchers.IO`, a result panel, and the compliance notice. It exists to
prove the JNI path, not to be the product UI.

## Roadmap

1. **M1 — session**: port login/QR, lease, and inbox read paths onto a
   Repository layer with `viewModelScope`, keeping all session state inside the
   Rust core (`NativeWorkspace` equivalent, not re-implemented in Kotlin).
2. **M2 — inbox + messaging**: message timeline over SQLite (the Rust core's
   schema), text outbox, media fetch/cache, plus Android-side background
   handling (foreground service + FCM as a *hint* channel, mirroring the iOS
   limits described in `docs/DEVELOPMENT.md`).
3. **M3 — features**: rich content, calls, stickers, contacts — the desktop-free
   feature set the iOS app already proves the protocol for.

## Feasibility background

`docs/android/FEASIBILITY.md` holds the pre-change assessment: which parts are
portable, which are iOS-only (Keychain, UNUserNotificationCenter, AVFoundation,
App Intents, SwiftUI-specific presentation), and the risk table for the
protocol core. Its "iOS-only" list is being worked down: the Keychain and the
VideoToolbox WXGF decoder now each have an Android implementation of the same
host callback, as described above.
