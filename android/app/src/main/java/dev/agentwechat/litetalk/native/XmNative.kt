package dev.agentwechat.litetalk.native

/**
 * Thin JNI surface over the shared Rust protocol bridge.
 *
 * Every symbol here is implemented in `src/main/cpp/jni_bridge.c`, which
 * calls the same `xm_*` C ABI the iOS app links statically. Keep this list
 * deliberately small: the full protocol surface is exposed through a
 * JSON `xm_session_call` request/response pair rather than hundreds of
 * per-feature JNI methods.
 */
object XmNative {
    init {
        System.loadLibrary("xiaomei")
    }

    @JvmStatic external fun prepareDiscovery(): ByteArray?

    /**
     * Resolve only the compiled bootstrap names for [account]. No login, no vault
     * and no WeChat application endpoint is touched; the reply is the same
     * `{"kind":"direct_profile","profile":"<base64>"}` envelope iOS gets.
     */
    @JvmStatic external fun prepareDirectProfile(account: String): ByteArray?

    /** Validate a stored bootstrap profile without opening the network or the vault. */
    @JvmStatic external fun isDirectProfile(profile: ByteArray): Boolean

    /**
     * Reproject this account's stored authenticated commands with no network access.
     * [commands] is the JSON `[{"kind":<i32>,"payload":[<u8>...]}]` array iOS
     * encodes; the reply is a projected sync page. Returns null when the input is
     * malformed, oversized, or the account is empty/over-long.
     */
    @JvmStatic
    external fun reprojectDeferred(commands: ByteArray, account: String): ByteArray?

    /**
     * Subscribe this foreground [generation] to local wake signals. [listener] must
     * expose `fun onPushWake()`; pass null to remove the registration. The listener
     * must not call back into the bridge: Rust holds its wake lock while signalling.
     * Returns false when the generation is stale or the scope was already revoked.
     */
    @JvmStatic
    external fun setPushWake(handle: Long, generation: Long, listener: Any?): Boolean

    /** Drop every wake context bound to [handle]. Call before freeing the session. */
    @JvmStatic external fun releasePushWake(handle: Long)

    @JvmStatic external fun sessionNewDiscovery(profile: ByteArray, installation: ByteArray): Long

    /** Saved-route session: refreshable [route], original [vault] slot binding. */
    @JvmStatic
    external fun sessionNewDirectRoute(route: ByteArray, vault: ByteArray, installation: ByteArray): Long

    @JvmStatic external fun sessionCall(handle: Long, request: ByteArray): ByteArray?
    @JvmStatic external fun sessionCancel(handle: Long)
    @JvmStatic external fun sessionFree(handle: Long)
    @JvmStatic external fun sessionForeground(handle: Long, active: Boolean): Long

    /** Correlation ID from the same canonical UUID algorithm used by iOS. */
    @JvmStatic external fun textClientId(operation: ByteArray): Long

    /** 1 when the bounded loopback transport check passes, 0 otherwise. */
    @JvmStatic
    external fun loopbackCheck(): Int

    /** Synthetic still from the Rust core; proves byte-buffer marshalling. */
    @JvmStatic
    external fun demoPicture(): ByteArray?

    /** Native ABI the shared library was built for. */
    @JvmStatic
    external fun buildTarget(): String

    /**
     * Preview JPEG for arbitrary still bytes (WXGF included). Empty when the
     * Rust core recognises no previewable format.
     */
    @JvmStatic
    external fun previewPicture(input: ByteArray): ByteArray?

    /** Compact Chinese pinyin initials for contact search (backed by Rust `xm_contact_search_initials`). */
    @JvmStatic
    external fun contactSearchInitials(input: String): String?

    /**
     * Vault bridge views used by the instrumented test: same hooks the Rust
     * core calls (xm_vault_*), exposed so the Keystore path can be verified
     * without a logged-in session. Slots are exactly 64 bytes.
     */
    @JvmStatic
    external fun vaultStatus(slot: ByteArray): Int

    @JvmStatic
    external fun vaultSave(slot: ByteArray, value: ByteArray): Int

    @JvmStatic
    external fun vaultLoad(slot: ByteArray): ByteArray?

    @JvmStatic
    external fun vaultDelete(slot: ByteArray): Int
}
