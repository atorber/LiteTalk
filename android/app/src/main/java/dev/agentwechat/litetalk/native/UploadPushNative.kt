package dev.agentwechat.litetalk.native

import java.util.concurrent.atomic.AtomicLong

/**
 * JNI declarations for [upload_push_bridge.c]:
 * media uploads, Moments publish, Cloud Favorite upload, stickers/voice codecs,
 * passive push keep-alive, and direct route refresh/probe.
 */
internal object UploadPushNative {
    init {
        XmNative.ensureLoaded()
    }

    /** Cancellable native file/media transfer token. Always close on completion. */
    class TransferToken : AutoCloseable {
        val raw = AtomicLong(transferNew())
        fun cancel() {
            val h = raw.get()
            if (h != 0L) transferCancel(h)
        }
        fun progressBytes(): Long {
            val h = raw.get()
            return if (h != 0L) transferProgress(h) else 0L
        }
        override fun close() {
            val h = raw.getAndSet(0L)
            if (h != 0L) transferFree(h)
        }
    }

    @JvmStatic external fun transferNew(): Long
    @JvmStatic external fun transferCancel(handle: Long)
    @JvmStatic external fun transferProgress(handle: Long): Long
    @JvmStatic external fun transferFree(handle: Long)

    @JvmStatic external fun sendPicture(session: Long, control: ByteArray, jpeg: ByteArray): ByteArray?
    @JvmStatic external fun sendOriginalPicture(
        session: Long, control: ByteArray, jpeg: ByteArray,
        sourceFd: Int, journalFd: Int, transfer: Long,
    ): ByteArray?
    @JvmStatic external fun sendVideo(
        session: Long, control: ByteArray, movie: ByteArray, poster: ByteArray,
    ): ByteArray?
    @JvmStatic external fun sendOriginalVideo(
        session: Long, control: ByteArray, movie: ByteArray, poster: ByteArray,
        sourceFd: Int, journalFd: Int, transfer: Long,
    ): ByteArray?
    @JvmStatic external fun sendVoice(session: Long, control: ByteArray, pcm: ByteArray): ByteArray?
    @JvmStatic external fun sendFile(session: Long, control: ByteArray, contents: ByteArray): ByteArray?
    @JvmStatic external fun sendFileFromFd(
        session: Long, control: ByteArray, sourceFd: Int, journalFd: Int, transfer: Long,
    ): ByteArray?
    @JvmStatic external fun sendSticker(session: Long, control: ByteArray, gif: ByteArray): ByteArray?

    @JvmStatic external fun publishMoment(
        session: Long, control: ByteArray, mediaBlobs: Array<ByteArray>?, transfer: Long,
    ): ByteArray?
    @JvmStatic external fun favoriteUpload(
        session: Long, control: ByteArray, fds: IntArray?, transfer: Long,
    ): ByteArray?

    @JvmStatic external fun isSilkPrefix(data: ByteArray): Boolean
    @JvmStatic external fun voicePcmWav(pcm: ByteArray): ByteArray?
    @JvmStatic external fun decodeImportedSilk(silk: ByteArray): ByteArray?
    @JvmStatic external fun stickerCanSend(data: ByteArray): Boolean
    @JvmStatic external fun stickerStillPreview(data: ByteArray): ByteArray?
    @JvmStatic external fun makeSticker(options: ByteArray, source: ByteArray): ByteArray?
    @JvmStatic external fun builtinSticker(index: Int): ByteArray?
    @JvmStatic external fun fetchSticker(
        session: Long, control: ByteArray, transfer: Long, statusOut: IntArray?,
    ): ByteArray?
    @JvmStatic external fun librarySticker(
        session: Long, control: ByteArray, statusOut: IntArray?,
    ): ByteArray?
    @JvmStatic external fun downloadStickerPack(session: Long, control: ByteArray): ByteArray?
    @JvmStatic external fun savePreparedSticker(
        session: Long, control: ByteArray, gif: ByteArray,
    ): ByteArray?

    @JvmStatic external fun enterPassivePush(
        session: Long, generation: Long, allowReconnect: Boolean,
    ): Boolean
    @JvmStatic external fun resumePassivePush(session: Long, generation: Long): Boolean
    @JvmStatic external fun setPushNetworkPath(session: Long, generation: Long, path: Int): Boolean
    @JvmStatic external fun takePushEvents(session: Long, generation: Long): Long
    @JvmStatic external fun updatePushCursor(session: Long, generation: Long, cursor: ByteArray): Boolean
    @JvmStatic external fun setSceneParked(session: Long, parked: Boolean): Boolean
    @JvmStatic external fun drainPush(session: Long)

    @JvmStatic external fun refreshDirectProfile(profile: ByteArray): ByteArray?
    @JvmStatic external fun probeDirectRoutes(profile: ByteArray): ByteArray?
    @JvmStatic external fun directRouteCoverage(profile: ByteArray): Int
    @JvmStatic external fun directProfilesMatch(route: ByteArray, vault: ByteArray): Boolean
}
