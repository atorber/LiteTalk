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
 *
 * Moments prepared jobs ARE exposed, as the two-phase streaming path iOS uses:
 * prepareMomentsMedia freezes the source on the account queue and returns a job
 * handle; momentsMediaJobInto then downloads into a private file without holding
 * a session pointer, so a large video never needs its bytes on the Kotlin heap.
 * A job permits ONE into() call and must be freed exactly once afterwards, whether
 * it was consumed or not. Channels, stickers and media sending are not exposed.
 */
internal object MediaNative {
    init { System.loadLibrary("xiaomei") }

    const val FILE = 0
    const val VIDEO = 1
    const val ORIGINAL_PICTURE = 2
    const val MOMENTS = 3
    const val FAVORITE = 4
    const val CHANNELS = 5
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

    /**
     * A frozen, one-shot Moments media capability. It holds no session pointer, so
     * the download runs without the session lock. Close it exactly once, whether it
     * was consumed or not; a job permits a single [momentsMediaJobInto] call.
     */
    class MomentsMediaJob internal constructor(handle: Long) : AutoCloseable {
        internal val raw = AtomicLong(handle)
        val isOpen: Boolean get() = raw.get() != 0L
        override fun close() {
            val h = raw.getAndSet(0L)
            if (h != 0L) momentsMediaJobFree(h)
        }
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

    /**
     * Freeze a Moments media slot for [control]. Returns a job handle, or 0 when
     * admission was refused. On refusal [failure] receives the Rust JSON refusal
     * envelope and [failureLength][0] its byte count (the envelope has no
     * terminator to scan for). [failure] must be at least 4096 bytes; the native
     * reply is released for you, so nothing borrowed crosses the boundary.
     * Must run under the borrowed session's lifetime read lock, off the UI thread.
     */
    @JvmStatic
    external fun prepareMomentsMedia(
        session: Long, control: ByteArray, failure: ByteArray, failureLength: IntArray,
    ): Long

    /**
     * Consume a prepared job into an empty, exclusively owned private file and
     * return its small JSON receipt (or a JSON error envelope). A job permits one
     * invocation only. Free the job afterwards with [momentsMediaJobFree].
     */
    @JvmStatic
    external fun momentsMediaJobInto(job: Long, fd: Int, transfer: Long): ByteArray?

    /** Release an unused or completed job. Null handles are ignored. */
    @JvmStatic external fun momentsMediaJobFree(job: Long)

    /** Pure local admission. Preserve return bits with .toULong(). */
    @JvmStatic external fun offer(control: ByteArray, original: Boolean): Long

    /** Pure local eligibility check for forwarding a saved media record. */
    @JvmStatic external fun forwardSourceEligible(control: ByteArray): Boolean
}
