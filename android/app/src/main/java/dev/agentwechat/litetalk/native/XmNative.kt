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
    @JvmStatic external fun sessionNewDiscovery(profile: ByteArray, installation: ByteArray): Long

    /** Saved-route session: refreshable [route], original [vault] slot binding. */
    @JvmStatic
    external fun sessionNewDirectRoute(route: ByteArray, vault: ByteArray, installation: ByteArray): Long

    /** Re-resolves the bootstrap addresses of a stored route; a `direct_profile` envelope or a problem. */
    @JvmStatic external fun refreshDirectProfile(route: ByteArray): ByteArray?

    /** XM_DIRECT_ROUTE_* bits of a stored route; 0 when the profile cannot be decoded. */
    @JvmStatic external fun directRouteCoverage(route: ByteArray): Int

    /** True when [route] and [vault] describe the same enrollment. */
    @JvmStatic external fun directProfilesMatch(route: ByteArray, vault: ByteArray): Boolean

    /** One short and one long bootstrap connect-and-close probe; a `direct_route_probe` reply. */
    @JvmStatic external fun probeDirectRoutes(route: ByteArray): ByteArray?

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

    /**
     * 发表一条朋友圈。request 是 {generation, intent} 的 JSON；media 是 0 项（纯文）、
     * 1..9 张 JPEG，或 [mp4, 封面 JPEG]（视频）。transfer 来自 [transferNew]，可为 0。
     * 回执仍是 JSON；媒体总量超过 64 MiB 时 Rust 侧直接拒绝。该调用会阻塞，勿在主线程调用。
     */
    @JvmStatic
    external fun publishMoment(handle: Long, request: ByteArray, media: Array<ByteArray>, transfer: Long): ByteArray?

    /** 单次传输的取消/进度能力；用完后必须 [transferFree]。 */
    @JvmStatic external fun transferNew(): Long
    @JvmStatic external fun transferCancel(transfer: Long)
    @JvmStatic external fun transferProgress(transfer: Long): Long
    @JvmStatic external fun transferFree(transfer: Long)

    /**
     * 发送一条图片消息（display JPEG，≤4 MiB）。request 是 PictureInput JSON。
     * 回执 kind 为 accepted/rejected/not_submitted/needs_review。阻塞调用，勿在主线程使用。
     */
    @JvmStatic
    external fun sendPicture(handle: Long, request: ByteArray, jpeg: ByteArray): ByteArray?

    /** 发送一条文件消息（内容 ≤ 附件上限）。 */
    @JvmStatic
    external fun sendFile(handle: Long, request: ByteArray, file: ByteArray): ByteArray?

    /** 发送一条视频消息：movie 为 MP4（≤16 MiB），poster 为 JPEG 封面（≤192 KiB）。 */
    @JvmStatic
    external fun sendVideo(handle: Long, request: ByteArray, movie: ByteArray, poster: ByteArray): ByteArray?

    /** 发送一条语音消息：mono 16 kHz s16le PCM（Rust 侧做 SILK 编码）。 */
    @JvmStatic
    external fun sendVoice(handle: Long, request: ByteArray, pcm: ByteArray): ByteArray?

    /** 发送一条表情消息：原始 GIF 字节（Rust 校验 xm_sticker_can_send 同一规则）。 */
    @JvmStatic
    external fun sendSticker(handle: Long, request: ByteArray, gif: ByteArray): ByteArray?

    // —— 表情库 / 表情制作：全部阻塞，勿在主线程调用 ——

    /** 与发送同一套校验（xm_sticker_can_send）：这份字节能否作为表情发送。无需会话。 */
    @JvmStatic
    external fun stickerCanSend(input: ByteArray): Boolean

    /** 从已校验的表情字节解出有界静帧，只用于显示，绝不能替代原图发送。 */
    @JvmStatic
    external fun stickerStillPreview(input: ByteArray): ByteArray?

    /** 读取收藏表情或已添加表情包条目的原图；status 写入 1 字节 ReadError 码（0 = 成功）。 */
    @JvmStatic
    external fun librarySticker(handle: Long, control: ByteArray, status: ByteArray?): ByteArray?

    /** 本地把静帧 / GIF 变成表情（无会话、无网络）；control 是 MakerOptions JSON。 */
    @JvmStatic
    external fun makeSticker(control: ByteArray, source: ByteArray): ByteArray?

    /** 把制作好的 GIF 存进微信收藏（绝不发送到会话）；回执是 library 或 error。 */
    @JvmStatic
    external fun savePreparedSticker(handle: Long, control: ByteArray, gif: ByteArray): ByteArray?

    /**
     * 云笔记新建/编辑：request 是 favorite_notes::Request JSON（generation 由宿主注入），
     * fds 为笔记媒体描述符（本版本为空），transfer 必须来自 [transferNew]。回执形状与
     * cloud_favorite_write 相同。阻塞调用，勿在主线程使用。
     */
    @JvmStatic
    external fun favoriteUpload(handle: Long, request: ByteArray, fds: IntArray?, transfer: Long): ByteArray?

    // —— 通话端口：一次成交通话只取一份，取到即由 Kotlin 持有并负责释放 ——

    /**
     * 从当前前台通话取 PCM 端口，返回 0 表示这一版通话没有可用的端口。
     * [id] 是 64 位小写十六进制的 call id；该调用由会话锁保护，会阻塞。
     */
    @JvmStatic
    external fun takeCallAudio(handle: Long, generation: Long, id: ByteArray): Long

    /** 同一次通话的视频端口（接收 + 摄像头编码上行）。返回 0 表示不可用。 */
    @JvmStatic
    external fun takeCallVideo(handle: Long, generation: Long, id: ByteArray): Long

    /** 每个端口帧固定 320 个样本（16 kHz mono s16le，20 ms）；长度不符一律失败。 */
    const val CALL_FRAME_SAMPLES = 320

    /** 垫音渲染：成功时把 320 个播放样本写回 [pcm]。 */
    @JvmStatic
    external fun callAudioRender(port: Long, pcm: ShortArray): Boolean

    /** 上行采集：只有 generation 匹配当前采集绑定时才被接收。 */
    @JvmStatic
    external fun callAudioCapture(port: Long, generation: Int, pcm: ShortArray): Boolean

    @JvmStatic external fun callAudioActive(port: Long): Boolean
    @JvmStatic external fun callAudioCaptureGeneration(port: Long): Int
    @JvmStatic external fun callAudioSetMuted(port: Long, muted: Boolean): Boolean
    @JvmStatic external fun callAudioStop(port: Long)
    @JvmStatic external fun callAudioFree(port: Long)

    /**
     * 取一帧对端视频（Annex-B access unit，≤512 KiB）。
     * [meta] 至少 4 个元素，写入 [timestampMs, codec, orientation, flags]；
     * codec 9 = H.264、15 = HEVC；flags bit0 = 关键帧、bit1 = 带编码参数、bit2 = 需要重置解码器。
     */
    @JvmStatic
    external fun callVideoPop(port: Long, meta: LongArray): ByteArray?

    @JvmStatic external fun callVideoActive(port: Long): Boolean
    @JvmStatic external fun callVideoSetWatching(port: Long, watching: Boolean): Boolean
    @JvmStatic external fun callVideoRequestKeyframe(port: Long)
    @JvmStatic external fun callVideoResync(port: Long)
    @JvmStatic external fun callVideoFree(port: Long)

    @JvmStatic external fun callVideoCameraCodec(port: Long): Int
    @JvmStatic external fun callVideoCameraRequest(port: Long, enabled: Boolean, mic: Boolean, micOnly: Boolean): Boolean
    @JvmStatic external fun callVideoCameraStatus(port: Long): Int
    @JvmStatic external fun callVideoCameraGeneration(port: Long): Int
    @JvmStatic external fun callVideoCameraNeedKeyframe(port: Long, generation: Int): Boolean
    @JvmStatic external fun callVideoCameraSentPackets(port: Long): Long

    /** 送一份已由 MediaCodec 编好的 access unit；timestamp 用摄像头采集时刻的毫秒数。 */
    @JvmStatic
    external fun callVideoCameraFrame(port: Long, generation: Int, captureMs: Int, bytes: ByteArray): Boolean
}
