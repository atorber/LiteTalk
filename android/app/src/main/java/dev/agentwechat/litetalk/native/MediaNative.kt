package dev.agentwechat.litetalk.native

import java.util.concurrent.atomic.AtomicLong

/**
 * Read-only JNI plumbing for the EXISTING RustSession owner.
 *
 * Integration contract: RustSession must check !closed and keep lifetime.read
 * held through each blocking fetch. Run on Dispatchers.IO. Never persist or
 * expose the session pointer, create a second session, or copy vault material.
 * These methods do not take a foreground generation: the shared media ABI has
 * no generation argument. Account authority is checked by the borrowed session.
 *
 * The host keeps its private empty MODE_READ_WRITE ParcelFileDescriptor open
 * until fetchInto returns; no other readers/writers may touch it then. JNI and
 * Rust duplicate it and close only their duplicates. The caller closes its FD,
 * discards partial files on every error/null/cancellation, and publishes only
 * after validating the Rust verified receipt and its own account/job identity.
 * A non-null JSON error envelope is NOT a successful download.
 *
 * Control JSON is the same message-bound JSON as iOS (max 2 MiB). No credentials
 * belong in it. Reservations, announced lengths and server IDs are u64 values:
 * retain exact decimal strings/ULong, never convert through Double or Int.
 * Offer -1L means UINT64_MAX (available with unknown size), 0 means unavailable.
 * Preflight reservation is not a global disk/memory budget: the host reserves
 * and releases its own aggregate budget before scheduling any download.
 *
 * No coroutine cancellation is installed here. The host must call Transfer.cancel
 * from its cancellation handler, retain the Transfer through JNI completion,
 * and check cancellation again before exposing a file/preview. Cancel is scoped
 * to this transfer and observed at Rust checkpoints; close does not join it.
 * Moments media is exposed through [fetchMomentsInto] only as the legacy synchronous
 * prepare-and-run wrapper: Rust resolves the source from the authenticated post snapshot,
 * so the control carries no URLs or keys. Channels video is exposed through
 * [fetchChannelsInto]; stickers and media sending remain outside this ABI.
 */
internal object MediaNative {
    init { System.loadLibrary("xiaomei") }

    const val FILE = 0
    const val VIDEO = 1
    const val ORIGINAL_PICTURE = 2
    const val PICTURE_PREVIEW = 0
    const val VOICE = 1
    const val MAX_CONTROL_BYTES = 2 * 1024 * 1024
    const val MAX_PICTURE_REPLY_BYTES = 2 * 1024 * 1024
    const val MAX_VOICE_REPLY_BYTES = 16 * 1024 * 1024

    /**
     * Bounded process registry ID, not a pointer. Invalid/stale IDs fail closed.
     * At most 64 live transfers. Repeated close/cancel is safe during a fetch.
     * One active fetch per Transfer; create a fresh Transfer for each host job.
     */
    class Transfer : AutoCloseable {
        private val current = AtomicLong(transferNew().also { check(it != 0L) { "Media transfer unavailable" } })
        internal val id: Long get() = current.get()
        fun cancel() { transferCancel(current.get()) }
        fun progress(): Progress = Progress(transferProgress(current.get()).toULong())
        override fun close() { transferClose(current.getAndSet(0)) }
    }

    /** Rust packs stage in bits 56..63 and byte progress in bits 0..55. */
    data class Progress(val packed: ULong) {
        val stage: Int get() = (packed shr 56).toInt()
        val bytes: ULong get() = packed and 0x00ff_ffff_ffff_ffffuL
    }

    @JvmStatic external fun transferNew(): Long
    @JvmStatic external fun transferCancel(id: Long)
    @JvmStatic external fun transferProgress(id: Long): Long
    @JvmStatic external fun transferClose(id: Long)

    /** Must run under the borrowed session's lifetime read lock, off UI thread. */
    @JvmStatic external fun fetchInto(
        session: Long, control: ByteArray, fd: Int, transfer: Long, kind: Int
    ): ByteArray?

    /** Authenticated plan length and plaintext sink capped before networking. */
    @JvmStatic external fun fetchFileBounded(
        session: Long, control: ByteArray, fd: Int, transfer: Long, maximum: Long
    ): ByteArray?

    /**
     * Picture returns JSON including its preview; voice returns verified audio
     * bytes or a small JSON error envelope. maximum bounds JNI allocation/copy,
     * not the network reservation. Parse the response before decoding audio.
     */
    @JvmStatic external fun fetchPreview(
        session: Long, control: ByteArray, transfer: Long, kind: Int, maximum: Int
    ): ByteArray?

    /** Pure local admission. Preserve return bits with .toULong(). */

    /**
     * Cloud favorite asset into the caller's private empty file. control is
     * {generation, account, selection}; the reply is a verifiedFile receipt or a
     * problem envelope (favorite_expired / favorite_temporary / media_unavailable).
     */
    @JvmStatic external fun fetchFavoriteInto(
        session: Long, control: ByteArray, fd: Int, transfer: Long
    ): ByteArray?

    /**
     * Moments media into the caller's private empty file. control is
     * {account, generation, post, version, index, preview, comment_index?,
     * comment_kind?}; the reply is a verifiedFile receipt with momentsMediaKind
     * (image / video / sticker) or a problem envelope. Preview jobs are bounded
     * JPEG stills, so a tile never receives a full-size original.
     */
    @JvmStatic external fun fetchMomentsInto(
        session: Long, control: ByteArray, fd: Int, transfer: Long
    ): ByteArray?

    /**
     * 视频号视频：control = {thread, server_id, packet}；回执是 verifiedFile 或 problem。
     * 签名地址与解密密钥只在 Rust 侧，控制面不携带 URL。
     */
    @JvmStatic external fun fetchChannelsInto(
        session: Long, control: ByteArray, fd: Int, transfer: Long
    ): ByteArray?

    @JvmStatic external fun offer(control: ByteArray, original: Boolean): Long

    /** Pure local eligibility check for forwarding a saved media record. */
    @JvmStatic external fun forwardSourceEligible(control: ByteArray): Boolean
}
