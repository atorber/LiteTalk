# Keep this module's rules conservative: the app ships the same Rust core as
# iOS, so anything stripped here diverges from the shared FFI contract.
-keep class dev.agentwechat.litetalk.native.** { *; }