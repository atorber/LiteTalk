package dev.agentwechat.litetalk.workspace

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.chat.ChatRequests
import dev.agentwechat.litetalk.chat.ContactCardChoice
import dev.agentwechat.litetalk.chat.QuoteTarget
import dev.agentwechat.litetalk.chat.hasFileAttachment
import dev.agentwechat.litetalk.chat.hasPreviewAttachment
import dev.agentwechat.litetalk.chat.isCanonicalServerID
import dev.agentwechat.litetalk.chat.isMemberIdentity
import dev.agentwechat.litetalk.chat.isPrivateFileEnvelope
import dev.agentwechat.litetalk.chat.ChatOutgoingMedia
import dev.agentwechat.litetalk.chat.MediaReady
import dev.agentwechat.litetalk.chat.MediaSendControl
import dev.agentwechat.litetalk.chat.MediaSendRequests
import dev.agentwechat.litetalk.chat.MediaViewerItems
import dev.agentwechat.litetalk.composer.ComposerBatchResult
import dev.agentwechat.litetalk.composer.ComposerSendPlan
import dev.agentwechat.litetalk.composer.ComposerSendStep
import dev.agentwechat.litetalk.composer.ComposerStepKind
import dev.agentwechat.litetalk.composer.runComposerBatch
import dev.agentwechat.litetalk.login.installationID
import dev.agentwechat.litetalk.moments.MomentsMedia
import dev.agentwechat.litetalk.moments.MomentsInteractionsController
import dev.agentwechat.litetalk.moments.MomentsInteractionsHost
import dev.agentwechat.litetalk.moments.MomentsMediaTransport
import dev.agentwechat.litetalk.moments.MomentsPublish
import dev.agentwechat.litetalk.native.RustSession
import dev.agentwechat.litetalk.native.XmNative
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.native.MomentsMediaReader
import dev.agentwechat.litetalk.native.MediaNative
import dev.agentwechat.litetalk.channels.ChannelsPlaybackReader
import dev.agentwechat.litetalk.channels.ChannelsPlaybackTransport
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.native.FavoriteAssetReader
import dev.agentwechat.litetalk.favorites.FavoriteAsset
import dev.agentwechat.litetalk.favorites.FavoriteNoteRequests
import dev.agentwechat.litetalk.storage.MessageStore
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.contacts.ContactCategory
import dev.agentwechat.litetalk.settings.AppPreferences
import dev.agentwechat.litetalk.settings.AutoDownloadPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import dev.agentwechat.litetalk.stickers.StickerHost
import dev.agentwechat.litetalk.stickers.StickerLibrary
import dev.agentwechat.litetalk.stickers.StickerLibraryReplies
import dev.agentwechat.litetalk.stickers.StickerLibraryReply
import dev.agentwechat.litetalk.stickers.StickerLibraryJournal
import dev.agentwechat.litetalk.stickers.StickerMedia
import dev.agentwechat.litetalk.stickers.PreferencesStickerJournal
import dev.agentwechat.litetalk.calls.CallActionLedger
import dev.agentwechat.litetalk.calls.CallController
import dev.agentwechat.litetalk.calls.CallHost
import dev.agentwechat.litetalk.calls.PreferencesCallActionJournal
import dev.agentwechat.litetalk.payments.PaymentHost
import dev.agentwechat.litetalk.payments.PaymentJournal
import dev.agentwechat.litetalk.moments.MomentsInteractionsModel
import dev.agentwechat.litetalk.moments.interactionSummary
import dev.agentwechat.litetalk.notify.AlertDecision
import dev.agentwechat.litetalk.notify.AlertEntry
import dev.agentwechat.litetalk.notify.AlertKey
import dev.agentwechat.litetalk.notify.AlertSkip
import dev.agentwechat.litetalk.notify.MessageAlerts
import dev.agentwechat.litetalk.notify.MessageNotifier
import dev.agentwechat.litetalk.notify.ReceiveService
import dev.agentwechat.litetalk.privatechat.PrivateConversationHost
import dev.agentwechat.litetalk.privatechat.PrivateEnvelopeRow
import dev.agentwechat.litetalk.privatechat.PrivateVault
import dev.agentwechat.litetalk.privatechat.privateEnvelopeRows
import dev.agentwechat.litetalk.i18n.tr

internal sealed interface AvatarWireOutcome {
    class Pixels(val bytes: ByteArray) : AvatarWireOutcome
    data object Unavailable : AvatarWireOutcome
    data object Transient : AvatarWireOutcome
}
/** 媒体提交结果：分组发送只在 ACCEPTED 时继续下一张（半组宁可停，也不猜）。 */
internal enum class MediaSendOutcome {
    ACCEPTED, REJECTED, NOT_SUBMITTED, NEEDS_REVIEW, SKIPPED, INVALID;

    companion object {
        fun forPhase(phase: String) = when (phase) {
            "accepted" -> ACCEPTED
            "rejected" -> REJECTED
            "not_submitted" -> NOT_SUBMITTED
            else -> NEEDS_REVIEW
        }
    }
}

internal sealed interface InboxState {
    data object Idle : InboxState
    data class Restoring(val account: String) : InboxState
    data class Connected(val account: String, val threads: List<Conversation>, val loading: Boolean, val transport: String?) : InboxState
    data class Paused(val account: String) : InboxState
    data class Failed(val account: String, val message: String, val retryable: Boolean) : InboxState
}

internal class Conversation(
    val id: String,
    val preview: String,
    val timestamp: Long,
    val outgoing: Boolean,
    val title: String = id,
    /** 本机未读数（[MessageStore.conversations] 已算好）；0 表示没有未读。 */
    val unreadCount: Int = 0,
    /** 未读入站消息中是否提及当前账号或全体成员。 */
    val hasMention: Boolean = false,
    /** 群聊最新入站消息发送者昵称（来自本地目录缓存）。 */
    val latestSenderName: String? = null,
)

/** One foreground connection; page data and its cursor commit together before publication. */
internal class InboxController(context: Context, private val saved: SavedAccount) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = MessageStore(app, saved.account)
    private val wire = Mutex()
    private val avatarSerial = Mutex()
    private val priorityCalls = AtomicInteger(0)
    private var operation: Job? = null
    private var owner: RustSession? = null
    private var generation = 0L
    private var foreground = false
    private var nativeGeneration = 0L
    var connectionLease by mutableStateOf(0L)
        private set
    private var olderBoundary: MessageStore.MessagePosition? = null
    private var selectionRevision = 0L
    private val draftWrites = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val draftCache = mutableMapOf<String, String>()
    // The signal is conflated, but snapshots are merged per thread so one chat cannot erase another.
    private val pendingDrafts = linkedMapOf<String, String>()
    private var disposed = false
    private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var hasOlder by mutableStateOf(false)
        private set
    var draft by mutableStateOf("")
        private set
    private var messagesRevision = 0L
    var state: InboxState by mutableStateOf(InboxState.Idle)
        private set
    /** The saved account this controller belongs to. */
    val account: String get() = saved.account
    /** True while a foreground session can carry account-level requests (logout, forget). */
    val liveSession: Boolean get() = foreground && state is InboxState.Connected && nativeGeneration != 0L
    var threads: List<Conversation> by mutableStateOf(emptyList())
        private set
    var selectedThread: String? by mutableStateOf(null)
        private set
    var targetMessageID: String? by mutableStateOf(null)
        private set
    var messages: List<ChatRow> by mutableStateOf(emptyList())
        private set
    var sending by mutableStateOf(false)
        private set

    /** 媒体发送独立于文字发送的忙碌位：附件大文件耗时，不该锁住文字通道。 */
    var mediaSending by mutableStateOf(false)
        private set
    /** 界面是否可见；不可见时（后台收信开启）新消息改发系统通知。随可见的壳层一起创建，默认可见。 */
    var appVisible by mutableStateOf(true)
        private set
    // 本轮接收（自 restore 起）可提醒的入站行：追平后才判定一次，判过的键不再提醒。
    private val alertCandidates = ArrayList<AlertEntry>()
    private val alertedKeys = HashSet<AlertKey>()
    private var alertStartMillis = 0L
    private var lastMomentsSyncMillis = 0L
    private var interactionsRef: MomentsInteractionsController? = null

    /** 当前会话处于私密模式（本机标记）时为 true；私密会话页替代普通聊天页，信封只能在那里解密。 */
    var privateMode by mutableStateOf(false)
        private set
    var canSend by mutableStateOf(false)
        private set
    var notice: String? by mutableStateOf(null)
        private set

    /** 通话台账（每账号一份 SharedPreferences）：提交前预约，回执不明一律记未确认。 */
    private val callLedger: CallActionLedger by lazy {
        CallActionLedger(PreferencesCallActionJournal(app, saved.account))
    }
    private var callControllerRef: CallController? = null

    /** 通话控制器：首个读取它的界面创建，pause/dispose 时释放音频端口与在途轮询。 */
    internal val callController: CallController
        get() = callControllerRef ?: CallController(
            host = object : CallHost {
                override val account: String get() = saved.account
                override val connected: Boolean
                    get() = foreground && state is InboxState.Connected && nativeGeneration != 0L
                override val recordPermissionGranted: Boolean
                    get() = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED

                override suspend fun call(input: JSONObject): JSONObject? = runCatching {
                    featureCall(input)
                }.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    null
                }

                override suspend fun takeAudio(id: String): Long = runCatching {
                    withNativeLease { session, lease -> session.takeCallAudio(lease, id) }
                }.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    0L
                } ?: 0L

                override suspend fun takeVideo(id: String): Long = runCatching {
                    withNativeLease { session, lease -> session.takeCallVideo(lease, id) }
                }.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    0L
                } ?: 0L
            },
            ledger = callLedger,
            scope = scope,
            audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager,
            appContext = app.applicationContext,
        ).also {
            callControllerRef = it
            it.acknowledgeInterrupted()
        }
    /** 各会话未发送草稿快照（供会话列表展示 `[草稿]` 前缀）。 */
    var draftPreviews: Map<String, String> by mutableStateOf(emptyMap())
        private set
    /** 当前会话内群成员发送者 ID → 缓存显示名称映射（无网络请求）。 */
    var senderNames: Map<String, String> by mutableStateOf(emptyMap())
        private set
    /** 分类筛选（空 = 全部）；持久化在 [WorkspacePreferences]，只过滤显示，不改任何数据。 */
    var filter by mutableStateOf(emptySet<ConversationCategory>())
        private set
    /** 置顶优先 + 分类筛选后的可见列表；界面只读它，不自己排序或过滤。 */
    var visibleThreads by mutableStateOf(emptyList<Conversation>())
        private set
    /** 下拉刷新进行中：复用 [restore] 的同步循环，不新建任何网络请求。 */
    var refreshing by mutableStateOf(false)
        private set
    /** 最近一次刷新失败的原因；列表不清空，界面显示可重试的错误行。 */
    var refreshNotice by mutableStateOf<String?>(null)
        private set
    /** 最近一次置顶/免打扰操作的可读结果（失败原因或 stale 提示），成功后自动清空。 */
    var preferenceNotice by mutableStateOf<String?>(null)
        private set
    private val workspacePreferences = WorkspacePreferences(app, saved.account)
    private val preferenceEntries = mutableStateMapOf<String, ThreadPreferenceEntry>()
    // open_thread_preferences 会占用服务端唯一的 proof 槽（thread_preferences.rs:162-215），
    // 所以「open → edit」必须整体串行，读取偏好也要排在它后面。
    private val preferenceWire = Mutex()
    private var preferenceLoad: Job? = null
    private var preferencesLoaded = false
    private val refreshRequests = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var refreshRequested = false
    private var keepListOnFailure = false
    private var businessKinds: Map<String, String> = emptyMap()
    // 批量会话元数据（directory_names）与有界预取的在途任务；切换会话 / retire / dispose 时取消。
    private var directoryLoad: Job? = null
    // 一轮恢复（retire → restore 的一个 generation）只跑一次批量目录；-1 表示从未跑过。
    private var directoryRound = -1L
    private var prefetchJob: Job? = null
    // 已尝试过预取的消息，键为「会话:消息」（消息 id 只在自己的会话里唯一）；只在同一个控制器
    // 生命周期内去重，最多 [PREFETCH_SEEN_LIMIT] 条，超出就整体清空（宁可重试一次，也不无限涨）。
    private val prefetchSeen = mutableSetOf<String>()
    private val readReceipts = ReadReceiptLedger()

    init {
        preferenceEntries.putAll(workspacePreferences.readPreferences())
        filter = workspacePreferences.readFilter()
        persistenceScope.launch {
            try {
                for (signal in draftWrites) persistDraftSnapshots()
            } finally {
                withContext(NonCancellable) {
                    scope.coroutineContext[Job]?.join()
                    // Cancelled controller jobs may finish an already-started IO operation first.
                    // Drain their final draft snapshots before releasing the shared store.
                    persistDraftSnapshots()
                    store.close()
                }
                persistenceScope.cancel()
            }
        }
        scope.launch {
            withContext(Dispatchers.IO) { store.recoverOutbox() }
            publishLocal()
        }
    }

    private suspend fun persistDraftSnapshots() {
        val snapshot = synchronized(pendingDrafts) { pendingDrafts.toMap() }
        for ((thread, text) in snapshot) {
            try {
                store.saveDraft(thread, text)
                synchronized(pendingDrafts) {
                    if (pendingDrafts[thread] == text) pendingDrafts.remove(thread)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep this thread pending for the next edit/wakeup or the final drain.
                // A failed thread must not terminate persistence for the other chats.
                withContext(Dispatchers.Main.immediate) {
                    if (!disposed) notice = tr("草稿暂未保存到本机，请保留当前输入；后续编辑时会重试。")
                }
            }
        }
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (!value) pause() else restore()
    }

    /**
     * 界面可见性，独立于前后台，返回此刻是否保持前台同步。后台收信开启且已连接时，界面不可见
     * 就请求前台服务并保持同步，新消息改发系统通知；回到界面时停掉服务，恢复应用内提醒。
     * 用户在常驻通知上停止过之后，这次离开界面不再自动重启；回到界面即解除。
     */
    fun onAppVisibilityChanged(value: Boolean): Boolean {
        if (disposed) return false
        appVisible = value
        if (value) {
            ReceiveService.resumeStopped()
            ReceiveService.stop(app)
        }
        val keep = !value && wantsBackgroundReceive()
        if (keep) ReceiveService.start(app, saved.account)
        val active = value || keep || ReceiveService.running
        setForeground(active)
        return active
    }

    private fun wantsBackgroundReceive(): Boolean =
        AppPreferences(app).backgroundReceive(saved.account) && MessageNotifier.allowed(app) &&
            !ReceiveService.stoppedByUser && state is InboxState.Connected

    fun restore() {
        val keepList = keepListOnFailure
        keepListOnFailure = false
        if (!foreground) return
        if (owner != null && state is InboxState.Connected) return
        if (operation?.isActive == true) return
        retire()
        val ticket = generation
        alertCandidates.clear()
        alertedKeys.clear()
        alertStartMillis = System.currentTimeMillis()
        state = InboxState.Restoring(saved.account)
        operation = scope.launch {
            var session: RustSession? = null
            try {
                publishLocal()
                // A logout record (settled or not) is a durable local sign-out: the
                // enrollment only comes back after the QR flow re-approves this account.
                val journal = withContext(Dispatchers.IO) {
                    runCatching { AccountLogoutJournal.open(app, saved.account).load() }
                }
                val blocked = journal.getOrNull()
                if (blocked != null || journal.isFailure) {
                    state = InboxState.Failed(
                        saved.account,
                        (blocked?.title ?: tr("本机退出记录无法读取。")) + tr(" 请重新扫码确认本机授权后再连接。"),
                        false,
                    )
                    return@launch
                }
                val installation = withContext(Dispatchers.IO) { installationID(app) }
                session = RustSession.reopen(saved.profile, saved.vault, installation)
                ensureActive()
                if (generation != ticket) return@launch
                owner = session
                val cursor = withContext(Dispatchers.IO) { store.cursor() }
                val resumed = checked(session, request("resume").put("cursor", cursor), 45_000)
                require(resumed.optString("kind") == "connected" && resumed.optString("account") == saved.account)
                nativeGeneration = session.setForeground(true)
                check(nativeGeneration != 0L) { "Foreground permission unavailable" }
                connectionLease++
                var transport: String? = null
                while (isActive && foreground && generation == ticket) {
                    var more = true
                    var pages = 0
                    while (more && pages++ < 50) {
                        var callEvents: JSONArray? = null
                        wire.withLock {
                            val before = withContext(Dispatchers.IO) { store.cursor() }
                            val reply = checked(session, request("sync").put("cursor", before), 30_000)
                            require(reply.optString("kind") == "page")
                            val page = reply.getJSONObject("page")
                            withContext(Dispatchers.IO) { store.applyPage(page, before) }
                            collectAlertCandidates(page)
                            callEvents = page.optJSONArray("callEvents")
                            transport = reply.optString("syncTransport").ifEmpty { null }
                            more = page.optBoolean("hasMore")
                        }
                        ensureActive()
                        if (generation != ticket) return@launch
                        // 来电横幅只在页面游标提交之后才对界面可见（与 iOS 同一顺序）。
                        callEvents?.let { callController.applyCallEvents(it) }
                        state = InboxState.Connected(saved.account, threads, more, transport)
                        publishLocal()
                        if (!more) {
                            // 追平后才提醒（与 iOS 相同）：仍在追历史消息时这一批静默。
                            deliverAlerts()
                            syncMomentsInBackground()
                        }
                        if (!preferencesLoaded) {
                            preferencesLoaded = true
                            loadThreadPreferences(onlyUnknown = false)
                        }
                    }
                    if (more) {
                        notice = tr("仍有消息待同步，正在继续追平…")
                        delay(250)
                    } else {
                        state = InboxState.Connected(saved.account, threads, false, transport)
                        val pulled = refreshRequested
                        refreshRequested = false
                        refreshing = false
                        // 进入列表时一轮、下拉刷新后再一轮；同一轮恢复的静默同步
                        // （约每 3 秒一次）不重复批量，避免重试风暴。
                        loadDirectoryMetadata(force = pulled)
                        if (pulled) loadThreadPreferences(onlyUnknown = true)
                        // 界面可见时约 3 秒一轮；后台收信时放慢到 15 秒，靠前台服务与唤醒锁持续运行。
                        val interval = if (appVisible) SYNC_INTERVAL_MS else BACKGROUND_SYNC_INTERVAL_MS
                        if (withTimeoutOrNull(interval) { refreshRequests.receive() } != null) {
                            refreshing = true
                            refreshRequested = true
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation == ticket) {
                    canSend = false
                    refreshing = false
                    ReceiveService.stop(app)
                    val text = failureText(failure)
                    if (keepList && threads.isNotEmpty()) {
                        // 下拉刷新失败：保留旧列表，只给出可重试的错误行。
                        refreshNotice = text
                        state = InboxState.Connected(saved.account, threads, false, null)
                    } else {
                        state = InboxState.Failed(saved.account, text, failure !is InboxFailure || failure.retryable)
                    }
                }
            } finally {
                refreshing = false
                if (owner === session) { owner = null; canSend = false }
                withContext(NonCancellable + Dispatchers.IO) { session?.close() }
            }
        }
    }

    /**
     * 下拉刷新入口：唤醒已有的同步循环立刻再跑一轮（保留旧列表），没有活动连接时退回
     * [resumeNow] 的重连路径。任何情况下都不清空已发布的列表。
     */
    fun refresh() {
        if (disposed || refreshing) return
        refreshing = true
        refreshNotice = null
        if (owner != null && state is InboxState.Connected) {
            refreshRequests.trySend(Unit)
        } else {
            keepListOnFailure = true
            resumeNow()
        }
    }

    fun threadPreference(thread: String): ThreadPreferenceEntry? = preferenceEntries[thread]

    fun toggleFilter(category: ConversationCategory) {
        filter = toggleConversationCategory(filter, category)
        workspacePreferences.writeFilter(filter)
        republishVisible()
    }

    /** 「全部」胶囊：一键清空所有分类选择。 */
    fun clearFilter() {
        filter = emptySet()
        workspacePreferences.writeFilter(filter)
        republishVisible()
    }

    fun clearPreferenceNotice() { preferenceNotice = null }

    /**
     * 置顶 / 免打扰：先在本地乐观预览（图标立刻出现并重排），再 open → edit，
     * 回执确认后落定，失败或回执含糊则回滚到确认值并给出可读原因。
     */
    fun setThreadPreference(thread: String, kind: ThreadPreferenceKind, value: Boolean) {
        if (disposed) return
        val base = preferenceEntries[thread] ?: ThreadPreferenceEntry()
        if (base.pending != null) return
        if (base.version != null && base.value(kind) == value) return
        preferenceNotice = null
        val attempt = ThreadPreferenceAttempt(thread, newPreferenceOperation(), base.version ?: "", kind, value,
            base.requiresUnfold(kind, value))
        preferenceEntries[thread] = base.preview(attempt)
        republishVisible()
        scope.launch { submitThreadPreference(base, attempt) }
    }

    private suspend fun submitThreadPreference(base: ThreadPreferenceEntry, attempt: ThreadPreferenceAttempt) {
        var confirmed = base
        try {
            preferenceWire.withLock {
                val snapshot = readThreadPreference(attempt.thread)
                    ?: throw InboxFailure(tr("读取会话偏好失败，请稍后重试。"), true)
                confirmed = base.withSnapshot(snapshot)
                if (!confirmed.supports(attempt.kind)) {
                    preferenceNotice = UNSUPPORTED_NOTICE
                    return@withLock
                }
                if (confirmed.value(attempt.kind) == attempt.value) return@withLock
                val bound = attempt.copy(
                    expectedVersion = snapshot.version,
                    requireUnfold = confirmed.requiresUnfold(attempt.kind, attempt.value),
                )
                val reply = featureCall(request("edit_thread_preference").put("intent", bound.toIntent(saved.account)))
                val outcome = parseThreadPreferenceOutcome(reply)
                    ?: throw InboxFailure(tr("修改结果无法识别，请勿重复操作。"), false)
                val settlement = settleThreadPreference(confirmed, bound, outcome)
                confirmed = settlement.entry
                preferenceNotice = settlement.notice
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            preferenceNotice = failureText(failure)
        } finally {
            preferenceEntries[attempt.thread] = confirmed.rollback()
            persistPreferences()
            republishVisible()
        }
    }

    /** 读一次偏好；调用方必须持有 [preferenceWire]（open 会占用服务端唯一的 proof 槽）。 */
    private suspend fun readThreadPreference(thread: String): ThreadPreferenceSnapshot? {
        val reply = featureCall(request("open_thread_preferences").put("thread", thread))
        return reply.optJSONObject("threadPreferences")?.let(::parseThreadPreferenceSnapshot)
    }

    /**
     * 进入列表（以及每次下拉刷新后）拉取偏好；一次失败就停，列表保持现状，不重试风暴。
     * 不可编辑的会话（内置号、gh_ 商业号、畸形 id）直接跳过，不发注定失败的请求。
     */
    private fun loadThreadPreferences(onlyUnknown: Boolean) {
        if (preferenceLoad?.isActive == true) return
        preferenceLoad = scope.launch {
            try {
                for (thread in threads.map { it.id }.take(PREFERENCE_LOAD_LIMIT)) {
                    if (owner == null || state !is InboxState.Connected) break
                    if (!isThreadPreferenceTarget(thread, saved.account)) continue
                    if (preferenceEntries[thread]?.pending != null) continue
                    if (onlyUnknown && preferenceEntries[thread]?.version != null) continue
                    val read = try {
                        preferenceWire.withLock { readThreadPreference(thread) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        break
                    } ?: continue
                    val current = preferenceEntries[thread] ?: ThreadPreferenceEntry()
                    if (current.pending == null) preferenceEntries[thread] = current.mergeRead(read)
                    delay(PREFERENCE_LOAD_INTERVAL_MS)
                }
            } finally {
                persistPreferences()
                republishVisible()
            }
        }
    }

    private fun persistPreferences() {
        workspacePreferences.writePreferences(preferenceEntries.toMap())
    }

    /**
     * 批量补齐会话元数据（标题 / businessKind / 置顶 / 免打扰）。
     *
     * `directory_names` 一次最多两个 peer（Rust `valid_name_peers` 现为 1..=2，与 iOS
     * `WorkspaceDirectory.swift` 的 `min(index + 2, …)` 一致），所以这里两两一批；任何一批失败就
     * 停止本轮批量，不重试风暴，列表保持现状。批量读到的 pinned / muted 只是展示值，真正编辑前
     * 仍由 [submitThreadPreference] 里的 `open_thread_preferences` 取权威 version 与 canPin/canMute。
     */
    private fun loadDirectoryMetadata(force: Boolean = false) {
        if (directoryLoad?.isActive == true) return
        val ticket = generation
        if (!force && directoryRound == ticket) return
        directoryRound = ticket
        val targets = threads.map { it.id }
        if (targets.isEmpty()) return
        directoryLoad = scope.launch {
            try {
                loadDirectoryBatches(
                    threads = targets,
                    own = saved.account,
                    call = { peers -> featureCall(request("directory_names").put("peers", JSONArray(peers))) },
                    merge = { profiles -> mergeDirectoryProfiles(profiles) },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 一批失败即停：列表保持现状，不重试。
            }
        }
    }

    /** 合并一批 profile：先落目录缓存（标题 / businessKind 立刻可用），再合并展示用的偏好值。 */
    private suspend fun mergeDirectoryProfiles(profiles: List<JSONObject>) {
        if (profiles.isEmpty()) return
        withContext(Dispatchers.IO) {
            ContactDirectoryStore(app, saved.account).use { it.mergeProfiles(profiles, "directory_names") }
        }
        mergeDirectoryPreferences(preferenceEntries, profiles, saved.account)
        publishLocal()
        persistPreferences()
        republishVisible()
    }

    /** 置顶优先（组内稳定）+ 分类筛选；只影响显示，不改任何本机或服务端数据。 */
    private fun republishVisible() {
        val pinned = preferenceEntries.filterValues { it.effectivePinned }.keys
        visibleThreads = orderThreads(threads, pinned)
            .filteredBy(filter) { conversationCategory(it.id, businessKinds[it.id]) }
    }

    /**
     * 用户主动点「立即恢复」：这一下点击本身就证明界面在前台，因此不依赖生命周期事件
     * 把 foreground 补齐——否则亮屏但没收到 USER_PRESENT 时按钮会静默无反应。
     */
    fun resumeNow() {
        foreground = true
        restore()
    }

    fun openThread(id: String, target: String? = null) {
        val selection = ++selectionRevision
        MessageNotifier.cancelMessage(app, id)
        prefetchJob?.cancel(); prefetchJob = null
        scope.launch {
            if (!withContext(Dispatchers.IO) { store.canMessage(id) } && threads.none { it.id == id }) return@launch
            val savedDraft = withContext(Dispatchers.IO) { store.draft(id) }
            if (selection != selectionRevision) return@launch
            olderBoundary = null
            hasOlder = false
            messages = emptyList()
            canSend = false
            targetMessageID = null
            draft = draftCache[id] ?: savedDraft
            selectedThread = id
            notice = null
            if (target != null) {
                val found = withContext(Dispatchers.IO) {
                    var before: MessageStore.MessagePosition? = null
                    var result: MessageStore.MessagePosition? = null
                    for (pageIndex in 0 until 20) {
                        ensureActive()
                        val page = store.messages(id, before)
                        val hit = page.rows.firstOrNull { it.optString("id") == target }
                        if (hit != null) {
                            result = MessageStore.MessagePosition(hit.optLong("timestamp"), target)
                            break
                        }
                        if (!page.hasOlder) break
                        val last = page.rows.lastOrNull() ?: break
                        before = MessageStore.MessagePosition(last.optLong("timestamp"), last.getString("id"))
                    }
                    result
                }
                if (selection != selectionRevision) return@launch
                if (found != null) {
                    olderBoundary = found
                    hasOlder = withContext(Dispatchers.IO) { store.messages(id, found, 1).rows.isNotEmpty() }
                    if (selection != selectionRevision) return@launch
                    targetMessageID = target
                } else notice = tr("目标消息已不在本机，或超出最近 1000 条定位范围。")
            }
            publishLocal()
            if (selection == selectionRevision && selectedThread == id) {
                acknowledgeRead(id, messages)
                startPrefetch(id, messages)
            }
        }
    }

    fun closeThread() {
        selectionRevision++; selectedThread = null; targetMessageID = null; messages = emptyList(); canSend = false
        prefetchJob?.cancel(); prefetchJob = null
    }
    fun restoreDraft(row: ChatRow) {
        val thread = selectedThread ?: return
        if (!row.id.startsWith("outbox:")) return
        val selection = selectionRevision
        scope.launch {
            val entry = withContext(Dispatchers.IO) {
                store.outbox(thread).firstOrNull { "outbox:${it.operationID}" == row.id }
            } ?: return@launch
            if (selection != selectionRevision || selectedThread != thread) return@launch
            if (entry.phase !in setOf("not_submitted", "rejected")) return@launch
            if (draft.isNotEmpty()) { notice = tr("请先保存或清空当前草稿，再恢复这条文字。"); return@launch }
            updateDraft(entry.payload.optString("body"))
            notice = tr("文字已恢复为草稿；发送前请确认接收方和内容。")
        }
    }
    fun loadOlder() {
        val thread = selectedThread ?: return
        val boundary = olderBoundary ?: return
        if (messages.size >= MESSAGE_WINDOW_LIMIT) {
            hasOlder = false
            notice = HISTORY_WINDOW_NOTICE
            return
        }
        val selection = selectionRevision
        scope.launch {
            val page = withContext(Dispatchers.IO) { store.messages(thread, before = boundary) }
            if (selection != selectionRevision || selectedThread != thread || olderBoundary != boundary) return@launch
            page.rows.lastOrNull()?.let { olderBoundary = MessageStore.MessagePosition(it.optLong("timestamp"), it.getString("id")) }
            hasOlder = page.hasOlder
            publishLocal()
        }
    }

    /**
     * 单条会话本地标为已读，并尽力发送一次已读回执（若当前会话可构建边界）。
     */
    fun markThreadRead(threadId: String) {
        if (disposed) return
        val thread = threads.firstOrNull { it.id == threadId } ?: return
        val cutoff = if (thread.timestamp >= 10_000_000_000L) thread.timestamp / 1_000L else thread.timestamp
        if (cutoff !in 1L..0xffff_ffffL) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.markRead(threadId, cutoff) }
                publishLocal()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "单条已读清零失败：$threadId", failure)
                return@launch
            }
            val candidateRows = if (selectedThread == threadId) {
                messages
            } else {
                withContext(Dispatchers.IO) {
                    store.messages(threadId, limit = 10).rows.asReversed().map(::chatRow)
                }
            }
            val boundary = selectReadBoundary(threadId, candidateRows) ?: return@launch
            if (!readReceipts.claim(boundary)) return@launch
            try {
                featureCall(
                    request("notify_conversation_read").put(
                        "intent",
                        readReceiptIntent(saved.account, boundary, UUID.randomUUID().toString()),
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "已读回执发送失败：$threadId/${boundary.serverId}", failure)
            }
        }
    }

    /**
     * 批量将当前可见未读会话本地标为已读。
     */
    fun markAllVisibleRead() {
        if (disposed) return
        val targets = visibleThreads.mapNotNull { thread ->
            if (thread.unreadCount <= 0) return@mapNotNull null
            val cutoff = if (thread.timestamp >= 10_000_000_000L) thread.timestamp / 1_000L else thread.timestamp
            if (cutoff in 1L..0xffff_ffffL) thread.id to cutoff else null
        }
        if (targets.isEmpty()) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    targets.forEach { (id, cutoff) -> store.markRead(id, cutoff) }
                }
                publishLocal()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "全部已读清零失败", failure)
            }
        }
    }

    fun dismissNotice() {
        notice = null
    }

    fun updateDraft(text: String) {
        if (disposed) return
        val thread = selectedThread ?: return
        draft = text
        draftCache[thread] = text
        draftPreviews = draftCache.filterValues { it.isNotBlank() }.toMap()
        synchronized(pendingDrafts) { pendingDrafts[thread] = text }
        draftWrites.trySend(Unit)
    }

    private fun chatRow(row: JSONObject) = ChatRow(row.getString("id"), row.optString("body"),
        row.optBoolean("outgoing"), row.optLong("timestamp"), payload = row.toString())

    /**
     * Bind feature reads to this exact account and foreground connection.
     *
     * The Rust request enum is `#[serde(tag = "action", deny_unknown_fields)]`, so a key the
     * target variant does not declare makes the whole call `invalid_request`. Only the variants
     * listed in [ACTIONS_WITH_ACCOUNT] accept `account`, and only the ones outside
     * [ACTIONS_WITHOUT_GENERATION] accept `generation`; both sets mirror
     * `enum Request` in rust/crates/protocol-bridge/src/session_ffi.rs.
     */
    suspend fun featureCall(input: JSONObject): JSONObject {
        val ticket = generation
        val session = owner ?: error(tr("连接尚未就绪"))
        val lease = nativeGeneration
        check(foreground && state is InboxState.Connected && lease != 0L) { tr("连接尚未就绪") }
        priorityCalls.incrementAndGet()
        return try {
            wire.withLock {
                check(ticket == generation && foreground && owner === session) { tr("连接已切换") }
                val bound = bindFeatureRequest(input, saved.account, lease)
                val reply = checked(session, bound, 30_000)
                check(ticket == generation && foreground && owner === session) { tr("连接已切换") }
                if (input.optString("action") == "directory" && reply.optString("kind") == "directory") {
                    val ids = reply.getJSONObject("directory").getJSONArray("identities")
                    val peers = List(ids.length()) { ids.getString(it) }
                    withContext(Dispatchers.IO) { store.rememberPeers(peers) }
                }
                reply
            }
        } finally {
            priorityCalls.decrementAndGet()
        }
    }

    /**
     * Account-level logout on the live session. Rust bounds the exchange at 35 s and
     * then shuts the session down, so this waits longer than a normal feature call;
     * the journal must already hold the `submitting` intent before this is invoked.
     */
    suspend fun logoutCall(input: JSONObject): JSONObject {
        val ticket = generation
        val session = owner ?: error(tr("连接尚未就绪"))
        val lease = nativeGeneration
        check(foreground && state is InboxState.Connected && lease != 0L) { tr("连接尚未就绪") }
        return try {
            wire.withLock {
                check(ticket == generation && foreground && owner === session) { tr("连接已切换") }
                checked(session, bindFeatureRequest(input, saved.account, lease), 50_000)
            }
        } finally {
            // The host closes the session after a logout; nothing else may reuse it.
            if (owner === session) retire()
        }
    }

    /**
    * Native-only submissions (media sends, Moments publish) bypass [featureCall]: they carry
    * their own control JSON, so they need the live session plus the foreground lease instead.
    *
    * Returns null when there is no foreground connection or it changed while waiting for the
    * wire; callers must treat null as "not submitted" and never retry blindly. [block] runs
    * while the wire is held, so it must not call back into [featureCall] or this function.
    */
    internal suspend fun <T> withNativeLease(block: suspend (RustSession, Long) -> T): T? {
        if (disposed) return null
        val ticket = generation
        val session = owner ?: return null
        val lease = nativeGeneration
        if (!foreground || lease == 0L || state !is InboxState.Connected) return null
        return wire.withLock {
            if (ticket != generation || !foreground || owner !== session || nativeGeneration != lease) {
                return@withLock null
            }
            block(session, lease)
        }
    }

    /**
     * 朋友圈发表（P06）：一次同步 native 调用，control = {generation, intent}，媒体字节内联传入。
     *
     * 发表不进 outbox（未决记录由 MomentsPublishLedger 负责），这里只做三件事：拿前台租约 →
     * 调一次 RustSession.publishMoment → 把原始回执交回，绝不重试或补发。
     * 返回 null = 根本没有提交（会话/租约不可用）；拿不到回执或回执无法解码一律抛异常，
     * 由调用方按「结果未知」锁定入口（可能已发表，不能当成未提交）。
     */
    internal suspend fun publishMoment(intent: JSONObject, media: List<ByteArray>): JSONObject? {
        val reply = withNativeLease { session, lease ->
            val control = MomentsPublish.envelope(lease, intent).toString().toByteArray(Charsets.UTF_8)
            session.publishMoment(control, media.toTypedArray(), 0L)
                ?: throw IllegalStateException(tr("发表未取得回执"))
        } ?: return null
        return JSONObject(String(reply, Charsets.UTF_8))
    }

    /** 支付卡片详情面板的宿主；红包/转账/群收款 RPC 一律经 featureCall（宿主注入 account/generation）。 */
    internal fun paymentHost(): PaymentHost = object : PaymentHost {
        override val account: String get() = saved.account
        override val connected: Boolean get() = state is InboxState.Connected
        override fun isReading(threadID: String): Boolean = selectedThread == threadID
    }

    /** 红包「只拆一次」台账，按账号保存。 */
    internal fun paymentJournal(): PaymentJournal = PaymentJournal(app, saved.account)

    /**
     * 云笔记提交（F05/F08）：control = {generation, account, operation, plan}；纯文字笔记没有附件，fds 传 null。
     * 返回 null = 根本没有提交（会话/租约不可用）；拿不到回执一律抛异常，由调用方按「结果未知」锁定入口，绝不重试。
     */
    internal suspend fun uploadFavoriteNote(request: JSONObject): JSONObject? {
        val reply = withNativeLease { session, lease ->
            val control = FavoriteNoteRequests.bind(request, lease).toString().toByteArray(Charsets.UTF_8)
            val transfer = XmNative.transferNew()
            try {
                session.favoriteUpload(control, null, transfer) ?: throw IllegalStateException(tr("笔记提交未取得回执"))
            } finally {
                XmNative.transferFree(transfer)
            }
        } ?: return null
        return JSONObject(String(reply, Charsets.UTF_8))
    }

    /**
     * 收藏附件读取（F04）：按当前租约构造 selection，下载到应用缓存目录并校验长度与摘要。
     * 失败一律抛异常；调用方负责关闭返回的 Result（关闭时删除缓存文件）。
     */
    suspend fun readFavoriteAsset(record: JSONObject, asset: FavoriteAsset, onProgress: (Float) -> Unit): FavoriteAssetReader.Result {
        val result = withNativeLease { session, lease ->
            val control = FavoriteAsset.fetchControl(saved.account, lease, record, asset).toString().toByteArray(Charsets.UTF_8)
            FavoriteAssetReader.read(session, control, saved.account, app.cacheDir, asset.suggestedName, asset.bytes, onProgress)
        } ?: throw IllegalStateException(tr("当前无法读取收藏附件"))
        return result
    }

    /**
     * 朋友圈/评论媒体读取（P03/P04）：按当前租约构造 control（不含 URL），下载到应用缓存目录并校验
     * 长度与摘要。失败一律抛异常（MomentsMedia.Rejected 带 iOS 同款文案）；调用方负责关闭返回的 Result。
     */
    suspend fun readMomentMedia(target: MomentsMedia.Target): MomentsMediaReader.Result =
        withNativeLease { session, lease ->
            MomentsMediaReader.read(session, MomentsMedia.control(saved.account, lease, target), app.cacheDir)
        } ?: throw IllegalStateException(tr("当前无法读取朋友圈媒体"))

    internal fun momentsMediaTransport(): MomentsMediaTransport = MomentsMediaTransport { readMomentMedia(it) }

    /** 视频号视频（M02）：把 channelsPacket 交给 Rust 现解析并下载，长度与摘要校验在 ChannelsPlaybackReader 里完成。 */
    suspend fun readChannelsVideo(control: ByteArray): ChannelsPlaybackReader.Result =
        withNativeLease { session, lease -> ChannelsPlaybackReader.read(session, control, app.cacheDir) }
            ?: throw IllegalStateException(tr("当前无法下载视频号视频"))

    internal fun channelsPlaybackTransport(): ChannelsPlaybackTransport =
        ChannelsPlaybackTransport { readChannelsVideo(it) }

    /** 表情库写操作台账：每账号一份，随控制器存活；面板打开时复用这一份（已在首次创建时 load）。 */
    private val stickerLedger: StickerLibraryJournal by lazy {
        StickerLibraryJournal(saved.account, PreferencesStickerJournal(app, saved.account))
            .also { it.load() }
    }

    internal fun stickerJournal(): StickerLibraryJournal = stickerLedger

    /**
     * 表情面板宿主。控制面走 [withNativeLease] + RustSession.call：sticker_library 不在
     * featureCall 白名单里，generation 只能由这里按命令决定（仅 reconcile 带当前前台租约，
     * 其余命令带 generation 会被 Rust 判 invalid_request）。
     *
     * 写操作从不重试；结果未知（超时 / 回执无法解析）一律交回面板，由面板按 needs_review 锁定。
     */
    internal fun stickerHost(): StickerHost = object : StickerHost {
        override val account: String get() = saved.account

        override val connected: Boolean
            get() = foreground && state is InboxState.Connected && nativeGeneration != 0L

        override suspend fun library(query: JSONObject, reconcile: Boolean): StickerLibraryReply {
            val reply = runCatching {
                withNativeLease { session, lease ->
                    session.call(StickerLibrary.request(query, if (reconcile) lease else null), 60_000)
                }
            }.getOrElse { failure ->
                if (failure is CancellationException) throw failure
                return StickerLibraryReply.Failed(
                    if (failure is RustSession.TimedOut) "timeout" else "unavailable",
                )
            } ?: return StickerLibraryReply.Failed("cancelled")
            return StickerLibraryReplies.parse(reply)
        }

        override suspend fun asset(id: String, pack: String?): ByteArray? {
            if (!StickerLibrary.validDigest(id)) return null
            if (pack != null && !StickerLibrary.validPack(pack)) return null
            val control = StickerLibrary.asset(id, pack).toString().toByteArray(Charsets.UTF_8)
            if (control.size > StickerLibrary.MAX_CONTROL_BYTES) return null
            val result = runCatching {
                withNativeLease { session, _ -> session.librarySticker(control) }
            }.getOrElse { failure ->
                if (failure is CancellationException) throw failure
                return null
            } ?: return null
            val bytes = result.bytes ?: return null
            return if (StickerMedia.sizeReason(bytes) == null) bytes else null
        }

        override suspend fun canSend(bytes: ByteArray): Boolean =
            withContext(Dispatchers.IO) { StickerMedia.canSend(bytes) }

        override suspend fun send(bytes: ByteArray): Boolean {
            val thread = selectedThread ?: return false
            if (disposed || !foreground || !this@InboxController.canSend || mediaSending) return false
            val reason = MediaSendRequests.stickerBytesReason(bytes) ?: StickerMedia.sizeReason(bytes)
            if (reason != null) {
                notice = reason
                return false
            }
            val ticket = generation
            mediaSending = true
            notice = null
            return try {
                submitMediaOperation(
                    thread = thread,
                    body = tr("[表情]"),
                    build = { operation, clientId, createdAt ->
                        MediaSendRequests.stickerControl(operation, saved.account, thread, clientId, createdAt)
                    },
                    submit = { session, control -> session.sendSticker(control, bytes) },
                ) == MediaSendOutcome.ACCEPTED
            } finally {
                mediaSending = false
                if (ticket == generation) publishLocal()
            }
        }

        override suspend fun make(source: ByteArray, edge: Int): ByteArray? =
            withContext(Dispatchers.IO) { StickerMedia.make(source, edge) }

        override suspend fun savePrepared(operation: String, id: String, gif: ByteArray): StickerLibraryReply {
            if (!StickerLibrary.validOperation(operation) || !StickerLibrary.validDigest(id)) {
                return StickerLibraryReply.Failed("invalid_request")
            }
            if (StickerMedia.sizeReason(gif) != null || gif.size > StickerMedia.MAX_GIF_BYTES) {
                return StickerLibraryReply.Failed("invalid_request")
            }
            if (StickerMedia.digest(gif) != id) return StickerLibraryReply.Failed("invalid_request")
            val control = StickerLibrary.preparedSave(operation, id).toString().toByteArray(Charsets.UTF_8)
            val reply = runCatching {
                withNativeLease { session, _ -> session.savePreparedSticker(control, gif) }
            }.getOrElse { failure ->
                if (failure is CancellationException) throw failure
                return StickerLibraryReply.Failed(
                    if (failure is RustSession.TimedOut) "timeout" else "unavailable",
                )
            } ?: return StickerLibraryReply.Failed("cancelled")
            return runCatching { StickerLibraryReplies.parse(JSONObject(String(reply, Charsets.UTF_8))) }
                .getOrElse { StickerLibraryReply.Failed("invalid_reply") }
        }
    }

    /**
     * 朋友圈互动收件箱的宿主桥接。
     *
     * moments_sync 的 Rust 变体没有 account 字段（只有 generation），moment_notices_read 两者都有；
     * 这里一律走 featureCall，由它按白名单注入，避免 deny_unknown_fields 整包拒绝。
     * 台账读写另走 store（同一 SQLite 连接、串行）。
     */
    /** 私密会话页的宿主：密文以普通文件消息提交；原件按消息 ID 读回私有缓存；销毁只清本机记录。 */
    internal fun privateHost(): PrivateConversationHost = object : PrivateConversationHost {
        override suspend fun sendEncrypted(name: String, bytes: ByteArray): Boolean {
            val thread = selectedThread ?: return false
            if (disposed || !foreground || !canSend || mediaSending) return false
            val ticket = generation
            mediaSending = true
            notice = null
            val outcome = try {
                submitMediaOperation(
                    thread = thread,
                    body = tr("[文件] ") + name,
                    build = { operation, clientId, createdAt ->
                        MediaSendRequests.fileControl(operation, saved.account, thread, clientId, createdAt, name)
                    },
                    submit = { session, control -> session.sendFile(control, bytes) },
                )
            } finally {
                mediaSending = false
                if (ticket == generation) publishLocal()
            }
            return outcome == MediaSendOutcome.ACCEPTED
        }

        override suspend fun download(messageID: String): ByteArray? {
            val session = owner ?: return null
            val thread = selectedThread ?: return null
            if (!foreground || state !is InboxState.Connected) return null
            val ticket = generation
            priorityCalls.incrementAndGet()
            val result = try {
                wire.withLock {
                    check(ticket == generation && owner === session && foreground && selectedThread == thread)
                    val stored = withContext(Dispatchers.IO) { store.message(thread, messageID) } ?: return@withLock null
                    check(privateEnvelopeName(stored) != null) { tr("只有私密信封可在私密会话页读取。") }
                    readChecked(session, stored, null, ticket, thread)
                }
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                Log.d(TAG, "Private envelope download failed", failure)
                null
            } finally {
                priorityCalls.decrementAndGet()
            } ?: return null
            return try {
                withContext(Dispatchers.IO) { result.file.inputStream().use { stream -> stream.readBytes() } }
            } finally {
                result.close()
            }
        }

        override suspend fun destroy(through: Long): Boolean {
            val thread = selectedThread ?: return false
            withContext(Dispatchers.IO) { store.destroyThreadMessages(thread, through) }
            publishLocal()
            return true
        }
    }

    /** 当前会话的已落库私密信封（文件名 `<uuid>.xmepriv`），供私密会话页在解锁后入库。 */
    internal suspend fun privateEnvelopes(): List<PrivateEnvelopeRow> = privateEnvelopeRows(messages)

    /** 切换当前会话的私密模式（仅本机标记，无服务端协议）；成功后刷新本地快照。 */
    internal fun setPrivateMode(enabled: Boolean): Boolean {
        val thread = selectedThread ?: return false
        // 私密会话只对普通联系人开放：群聊、企业微信与商业号没有一对一的配对对象。
        if (conversationPeerFamily(thread) != 4) return false
        val vault = PrivateVault.forThread(app, saved.account, thread)
        val changed = vault.setEnabled(enabled)
        if (changed) scope.launch { publishLocal() }
        return changed
    }

    internal fun momentsInteractions(scope: CoroutineScope): MomentsInteractionsController =
        MomentsInteractionsController(
            host = object : MomentsInteractionsHost {
                override val account: String get() = saved.account
                override val connected: Boolean
                    get() = foreground && state is InboxState.Connected && nativeGeneration != 0L

                override suspend fun momentsSync(key: ByteArray?): JSONObject? = runCatching {
                    val command = JSONObject().put("action", "moments_sync")
                    if (key != null && key.isNotEmpty()) {
                        command.put("key", android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP))
                    }
                    featureCall(command)
                }.getOrNull()

                override suspend fun markNoticesRead(through: Long): JSONObject? = runCatching {
                    featureCall(JSONObject().put("action", "moment_notices_read").put("through", through))
                }.getOrNull()

                override suspend fun <T> store(block: suspend (MessageStore) -> T): T? =
                    withContext(Dispatchers.IO) { runCatching { block(store) }.getOrNull() }
            },
            scope = scope,
            onFresh = ::deliverMomentsNotice,
        ).also { interactionsRef = it }

    /**
     * 「分享名片」的本地候选：只列协议允许作为名片目标的 ordinary 联系人。
     *
     * 只读本机目录缓存，不发网络请求；群、企业微信、公众号与自己都被排除。
     * 缓存为空时对话框会提示先到通讯录刷新，不会退回发送任意 id。
     */
    suspend fun contactCardChoices(): List<ContactCardChoice> = withContext(Dispatchers.IO) {
        ContactDirectoryStore(app, saved.account).use { directory ->
            directory.snapshot().rows.asSequence()
                .filter { it.category == ContactCategory.DIRECT && it.id != saved.account }
                .filter { isMemberIdentity(it.id) }
                .map { ContactCardChoice(it.id, it.title) }
                .distinctBy { it.username }
                .sortedBy { it.name.lowercase() }
                .toList()
        }
    }

    /** 「新的朋友」：本机由 sync 页落的 friendRequests 投影（最新在前，最多 200 条）。 */
    internal suspend fun friendRequestRows(limit: Int = 200): List<JSONObject> = withContext(Dispatchers.IO) {
        store.friendRequests(limit)
    }

    /** 删除本机一条申请记录（不改微信上的好友关系）。 */
    internal suspend fun forgetFriendRequest(serverID: String): Boolean = withContext(Dispatchers.IO) {
        store.removeFriendRequest(serverID)
        true
    }

    private fun shouldYieldAvatar(): Boolean =
        sending ||
            refreshing ||
            (state as? InboxState.Connected)?.loading == true ||
            directoryLoad?.isActive == true ||
            preferenceLoad?.isActive == true ||
            priorityCalls.get() > 0

    /**
     * 低优先级串行头像通道：全应用同一时刻最多 1 个头像网络请求在途，主动礼让发信、
     * 同步、目录读取与媒体下载。Rust 侧内部已有 8 秒超时，不会触发 30 秒看门狗销毁会话。
     */
    suspend fun fetchAvatarBytes(peer: String, room: String? = null): AvatarWireOutcome {
        if (disposed || !foreground || state !is InboxState.Connected || owner == null || nativeGeneration == 0L) {
            return AvatarWireOutcome.Transient
        }
        return avatarSerial.withLock {
            var waited = 0
            while (shouldYieldAvatar()) {
                currentCoroutineContext().ensureActive()
                if (disposed || !foreground || state !is InboxState.Connected || owner == null || nativeGeneration == 0L) {
                    return@withLock AvatarWireOutcome.Transient
                }
                if (waited >= 100) return@withLock AvatarWireOutcome.Transient
                delay(120)
                waited++
            }
            val ticket = generation
            val session = owner ?: return@withLock AvatarWireOutcome.Transient
            val lease = nativeGeneration
            if (disposed || !foreground || state !is InboxState.Connected || lease == 0L) {
                return@withLock AvatarWireOutcome.Transient
            }
            try {
                wire.withLock {
                    if (ticket != generation || !foreground || owner !== session || state !is InboxState.Connected || nativeGeneration == 0L) {
                        return@withLock AvatarWireOutcome.Transient
                    }
                    val command = request("avatar_preview")
                        .put("generation", nativeGeneration)
                        .put("peer", peer)
                    if (room != null) command.put("room", room)
                    val reply = session.call(command, 30_000)
                    if (ticket != generation || owner !== session) return@withLock AvatarWireOutcome.Transient
                    val kind = reply.optString("kind")
                    if (kind == "avatar_preview") {
                        val avatar = reply.optJSONObject("avatar") ?: return@withLock AvatarWireOutcome.Unavailable
                        val roomMatches = if (room == null) avatar.isNull("room") else avatar.optString("room") == room
                        if (avatar.optString("peer") != peer || !roomMatches) {
                            return@withLock AvatarWireOutcome.Unavailable
                        }
                        val encoded = avatar.optString("pixels")
                        if (encoded.length !in 1..180_000) return@withLock AvatarWireOutcome.Unavailable
                        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()
                            ?: return@withLock AvatarWireOutcome.Unavailable
                        return@withLock if (bytes.size in 1..131_072) {
                            AvatarWireOutcome.Pixels(bytes)
                        } else {
                            AvatarWireOutcome.Unavailable
                        }
                    }
                    val err = reply.optString("error")
                    if (err in setOf("busy", "transport_unavailable", "cancelled", "invalid_state")) {
                        AvatarWireOutcome.Transient
                    } else {
                        AvatarWireOutcome.Unavailable
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AvatarWireOutcome.Transient
            }
        }
    }

    suspend fun readMedia(row: ChatRow): MediaReader.Result {
        val ticket = generation
        val session = owner ?: error(tr("连接尚未就绪"))
        val thread = selectedThread ?: error(tr("会话已关闭"))
        check(foreground && state is InboxState.Connected) { tr("连接尚未就绪") }
        priorityCalls.incrementAndGet()
        return try {
            wire.withLock {
                check(ticket == generation && owner === session && foreground && selectedThread == thread)
                // Resolve the current stored row: never trust a stale UI attachment after a recall.
                val stored = withContext(Dispatchers.IO) {
                    store.message(thread, row.id)
                } ?: error(tr("消息已不在本机"))
                currentCoroutineContext().ensureActive()
                check(ticket == generation && owner === session && foreground && selectedThread == thread)
                val kind = mediaKindOf(stored)
                // 视频要先落成本机临时文件（[MediaReader.Video] 的 close 会删掉它），所以这里也要给缓存目录。
                val result = MediaReader.read(session, stored, saved.account, kind, app.cacheDir)
                try {
                    currentCoroutineContext().ensureActive()
                    check(ticket == generation && owner === session && foreground && selectedThread == thread)
                    result
                } catch (failure: Throwable) { result.close(); throw failure }
            }
        } finally {
            priorityCalls.decrementAndGet()
        }
    }

    /**
     * 缩略图（图片降采样 / 视频封面）：失败只返回 null，界面自己回退到图标占位；
     * 取不到缩略图不是错误，不值得把整条消息标红。取消仍然照常向上抛。
     */
    suspend fun readThumbnail(row: ChatRow): Bitmap? {
        val ticket = generation
        val session = owner ?: return null
        val thread = selectedThread ?: return null
        if (!foreground || state !is InboxState.Connected) return null
        priorityCalls.incrementAndGet()
        return try {
            wire.withLock {
                check(ticket == generation && owner === session && foreground && selectedThread == thread)
                val stored = withContext(Dispatchers.IO) { store.message(thread, row.id) } ?: return@withLock null
                currentCoroutineContext().ensureActive()
                try {
                    MediaReader.readThumbnail(session, stored, saved.account)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "缩略图读取失败：${row.id}", failure)
                    null
                }
            }
        } finally {
            priorityCalls.decrementAndGet()
        }
    }

    /**
     * 已读：先本地清零未读（[MessageStore.markRead] + 重新发布），再**尽力**发一次
     * `notify_conversation_read`。发送失败只记日志，不影响界面。
     */
    private fun acknowledgeRead(thread: String, rows: List<ChatRow>) {
        if (disposed || !foreground) return
        val boundary = selectReadBoundary(thread, rows) ?: return
        if (!readReceipts.claim(boundary)) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.markRead(thread, boundary.throughTime) }
                publishLocal()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "本地已读清零失败：$thread", failure)
            }
            try {
                featureCall(
                    request("notify_conversation_read").put(
                        "intent",
                        readReceiptIntent(saved.account, boundary, UUID.randomUUID().toString()),
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "已读回执发送失败：$thread/${boundary.serverId}", failure)
            }
        }
    }

    /**
     * 有界自动下载预取：阈值按账号存在本机；候选由 [AutoDownloadPrefetch] 纯逻辑选出，真正的
     * 下载仍走既有 [readMedia] / [readFile]（先 [MediaNative.offer] 准入）。任何失败静默忽略，
     * 绝不影响正常读取路径与界面；切换会话 / [retire] / [dispose] 时取消。
     */
    private fun startPrefetch(thread: String, rows: List<ChatRow>) {
        // 没有本机媒体缓存时，预取只会把字节下载下来再立刻释放/删除：白耗流量、没有任何收益。
        // 在缓存层落地之前这里不做任何网络读取；设置页也暂不提供这个开关。
        if (disposed || !foreground || !PREFETCH_ENABLED) return
        val maxBytes = AppPreferences(app).autoDownloadMaxBytes(saved.account)
        if (!AutoDownloadPolicy.isEnabled(maxBytes)) return
        val prefix = "$thread:"
        val seen = prefetchSeen.filter { it.startsWith(prefix) }.mapTo(mutableSetOf()) { it.removePrefix(prefix) }
        val candidates = AutoDownloadPrefetch.selectCandidates(rows, maxBytes, seen)
        if (candidates.isEmpty()) return
        if (prefetchSeen.size > PREFETCH_SEEN_LIMIT) prefetchSeen.clear()
        prefetchSeen += candidates.map { prefix + it.id }
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            for (row in candidates) {
                ensureActive()
                try {
                    prefetchOne(thread, row)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // 预取失败一律静默：不影响正常读取路径与界面。
                }
            }
        }
    }

    private suspend fun prefetchOne(thread: String, row: ChatRow) {
        val stored = withContext(Dispatchers.IO) { store.message(thread, row.id) } ?: return
        if (hasFileAttachment(row)) {
            // 文件没有 offer ABI（见 MessageFileReader 头注释），本地元数据准入即可；
            // 结果必须立刻关闭：close 删除暂存文件并释放全局 busy，否则会堵住手动下载。
            MessageFileReader.prepare(stored, saved.account)
            readFile(row).close()
            return
        }
        if (!hasPreviewAttachment(row)) return
        val kind = if (stored.optJSONObject("attachedImage") != null) MediaReader.Kind.IMAGE else MediaReader.Kind.VOICE
        val prepared = MediaReader.prepare(stored, saved.account, kind)
        if (MediaNative.offer(prepared.preflight, false).toULong() == 0uL) return
        readMedia(row).close()
    }

    suspend fun readFile(row: ChatRow): MessageFileReader.Result {
        return readFileInternal(row, null)
    }

    /** 同 [readFile]，额外把已写入字节比反馈给下载进度条（[MessageFileReader.read] 的 onProgress）。 */
    suspend fun readFileWithProgress(row: ChatRow, onProgress: (Float) -> Unit): MessageFileReader.Result =
        readFileInternal(row, onProgress)

    private suspend fun readFileInternal(
        row: ChatRow,
        onProgress: ((Float) -> Unit)?,
    ): MessageFileReader.Result {
        val ticket = generation
        val session = owner ?: error(tr("连接尚未就绪"))
        val thread = selectedThread ?: error(tr("会话已关闭"))
        check(foreground && state is InboxState.Connected)
        priorityCalls.incrementAndGet()
        return try {
            wire.withLock {
                check(ticket == generation && owner === session && foreground && selectedThread == thread)
                val stored = withContext(Dispatchers.IO) { store.message(thread, row.id) }
                    ?: error(tr("消息已不在本机"))
                if (privateEnvelopeName(stored) != null) error(tr("私密信封只能在私密会话页解密查看。"))
                readChecked(session, stored, onProgress, ticket, thread)
            }
        } finally {
            priorityCalls.decrementAndGet()
        }
    }

    /** 在已持有 wire 锁的前提下读取文件；前后都复验会话与前台票据。 */
    private suspend fun readChecked(
        session: RustSession,
        stored: JSONObject,
        onProgress: ((Float) -> Unit)?,
        ticket: Long,
        thread: String,
    ): MessageFileReader.Result {
        currentCoroutineContext().ensureActive()
        check(ticket == generation && owner === session && foreground && selectedThread == thread)
        val result = MessageFileReader.read(session, stored, saved.account, app.cacheDir, onProgress)
        return try {
            currentCoroutineContext().ensureActive()
            check(ticket == generation && owner === session && foreground && selectedThread == thread)
            result
        } catch (failure: Throwable) { result.close(); throw failure }
    }

    /** 消息正文里的附件名若是私密信封（`<uuid>.xmepriv`）则返回它，否则 null。 */
    private fun privateEnvelopeName(row: JSONObject): String? = row.optJSONObject("attachedFile")
        ?.optString("name")?.takeIf { it.isNotEmpty() && isPrivateFileEnvelope(it) }

    fun sendText(body: String) = submitText(body, null)

    /** 群聊 @ 提及：body 为 MentionRules.planSend 生成的带 U+2005 前缀的文字，mentions 为成员 ID 列表。 */
    fun sendTextWithMentions(body: String, mentions: List<String>, everyone: Boolean) =
        submitText(body, null, mentions, everyone)

    /**
     * 引用回复：与 [sendText] 共用同一条出站队列与回执规则（不重放、不猜回执），
     * 只在 `send_text` 请求体上多一个 `quote` 对象（`session_ffi.rs` 的 `QuoteInput`）。
     */
    fun sendQuote(body: String, quote: QuoteTarget) = submitText(body, quote)

    fun sendQuoteWithMentions(body: String, quote: QuoteTarget, mentions: List<String>, everyone: Boolean) =
        submitText(body, quote, mentions, everyone)

    /**
     * 1:1「正在输入」指示（`send_typing`，见 session_ffi.rs）：best-effort，绝不阻塞输入与发送。
     * Rust 只接受普通个人会话；回复 kind=typing_status，status 为 unsupported_thread /
     * ticket_unavailable / disconnected 时静默；失败只影响指示本身。
     */
    fun sendTyping(thread: String, active: Boolean) {
        if (disposed || !foreground || state !is InboxState.Connected) return
        scope.launch {
            try {
                featureCall(request("send_typing").put("thread_id", thread).put("active", active).put("mode", "typing"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 指示失败不应打断正常输入
            }
        }
    }

    private fun submitText(body: String, quote: QuoteTarget?, mentions: List<String> = emptyList(), everyone: Boolean = false) {
        val thread = selectedThread ?: return
        val session = owner ?: return
        if (!foreground || !canSend || sending) return
        if (quote != null && quote.threadID != thread) {
            notice = tr("引用的消息不属于当前会话。")
            return
        }
        if (body.isBlank() || body.toByteArray(Charsets.UTF_8).size > 4096 || '\u0000' in body) {
            notice = tr("文字不能为空，且 UTF-8 长度不能超过 4096 字节。")
            return
        }
        val ticket = generation
        val operationID = UUID.randomUUID().toString()
        val clientID = XmNative.textClientId(operationID.toByteArray(Charsets.UTF_8))
        if (clientID == 0L) { notice = tr("无法生成消息标识。"); return }
        val createdAt = System.currentTimeMillis() / 1000
        val command = request("send_text").put("operation", operationID).put("account", saved.account)
            .put("recipient", thread).put("confirmed_recipient", thread).put("body", body)
            .put("client_id", clientID).put("created_at", createdAt)
            .put("mentions", JSONArray(mentions)).put("mention_everyone", everyone)
        if (quote != null) command.put("quote", ChatRequests.quoteObject(quote))
        sending = true
        notice = null
        scope.launch {
            var persisted = false
            var submitted = false
            try {
                withContext(Dispatchers.IO) { store.enqueue(operationID, thread, clientID, createdAt, command) }
                persisted = true
                if (selectedThread == thread && draft == body) updateDraft("")
                publishLocal()
                wire.withLock {
                    if (ticket != generation || !foreground || owner !== session || !withContext(Dispatchers.IO) { store.canMessage(thread) }) {
                        withContext(Dispatchers.IO) { store.settle(operationID, "not_submitted") }
                        return@withLock
                    }
                    if (!withContext(Dispatchers.IO) { store.begin(operationID) }) return@withLock
                    if (ticket != generation || !foreground || owner !== session) {
                        withContext(NonCancellable + Dispatchers.IO) { store.settle(operationID, "not_submitted") }
                        return@withLock
                    }
                    submitted = true
                    // Never retry this call: a missing receipt may still mean delivery succeeded.
                    val reply = session.call(command, 30_000)
                    val kind = reply.optString("kind")
                    val phase = if (kind in setOf("accepted", "rejected", "not_submitted")) kind else "needs_review"
                    withContext(NonCancellable + Dispatchers.IO) { store.settle(operationID, phase, reply) }
                    if (phase == "needs_review" && ticket == generation) notice = tr("发送结果待确认，请勿重复发送。")
                }
            } catch (failure: Exception) {
                if (persisted) withContext(NonCancellable + Dispatchers.IO) {
                    store.settle(operationID, if (submitted) "needs_review" else "not_submitted")
                }
                if (ticket == generation) notice = if (submitted) tr("发送结果待确认，请勿重复发送。") else tr("消息尚未发送。")
                if (failure is CancellationException) throw failure
            } finally {
                sending = false
                if (ticket == generation) publishLocal()
            }
        }
    }

    // —— 多附件草稿（composer/）：与 sendText / submitMediaOperation 共用出站队列与回执规则。 ——

    /**
     * 把 [ComposerSendPlan] 逐项发送：文字先发，随后按草稿顺序发附件；
     * 任一步非 accepted 立即停止（不重试、不跳步）。返回 [ComposerBatchResult]，
     * 由 ChatScreen 把它交给 ComposerDraftState.applyBatchResult。
     */
    suspend fun sendComposerPlan(plan: ComposerSendPlan): ComposerBatchResult =
        runComposerBatch(
            plan = plan,
            canContinue = { !disposed && foreground && state is InboxState.Connected && selectedThread == plan.recipient },
            dispatch = { step -> dispatchComposerStep(plan.recipient, step) },
        )

    private suspend fun dispatchComposerStep(thread: String, step: ComposerSendStep): String? =
        when (step.kind) {
            ComposerStepKind.Text -> submitComposerText(thread, step)
            ComposerStepKind.Picture -> {
                val uri = Uri.parse(step.attachment?.uri ?: return "not_submitted")
                when (val picture = ChatOutgoingMedia.preparePicture(app.contentResolver, uri)) {
                    is MediaReady.Failed -> { notice = picture.reason; "not_submitted" }
                    is MediaReady.Picture -> submitComposerMediaStep(thread, step) { session, control ->
                        session.sendPicture(control, picture.jpeg)
                    }
                    else -> "not_submitted"
                }
            }
            ComposerStepKind.File -> {
                val uri = Uri.parse(step.attachment?.uri ?: return "not_submitted")
                when (val attachment = ChatOutgoingMedia.prepareFile(app.contentResolver, uri)) {
                    is MediaReady.Failed -> { notice = attachment.reason; "not_submitted" }
                    is MediaReady.File -> submitComposerMediaStep(thread, step) { session, control ->
                        session.sendFile(control, attachment.bytes)
                    }
                    else -> "not_submitted"
                }
            }
            ComposerStepKind.Video -> {
                val uri = Uri.parse(step.attachment?.uri ?: return "not_submitted")
                when (val video = ChatOutgoingMedia.prepareVideo(app, uri)) {
                    is MediaReady.Failed -> { notice = video.reason; "not_submitted" }
                    is MediaReady.Video -> submitComposerMediaStep(thread, step) { session, control ->
                        session.sendVideo(control, video.movie, video.poster)
                    }
                    else -> "not_submitted"
                }
            }
        }

    private suspend fun submitComposerText(thread: String, step: ComposerSendStep): String {
        val session = owner ?: return "not_submitted"
        val ticket = generation
        var persisted = false
        var submitted = false
        try {
            withContext(Dispatchers.IO) { store.enqueue(step.operationId, thread, step.clientId, step.createdAt, step.request) }
            persisted = true
            publishLocal()
            return wire.withLock {
                if (ticket != generation || !foreground || owner !== session ||
                    !withContext(Dispatchers.IO) { store.canMessage(thread) }
                ) {
                    withContext(Dispatchers.IO) { store.settle(step.operationId, "not_submitted") }
                    return@withLock "not_submitted"
                }
                if (!withContext(Dispatchers.IO) { store.begin(step.operationId) }) return@withLock "needs_review"
                if (ticket != generation || !foreground || owner !== session) {
                    withContext(NonCancellable + Dispatchers.IO) { store.settle(step.operationId, "not_submitted") }
                    return@withLock "not_submitted"
                }
                submitted = true
                val reply = session.call(step.request, 30_000)
                val kind = reply.optString("kind")
                val phase = if (kind in setOf("accepted", "rejected", "not_submitted")) kind else "needs_review"
                withContext(NonCancellable + Dispatchers.IO) { store.settle(step.operationId, phase, reply) }
                if (phase == "needs_review" && ticket == generation) notice = tr("发送结果待确认，请勿重复发送。")
                phase
            }
        } catch (failure: Exception) {
            if (persisted) withContext(NonCancellable + Dispatchers.IO) {
                store.settle(step.operationId, if (submitted) "needs_review" else "not_submitted")
            }
            if (failure is CancellationException) throw failure
            notice = if (submitted) tr("发送结果待确认，请勿重复发送。") else tr("消息尚未发送。")
            return if (submitted) "needs_review" else "not_submitted"
        }
    }

    private suspend fun submitComposerMediaStep(
        thread: String,
        step: ComposerSendStep,
        submit: suspend (RustSession, ByteArray) -> ByteArray?,
    ): String {
        val controlBytes = step.request.toString().toByteArray(Charsets.UTF_8)
        if (controlBytes.size > MediaSendRequests.MAX_CONTROL_BYTES) {
            notice = tr("消息头过长，无法发送。")
            return "not_submitted"
        }
        val payload = JSONObject(step.request.toString()).put("body", step.body)
        var persisted = false
        var submitted = false
        try {
            withContext(Dispatchers.IO) { store.enqueue(step.operationId, thread, step.clientId, step.createdAt, payload) }
            persisted = true
            publishLocal()
            val outcome = withNativeLease { session, leaseTicket ->
                if (leaseTicket != generation || !foreground || owner !== session ||
                    !withContext(Dispatchers.IO) { store.canMessage(thread) }
                ) {
                    withContext(Dispatchers.IO) { store.settle(step.operationId, "not_submitted") }
                    return@withNativeLease MediaSendOutcome.NOT_SUBMITTED
                }
                if (!withContext(Dispatchers.IO) { store.begin(step.operationId) }) {
                    return@withNativeLease MediaSendOutcome.SKIPPED
                }
                submitted = true
                val reply = submit(session, controlBytes)
                val phase = MediaSendRequests.receiptPhase(reply)
                val receipt = MediaSendRequests.receiptJson(reply)
                withContext(NonCancellable + Dispatchers.IO) { store.settle(step.operationId, phase, receipt) }
                MediaSendOutcome.forPhase(phase)
            }
            if (outcome == null) {
                withContext(NonCancellable + Dispatchers.IO) { store.settle(step.operationId, "not_submitted") }
                notice = tr("消息尚未发送。")
                return "not_submitted"
            }
            return when (outcome) {
                MediaSendOutcome.ACCEPTED -> "accepted"
                MediaSendOutcome.REJECTED -> "rejected"
                MediaSendOutcome.NEEDS_REVIEW -> { notice = tr("发送结果待确认，请勿重复发送。"); "needs_review" }
                MediaSendOutcome.SKIPPED -> "needs_review"
                else -> { notice = tr("消息尚未发送。"); "not_submitted" }
            }
        } catch (failure: Exception) {
            if (persisted) withContext(NonCancellable + Dispatchers.IO) {
                store.settle(step.operationId, if (submitted) "needs_review" else "not_submitted")
            }
            if (failure is CancellationException) throw failure
            notice = if (submitted) tr("发送结果待确认，请勿重复发送。") else tr("消息尚未发送。")
            return if (submitted) "needs_review" else "not_submitted"
        }
    }

    // —— 出站媒体：与 submitText 同一条出站队列、同一套回执规则（不重放、不猜回执）。
    // 差别只在载荷：控制 JSON + 二进制经 RustSession 的 send* 包装提交；
    // 媒体字节绝不落 SQLite，outbox 气泡只存 body 元数据（"[图片]" 等）。

    /** 单张图片（无分组字段）。 */
    fun sendPicture(uri: Uri) = sendPictureGroup(listOf(uri))

    /**
     * 多图：N≥2 时整组共享 image_group_id/count，逐张顺序提交；
     * 任一张非 accepted（拒绝/不确定/失败）即停——继续发会制造半组，重发会制造重复。
     */
    fun sendPictureGroup(uris: List<Uri>) {
        val thread = selectedThread ?: return
        if (uris.isEmpty() || disposed || !foreground || !canSend || mediaSending) return
        val ticket = generation
        scope.launch {
            mediaSending = true
            notice = null
            try {
                // 先把整组在本地准备好：任何一张不可读/压不动就整组不发。
                val prepared = ArrayList<ByteArray>(uris.size)
                for (uri in uris) {
                    val picture = ChatOutgoingMedia.preparePicture(app.contentResolver, uri)
                    if (picture is MediaReady.Failed) {
                        if (ticket == generation) notice = picture.reason
                        return@launch
                    }
                    if (picture !is MediaReady.Picture) return@launch
                    prepared += picture.jpeg
                }
                val groupID = if (prepared.size >= 2) UUID.randomUUID().toString() else null
                val total = prepared.size
                for (jpeg in prepared) {
                    val outcome = submitPictureItem(thread, jpeg, groupID, total)
                    if (outcome != MediaSendOutcome.ACCEPTED) break
                }
            } finally {
                mediaSending = false
                if (ticket == generation) publishLocal()
            }
        }
    }

    private suspend fun submitPictureItem(
        thread: String,
        jpeg: ByteArray,
        groupID: String?,
        total: Int,
    ): MediaSendOutcome {
        when (val reason = MediaSendRequests.pictureBytesReason(jpeg)) {
            null -> Unit
            else -> {
                notice = reason
                return MediaSendOutcome.INVALID
            }
        }
        return submitMediaOperation(
            thread = thread,
            body = tr("[图片]"),
            build = { operation, clientId, createdAt ->
                MediaSendRequests.pictureControl(
                    operation, saved.account, thread, clientId, createdAt,
                    groupID,
                    if (groupID != null) total else null,
                )
            },
            submit = { session, control -> session.sendPicture(control, jpeg) },
        )
    }

    fun sendVideo(uri: Uri) {
        val thread = selectedThread ?: return
        if (disposed || !foreground || !canSend || mediaSending) return
        val ticket = generation
        scope.launch {
            mediaSending = true
            notice = null
            try {
                when (val video = ChatOutgoingMedia.prepareVideo(app, uri)) {
                    is MediaReady.Failed -> if (ticket == generation) notice = video.reason
                    is MediaReady.Video -> submitMediaOperation(
                        thread = thread,
                        body = tr("[视频]"),
                        build = { operation, clientId, createdAt ->
                            MediaSendRequests.videoControl(
                                operation, saved.account, thread, clientId, createdAt, video.seconds)
                        },
                        submit = { session, control -> session.sendVideo(control, video.movie, video.poster) },
                    )
                    else -> Unit
                }
            } finally {
                mediaSending = false
                if (ticket == generation) publishLocal()
            }
        }
    }

    fun sendFile(uri: Uri) {
        val thread = selectedThread ?: return
        if (disposed || !foreground || !canSend || mediaSending) return
        val ticket = generation
        scope.launch {
            mediaSending = true
            notice = null
            try {
                when (val attachment = ChatOutgoingMedia.prepareFile(app.contentResolver, uri)) {
                    is MediaReady.Failed -> if (ticket == generation) notice = attachment.reason
                    is MediaReady.File -> submitMediaOperation(
                        thread = thread,
                        body = tr("[文件] ") + attachment.name,
                        build = { operation, clientId, createdAt ->
                            MediaSendRequests.fileControl(
                                operation, saved.account, thread, clientId, createdAt, attachment.name)
                        },
                        submit = { session, control -> session.sendFile(control, attachment.bytes) },
                    )
                    else -> Unit
                }
            } finally {
                mediaSending = false
                if (ticket == generation) publishLocal()
            }
        }
    }

    fun sendVoice(pcm: ByteArray) {
        val thread = selectedThread ?: return
        if (disposed || !foreground || !canSend || mediaSending) return
        when (val reason = MediaSendRequests.voiceBytesReason(pcm)) {
            null -> Unit
            else -> {
                notice = reason
                return
            }
        }
        // 32000 字节/秒（16 kHz × s16le）；不足 1 秒按 1 秒展示。
        val seconds = ((pcm.size + 31_999) / 32_000).coerceIn(1, MediaSendRequests.MAX_VOICE_MS / 1000)
        val ticket = generation
        scope.launch {
            mediaSending = true
            notice = null
            try {
                submitMediaOperation(
                    thread = thread,
                    body = tr("[语音] ") + seconds + "″",
                    build = { operation, clientId, createdAt ->
                        MediaSendRequests.voiceControl(operation, saved.account, thread, clientId, createdAt)
                    },
                    submit = { session, control -> session.sendVoice(control, pcm) },
                )
            } finally {
                mediaSending = false
                if (ticket == generation) publishLocal()
            }
        }
    }

    /**
     * 媒体出站公共流水：enqueue（只存元数据）→ publishLocal → [withNativeLease] 拿前台会话
     * → canMessage/begin → RustSession send* → settle。绝不重试；不确定一律 needs_review。
     * 与 [submitText] 的区别只有：提交通道是 RustSession 包装而非 session.call，且载荷是二进制。
     */
    private suspend fun submitMediaOperation(
        thread: String,
        body: String,
        build: (String, Long, Long) -> MediaSendControl,
        submit: suspend (RustSession, ByteArray) -> ByteArray?,
    ): MediaSendOutcome {
        val ticket = generation
        val operationID = UUID.randomUUID().toString()
        val clientID = XmNative.textClientId(operationID.toByteArray(Charsets.UTF_8))
        if (clientID == 0L) {
            notice = tr("无法生成消息标识。")
            return MediaSendOutcome.INVALID
        }
        val createdAt = System.currentTimeMillis() / 1000
        val control = build(operationID, clientID, createdAt)
        if (control !is MediaSendControl.Ok) {
            notice = (control as MediaSendControl.Invalid).reason
            return MediaSendOutcome.INVALID
        }
        val controlBytes = control.json.toString().toByteArray(Charsets.UTF_8)
        if (controlBytes.size > MediaSendRequests.MAX_CONTROL_BYTES) {
            notice = tr("消息头过长，无法发送。")
            return MediaSendOutcome.INVALID
        }
        val payload = JSONObject(control.json.toString()).put("body", body)
        var persisted = false
        var submitted = false
        try {
            withContext(Dispatchers.IO) { store.enqueue(operationID, thread, clientID, createdAt, payload) }
            persisted = true
            publishLocal()
            val outcome = withNativeLease { session, leaseTicket ->
                if (leaseTicket != generation || !foreground || owner !== session ||
                    !withContext(Dispatchers.IO) { store.canMessage(thread) }
                ) {
                    withContext(Dispatchers.IO) { store.settle(operationID, "not_submitted") }
                    return@withNativeLease MediaSendOutcome.NOT_SUBMITTED
                }
                if (!withContext(Dispatchers.IO) { store.begin(operationID) }) {
                    return@withNativeLease MediaSendOutcome.SKIPPED
                }
                submitted = true
                // Never retry this call: a missing receipt may still mean delivery succeeded.
                val reply = submit(session, controlBytes)
                val phase = MediaSendRequests.receiptPhase(reply)
                val receipt = MediaSendRequests.receiptJson(reply)
                withContext(NonCancellable + Dispatchers.IO) { store.settle(operationID, phase, receipt) }
                MediaSendOutcome.forPhase(phase)
            }
            if (outcome == null) {
                // 无前台连接：已入队条目落为未提交，不盲目补发。
                withContext(NonCancellable + Dispatchers.IO) { store.settle(operationID, "not_submitted") }
                notice = tr("消息尚未发送。")
                return MediaSendOutcome.NOT_SUBMITTED
            }
            when (outcome) {
                MediaSendOutcome.NEEDS_REVIEW -> notice = tr("发送结果待确认，请勿重复发送。")
                MediaSendOutcome.NOT_SUBMITTED -> notice = tr("消息尚未发送。")
                else -> Unit
            }
            return outcome
        } catch (failure: Exception) {
            if (persisted) withContext(NonCancellable + Dispatchers.IO) {
                store.settle(operationID, if (submitted) "needs_review" else "not_submitted")
            }
            notice = if (submitted) tr("发送结果待确认，请勿重复发送。") else tr("消息尚未发送。")
            if (failure is CancellationException) throw failure
            return if (submitted) MediaSendOutcome.NEEDS_REVIEW else MediaSendOutcome.NOT_SUBMITTED
        }
    }

    private suspend fun publishLocal() {
        val thread = selectedThread
        val revision = ++messagesRevision
        val selection = selectionRevision
        val boundary = olderBoundary
        val more = hasOlder
        var kinds: Map<String, String> = emptyMap()
        val local = withContext(Dispatchers.IO) {
            var windowFull = false
            var oldest: MessageStore.MessagePosition? = null
            var resolvedSenderNames: Map<String, String> = emptyMap()
            val storedDrafts = store.allDrafts()
            val summaries: List<Conversation>
            val rows: List<ChatRow>
            ContactDirectoryStore(app, saved.account).use { directory ->
                // 公众号 / 服务号只能靠已缓存联系人资料里的 businessKind 推导，不新增网络请求。
                kinds = directory.snapshot().rows.mapNotNull { row ->
                    row.profile?.optString("businessKind")?.takeIf { it.isNotEmpty() }?.let { row.id to it }
                }.toMap()
                summaries = store.conversations().map {
                    val latest = it.latest
                    val outgoing = latest.optBoolean("outgoing")
                    val hasMention = if (it.unreadCount > 0 && !outgoing) {
                        val mentions = latest.optJSONArray("mentionIDs")
                        if (mentions != null) {
                            (0 until mentions.length()).any { idx ->
                                val target = mentions.optString(idx)
                                target == saved.account || target == "@all" || target == "notify@all"
                            }
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                    val senderId = if (!outgoing && !latest.isNull("groupSenderID")) {
                        latest.optString("groupSenderID").takeIf { s -> s.isNotBlank() }
                    } else {
                        null
                    }
                    val senderName = senderId?.let { id -> runCatching { directory.name(id) }.getOrNull() ?: id }
                    Conversation(
                        id = it.threadID,
                        preview = latest.optString("body").replace('\n', ' ').take(80),
                        timestamp = latest.optLong("timestamp"),
                        outgoing = outgoing,
                        title = runCatching { directory.name(it.threadID) }.getOrNull() ?: it.threadID,
                        unreadCount = it.unreadCount,
                        hasMention = hasMention,
                        latestSenderName = senderName,
                    )
                }
                rows = if (thread == null) emptyList() else {
                    val page = store.messages(thread)
                    val stored = if (boundary == null) page.rows else store.messagesThrough(thread, boundary, MESSAGE_WINDOW_LIMIT)
                    oldest = stored.lastOrNull()?.let { MessageStore.MessagePosition(it.optLong("timestamp"), it.getString("id")) }
                    resolvedSenderNames = stored.mapNotNull { row ->
                        if (row.isNull("groupSenderID")) null
                        else row.optString("groupSenderID").takeIf { s -> s.isNotBlank() }
                    }.distinct().associateWith { senderId ->
                        runCatching { directory.name(senderId) }.getOrNull() ?: senderId
                    }
                    val outbox = store.outbox(thread)
                    val acceptedByServerId = outbox.mapNotNull { entry ->
                        val serverID = entry.receipt?.optString("serverID")?.takeIf { it.isNotEmpty() }
                        if (entry.phase == "accepted" && serverID != null) serverID to entry else null
                    }.toMap()
                    val history = stored.map { row ->
                        val matched = acceptedByServerId[row.getString("id")]
                        if (matched != null && row.optBoolean("outgoing") && !row.has("operation")) {
                            val enriched = JSONObject(row.toString())
                                .put("operation", matched.operationID)
                                .put("client_id", matched.clientID)
                            chatRow(enriched)
                        } else {
                            chatRow(row)
                        }
                    }
                    val ids = history.map { it.id }.toSet()
                    val pending = outbox.filter { it.receipt?.optString("serverID") !in ids }.map { entry ->
                        val serverID = entry.receipt?.optString("serverID")?.takeIf { it.isNotEmpty() }
                        val payload = if (entry.phase == "accepted" && serverID != null && !entry.payload.has("serverMessageID")) {
                            JSONObject(entry.payload.toString()).put("serverMessageID", serverID)
                        } else {
                            entry.payload
                        }
                        ChatRow("outbox:${entry.operationID}", entry.payload.optString("body"), true, entry.createdAt, entry.phase, payload.toString())
                    }
                    val combined = (history + pending).sortedWith(compareBy<ChatRow> { it.timestamp }.thenBy { it.id })
                    windowFull = combined.size >= MESSAGE_WINDOW_LIMIT
                    combined.takeLast(MESSAGE_WINDOW_LIMIT)
                }
            }
            val page = thread?.let { store.messages(it) }
            LocalSnapshot(
                threads = summaries,
                rows = rows,
                allowed = thread != null && store.canMessage(thread),
                oldest = oldest,
                more = !windowFull && (if (boundary == null) page?.hasOlder == true else more),
                windowFull = windowFull,
                kinds = kinds,
                drafts = storedDrafts,
                senderNames = resolvedSenderNames,
            )
        }
        if (revision == messagesRevision && selection == selectionRevision && selectedThread == thread) {
            threads = local.threads
            messages = local.rows
            senderNames = local.senderNames
            val mergedDrafts = local.drafts.toMutableMap()
            draftCache.forEach { (k, v) ->
                if (v.isNotBlank()) mergedDrafts[k] = v else mergedDrafts.remove(k)
            }
            draftPreviews = mergedDrafts
            olderBoundary = local.oldest
            hasOlder = local.more
            if (local.windowFull) notice = HISTORY_WINDOW_NOTICE
            canSend = local.allowed && foreground && owner != null && state is InboxState.Connected
            privateMode = thread != null && PrivateVault.isEnabled(app, saved.account, thread)
            val connected = state as? InboxState.Connected
            if (connected != null) state = connected.copy(threads = local.threads)
            businessKinds = local.kinds
            republishVisible()
            // 打开会话 / 前台收到新消息都走这里：本地清零未读 + 尽力发已读回执 + 有界预取。
            if (thread != null && foreground) {
                acknowledgeRead(thread, local.rows)
                startPrefetch(thread, local.rows)
            }
        }
    }

    private data class LocalSnapshot(
        val threads: List<Conversation>,
        val rows: List<ChatRow>,
        val allowed: Boolean,
        val oldest: MessageStore.MessagePosition?,
        val more: Boolean,
        val windowFull: Boolean,
        val kinds: Map<String, String>,
        val drafts: Map<String, String>,
        val senderNames: Map<String, String>,
    )

    fun pause() {
        retire()
        if (state is InboxState.Connected || state is InboxState.Restoring) state = InboxState.Paused(saved.account)
    }
    fun dispose() {
        if (disposed) return
        disposed = true
        ReceiveService.stop(app)
        retire()
        scope.cancel()
        draftWrites.close()
    }
    /** 收集本轮接收里可提醒的入站行；判过一次的键不再提醒（与 iOS 的 known 集合一致）。 */
    private fun collectAlertCandidates(page: JSONObject) {
        val rows = page.optJSONArray("messages") ?: return
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val entry = MessageAlerts.candidate(row) ?: continue
            if (entry.key in alertedKeys) continue
            alertCandidates.add(entry)
        }
    }

    /**
     * 追平后判定一次（对应 iOS newestForegroundChatAlert）：界面可见时由应用内提示负责，
     * 这里只在后台收信时发系统通知；被跳过的键不再重试，避免迟到的提醒。
     */
    private suspend fun deliverAlerts() {
        val candidates = ArrayList(alertCandidates)
        alertCandidates.clear()
        if (candidates.isEmpty()) return
        candidates.forEach { alertedKeys.add(it.key) }
        while (alertedKeys.size > 512) alertedKeys.remove(alertedKeys.first())
        if (appVisible || !MessageNotifier.allowed(app) || !AppPreferences(app).backgroundReceive(saved.account)) return
        // 已读水位与会话可达性都是本机数据库读取，放到 IO 线程后再判定。
        val (unread, unreachable) = withContext(Dispatchers.IO) {
            val unread = HashSet<AlertKey>()
            val unreachable = HashSet<AlertKey>()
            for (entry in candidates) {
                if (entry.timestampMillis > store.readCutoff(entry.key.threadID) * 1000L) unread.add(entry.key)
                if (entry.key.threadID == saved.account || !store.canMessage(entry.key.threadID)) unreachable.add(entry.key)
            }
            unread to unreachable
        }
        val decision = MessageAlerts.decide(candidates, alertStartMillis, System.currentTimeMillis(), unread) { key ->
            when {
                preferenceEntries[key.threadID]?.muted == true -> AlertSkip.MUTED
                selectedThread == key.threadID -> AlertSkip.READING
                key in unreachable -> AlertSkip.UNAVAILABLE
                else -> null
            }
        }
        val key = (decision as? AlertDecision.Show)?.key ?: return
        val (title, body) = MessageAlerts.messageText(
            threads.firstOrNull { it.id == key.threadID }?.title, key.threadID, appName(),
        )
        MessageNotifier.notifyMessage(app, key.threadID, title, body)
    }

    private fun appName(): String = app.applicationInfo.loadLabel(app.packageManager).toString()

    /** 后台期间每分钟同步一次朋友圈互动；新到的互动由 [deliverMomentsNotice] 提醒。 */
    private fun syncMomentsInBackground() {
        val now = System.currentTimeMillis()
        if (appVisible || now - lastMomentsSyncMillis < 60_000L) return
        lastMomentsSyncMillis = now
        interactionsRef?.sync()
    }

    private fun deliverMomentsNotice(items: List<MomentsInteractionsModel.Interaction>) {
        if (items.isEmpty() || appVisible || !MessageNotifier.allowed(app) ||
            !AppPreferences(app).backgroundReceive(saved.account)
        ) {
            return
        }
        val first = items.first()
        val author = threads.firstOrNull { it.id == first.fromUsername }?.title?.takeIf { it != first.fromUsername }
            ?: first.fromNickname.ifBlank { first.fromUsername }
        val summary = interactionSummary(first)
        val title: String
        val body: String
        if (items.size == 1) {
            title = author
            body = if (first.kind == 2 && first.content.isNotEmpty()) summary + first.content else summary
        } else {
            title = tr("朋友圈新互动")
            body = author + tr(" 等 ") + items.size + tr(" 条新互动消息")
        }
        MessageNotifier.notifyMoments(app, title, body)
    }

    private fun retire() {
        generation++
        nativeGeneration = 0L
        // 通话依赖前台租约与音频端口：租约一失效就不再继续（不发网络请求）。
        callControllerRef?.cancel()
        canSend = false
        refreshing = false
        refreshRequested = false
        preferencesLoaded = false
        preferenceLoad?.cancel(); preferenceLoad = null
        directoryLoad?.cancel(); directoryLoad = null
        prefetchJob?.cancel(); prefetchJob = null
        operation?.cancel(); operation = null
        val previous = owner; owner = null
        if (previous != null) scope.launch(NonCancellable + Dispatchers.IO) { previous.close() }
    }
    private class InboxFailure(val detail: String, val retryable: Boolean) : Exception(detail)
    private fun request(action: String) = JSONObject().put("action", action)
    private suspend fun checked(session: RustSession, input: JSONObject, milliseconds: Long): JSONObject {
        val reply = session.call(input, milliseconds)
        if (reply.optString("kind") != "error") return reply
        val code = reply.optString("error")
        throw when (code) {
            "approval_required", "saved_device_approval_required" -> InboxFailure(tr("微信要求重新确认此设备。"), false)
            "vault_missing", "vault_invalid", "saved_device_trust_rejected", "account_mismatch" -> InboxFailure(tr("本机授权不可用（{0}）。", code), false)
            "vault_unavailable" -> InboxFailure(tr("请解锁设备后重试访问安全存储。"), true)
            else -> InboxFailure(tr("连接暂时不可用（{0}）。", code), true)
        }
    }
    private fun failureText(failure: Exception) = when (failure) {
        is RustSession.TimedOut -> tr("连接超时，请稍后重试。")
        is InboxFailure -> failure.detail
        else -> tr("连接或本机消息存储暂时不可用，请重试。")
    }
}

private const val MESSAGE_WINDOW_LIMIT = 1000
private val HISTORY_WINDOW_NOTICE: String get() = tr("当前最多显示最近 1000 条消息；更早记录请使用本机搜索查找。")
private const val SYNC_INTERVAL_MS = 3_000L
private const val BACKGROUND_SYNC_INTERVAL_MS = 15_000L
private const val PREFERENCE_LOAD_LIMIT = 60
private const val PREFERENCE_LOAD_INTERVAL_MS = 150L
private const val PREFETCH_SEEN_LIMIT = 512
/**
 * 读取媒体时要选哪种 [MediaReader.Kind]：与查看器 [MediaViewerItems.itemOf] 同一套判定，
 * 视频必须真的可播放（有 protectedPacket 与正字节数的 copies）。
 */
private fun mediaKindOf(stored: JSONObject): MediaReader.Kind {
    val video = stored.optJSONObject("attachedVideo")
    return when {
        stored.optJSONObject("attachedImage") != null -> MediaReader.Kind.IMAGE
        stored.optJSONObject("attachedVoice") != null -> MediaReader.Kind.VOICE
        video != null && MediaViewerItems.playableVideo(video) -> MediaReader.Kind.VIDEO
        else -> error(tr("消息不含可预览的媒体"))
    }
}
/**
 * 自动下载预取暂不启用：安卓侧目前没有账号隔离的媒体磁盘缓存，[prefetchOne] 下载完的字节会
 * 立刻被 close() 释放（图片在内存 Bitmap 上，文件直接删除），预取只有流量成本、没有收益。
 * 等缓存层落地（读路径改为「先查缓存、命中就免下载」）再打开这个开关与设置页选项。
 */
private const val PREFETCH_ENABLED = false
private const val TAG = "InboxController"

/** Rust `valid_name_peers` 现为 1..=2（与 iOS `WorkspaceDirectory.swift` 两两一批一致）。 */
internal const val DIRECTORY_NAME_BATCH_MAX = 2
/** 每轮最多 50 批（两两一批，即最多 100 个会话）；超出部分留给下一轮。 */
internal const val DIRECTORY_NAME_BATCH_LIMIT = 50

/**
 * 批量会话元数据的分批驱动（纯逻辑，便于单测）。
 *
 * - 只发合法会话 id（[isThreadPreferenceTarget]）：内置号、`gh_` 商业号、畸形 id 直接跳过；
 * - 每批 [batchSize] 个（上限 [DIRECTORY_NAME_BATCH_MAX]），最多 [batchLimit] 批；
 * - 任何一批调用失败或回执缺 `directoryNames` 就停止本轮（返回已应用批次数），不重试；
 * - 一批成功但部分 peer 不在回执里时，像 iOS 一样对这些 peer 各补查一次，失败不再重试。
 *
 * @return 成功应用的批次数。
 */
internal suspend fun loadDirectoryBatches(
    threads: List<String>,
    own: String,
    call: suspend (List<String>) -> JSONObject,
    merge: suspend (List<JSONObject>) -> Unit,
    batchSize: Int = DIRECTORY_NAME_BATCH_MAX,
    batchLimit: Int = DIRECTORY_NAME_BATCH_LIMIT,
): Int {
    require(batchSize in 1..DIRECTORY_NAME_BATCH_MAX) { tr("directory_names 每批最多 {0} 个 peer", DIRECTORY_NAME_BATCH_MAX) }
    require(batchLimit >= 0)
    val targets = threads.filter { isThreadPreferenceTarget(it, own) }.distinct()
    var applied = 0
    for (batch in targets.chunked(batchSize).take(batchLimit)) {
        val profiles = readDirectoryNames(call, batch) ?: break
        merge(profiles)
        applied++
        val returned = profiles.mapNotNull { it.optString("id").takeIf { id -> id.isNotEmpty() } }.toSet()
        for (peer in batch.filter { it !in returned }) {
            val extra = readDirectoryNames(call, listOf(peer)) ?: continue
            merge(extra)
        }
    }
    return applied
}

private suspend fun readDirectoryNames(
    call: suspend (List<String>) -> JSONObject,
    peers: List<String>,
): List<JSONObject>? = try {
    val reply = call(peers)
    val names = reply.optJSONArray("directoryNames") ?: return null
    (0 until names.length()).mapNotNull { names.optJSONObject(it) }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

/**
 * 把批量读到的 pinned / muted 合并进偏好表（纯逻辑，便于单测）。
 *
 * - 在途 `pending` 的行整条不动（那次尝试持有这一行，回执到达后由 settle 落定）；
 * - 已有的 `version` / `canPin` / `canMute` / `groupFolded` 一律保留：批量值只是展示值；
 * - 回执里缺失的布尔（Rust `contact_view` 只在有值时写 pinned / muted）保持原值，不猜。
 *
 * @return 实际更新的行数。
 */
internal fun mergeDirectoryPreferences(
    entries: MutableMap<String, ThreadPreferenceEntry>,
    profiles: List<JSONObject>,
    own: String,
): Int {
    var updated = 0
    for (profile in profiles) {
        val thread = profile.optString("id")
        if (thread.isEmpty() || !isThreadPreferenceTarget(thread, own)) continue
        val pinned = profile.opt("pinned") as? Boolean
        val muted = profile.opt("muted") as? Boolean
        if (pinned == null && muted == null) continue
        val current = entries[thread] ?: ThreadPreferenceEntry()
        if (current.pending != null) continue
        entries[thread] = current.copy(
            pinned = pinned ?: current.pinned,
            muted = muted ?: current.muted,
        )
        updated++
    }
    return updated
}

/** 已读边界：会话 + 服务端消息编号 + 边界时间（u32 秒，与 `read_sync::Boundary` 一致）。 */
internal data class ReadReceiptBoundary(val thread: String, val serverId: String, val throughTime: Long)

/** 边界消息的服务端编号：与 `recallTokens` 同一组候选键，必须是规范十进制 u64。 */
internal fun readReceiptServerID(row: ChatRow, payload: JSONObject): String? =
    listOf(payload.optString("serverMessageID"), payload.optString("serverMessageId"), row.id)
        .firstOrNull { isCanonicalServerID(it) }

/**
 * 取该会话最新一条「未撤回 + 对方发出 + 服务端编号规范 + 时间戳落在 u32 秒内」的消息作为已读边界。
 * 入参与 [InboxController.publishLocal] 一致：按时间升序，因此倒序取第一条命中。
 */
internal fun selectReadBoundary(thread: String, rows: List<ChatRow>): ReadReceiptBoundary? {
    for (row in rows.asReversed()) {
        if (row.outgoing || row.timestamp !in 1L..0xffff_ffffL) continue
        val payload = runCatching { JSONObject(row.payload) }.getOrNull() ?: continue
        if (payload.optBoolean("recalled", false)) continue
        val serverId = readReceiptServerID(row, payload) ?: continue
        return ReadReceiptBoundary(thread, serverId, row.timestamp)
    }
    return null
}

/** `read_sync::Intent`：`boundary` 内是 camelCase，外层是 snake_case，且 `deny_unknown_fields`。 */
internal fun readReceiptIntent(account: String, boundary: ReadReceiptBoundary, operation: String): JSONObject =
    JSONObject()
        .put("account", account)
        .put("confirmed_thread", boundary.thread)
        .put("operation", operation)
        .put("boundary", JSONObject()
            .put("thread", boundary.thread)
            .put("serverId", boundary.serverId)
            .put("throughTime", boundary.throughTime))

/** 按 (thread, serverId) 去重：同一边界不重复发送已读回执。 */
internal class ReadReceiptLedger {
    private val sent = mutableSetOf<Pair<String, String>>()
    fun claim(boundary: ReadReceiptBoundary): Boolean = sent.add(boundary.thread to boundary.serverId)
}

/**
 * Actions whose Rust `Request` variant declares an `account` field; every other variant rejects it
 * (`deny_unknown_fields`). Generated from the 114 variants of `enum Request` in
 * rust/crates/protocol-bridge/src/session_ffi.rs, using the `serde(rename)` name where present
 * (`SyncOpenImContacts` → `sync_openim_contacts`, `SubmitFriend` → `send_friend_request`).
 * Regenerate whenever a variant gains or loses `account`/`generation`;
 * android/scripts/check_feature_action_bindings.py verifies these two sets against the enum.
 */
private val ACTIONS_WITH_ACCOUNT = setOf(
    "accept_discovered", "answer_call", "cloud_favorite_catalog", "cloud_favorite_detail",
    "cloud_favorite_tag_index", "cloud_favorite_write", "cloud_favorites_page", "create_conference",
    "decline_call", "dial_voice_call", "directory_tools", "invite_conference_members", "join_conference",
    "logout", "moment_notices_read", "red_packet", "renew_rejected", "send_mini_program_card",
    "send_music_card", "send_share", "send_text",
)

/** Actions whose Rust `Request` variant has no `generation` field; injecting one is rejected. */
private val ACTIONS_WITHOUT_GENERATION = setOf(
    "accept_discovered", "accept_incoming_friend", "begin", "begin_saved_device", "contact",
    "create_chatroom", "discover_friend", "edit_group", "edit_thread_preference", "finish",
    "forget", "forwarded", "image", "logout", "notify_conversation_read", "open_contact_privacy",
    "open_contact_removal", "open_group_management", "open_remark", "open_thread_preferences",
    "poll", "recall", "reject_incoming_friend", "remember", "renew_rejected",
    "reply_incoming_friend", "resume", "resume_completed_file", "saved_status", "send_friend_request",
    "send_music_card", "send_share", "send_text", "submit_contact_privacy", "submit_contact_removal",
    "submit_remark", "sync",
)

/**
 * Copy [input] and bind it to this session, adding only the keys the target Rust variant declares.
 *
 * A variant that does not declare a key rejects the whole request (`deny_unknown_fields`), so
 * injecting `account`/`generation` unconditionally broke every directory, contact and moments call.
 * The caller's `account` is never trusted: when the variant takes one it is replaced by [account].
 */
internal fun bindFeatureRequest(input: JSONObject, account: String, lease: Long): JSONObject {
    val action = input.optString("action")
    val bound = JSONObject(input.toString())
    if (action !in ACTIONS_WITHOUT_GENERATION) bound.put("generation", lease)
    if (action in ACTIONS_WITH_ACCOUNT) bound.put("account", account)
    return bound
}
