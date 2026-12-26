package dev.agentwechat.litetalk.workspace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.chat.ChatRequests
import dev.agentwechat.litetalk.chat.QuoteTarget
import dev.agentwechat.litetalk.chat.hasFileAttachment
import dev.agentwechat.litetalk.chat.hasPreviewAttachment
import dev.agentwechat.litetalk.chat.isCanonicalServerID
import dev.agentwechat.litetalk.chat.MediaViewerItems
import dev.agentwechat.litetalk.login.installationID
import dev.agentwechat.litetalk.native.CallNative
import dev.agentwechat.litetalk.native.RustSession
import dev.agentwechat.litetalk.native.XmNative
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.native.MediaNative
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.storage.AccountMediaCache
import dev.agentwechat.litetalk.storage.MessageStore
import dev.agentwechat.litetalk.storage.DeferredCommandCodec
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.contacts.IncomingFriendItem
import dev.agentwechat.litetalk.moments.MomentsMediaReceipt
import dev.agentwechat.litetalk.notifications.NotificationCenter
import dev.agentwechat.litetalk.settings.AppPreferences
import dev.agentwechat.litetalk.settings.AutoDownloadPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.chat.ChatMediaPreparer
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal sealed interface AvatarWireOutcome {
    class Pixels(val bytes: ByteArray) : AvatarWireOutcome
    data object Unavailable : AvatarWireOutcome
    data object Transient : AvatarWireOutcome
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
    private val mediaCache = AccountMediaCache(app, saved.account)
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
    var canSend by mutableStateOf(false)
        private set
    var notice: String? by mutableStateOf(null)
        private set
    /** 各会话未发送草稿快照（供会话列表展示 `[草稿]` 前缀）。 */
    var draftPreviews: Map<String, String> by mutableStateOf(emptyMap())
        private set
    /** 当前会话内群成员发送者 ID → 缓存显示名称映射（无网络请求）。 */
    var senderNames: Map<String, String> by mutableStateOf(emptyMap())
        private set
    /** 待处理的入站好友申请（从 SQLite `friend_requests` 投影）。 */
    var incomingFriends: List<IncomingFriendItem> by mutableStateOf(emptyList())
        private set
    /** 对方正在输入中的会话 ID -> 到期时间戳（ms，默认 10s TTL）。 */
    var remoteTypingUntil: Map<String, Long> by mutableStateOf(emptyMap())
        private set
    /** 同步页发现 `callEvents` 时的回调（由 WorkspaceShell 绑定到 CallController）。 */
    var onCallEvents: ((JSONArray) -> Unit)? = null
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
    private var hiddenThreads: Set<String> = emptySet()
    private var manualUnreadThreads: Set<String> = emptySet()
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
        hiddenThreads = workspacePreferences.readHiddenThreads()
        manualUnreadThreads = workspacePreferences.readManualUnread()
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
                    if (!disposed) notice = "草稿暂未保存到本机，请保留当前输入；后续编辑时会重试。"
                }
            }
        }
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (!value) pause() else restore()
    }

    fun restore() {
        val keepList = keepListOnFailure
        keepListOnFailure = false
        if (!foreground) return
        if (owner != null && state is InboxState.Connected) return
        if (operation?.isActive == true) return
        retire()
        val ticket = generation
        state = InboxState.Restoring(saved.account)
        operation = scope.launch {
            var session: RustSession? = null
            var wakeGeneration = 0L
            var wakeListener: PushWakeListener? = null
            try {
                publishLocal()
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
                // 启动前台长连推送通道（失败时静默降级为短连接 foreground_sync / sync 轮询）。
                var pushStarted = runCatching {
                    val pushReply = wire.withLock {
                        session.call(
                            request("start_push")
                                .put("generation", nativeGeneration)
                                .put("cursor", cursor),
                            15_000,
                        )
                    }
                    pushReply.optString("kind") != "error"
                }.getOrDefault(false)
                if (pushStarted) {
                    val listener = PushWakeListener()
                    if (runCatching { session.setPushWake(nativeGeneration, listener) }.getOrDefault(false)) {
                        wakeListener = listener
                        wakeGeneration = nativeGeneration
                    } else {
                        listener.close()
                    }
                }
                var useForegroundSync = true
                var lastHeartbeatAt = System.currentTimeMillis()
                var transport: String? = null
                var deferredReprojectAttempted = false
                while (isActive && foreground && generation == ticket) {
                    var more = true
                    var pages = 0
                    while (more && pages++ < 50) {
                        var syncedIncoming: JSONArray? = null
                        var syncedCallEvents: JSONArray? = null
                        var hadPriorCursor = false
                        wire.withLock {
                            val before = withContext(Dispatchers.IO) { store.cursor() }
                            hadPriorCursor = before.length() > 0
                            val reply = if (useForegroundSync) {
                                val fgReply = session.call(
                                    request("foreground_sync")
                                        .put("generation", nativeGeneration)
                                        .put("cursor", before)
                                        .put("recover_short", false),
                                    30_000,
                                )
                                if (fgReply.optString("kind") == "error" &&
                                    fgReply.optString("error") in setOf("invalid_state", "invalid_request")
                                ) {
                                    useForegroundSync = false
                                    checked(session, request("sync").put("cursor", before), 30_000)
                                } else if (fgReply.optString("kind") == "error") {
                                    // Reuse checked error classification
                                    checked(session, request("sync").put("cursor", before), 30_000)
                                } else {
                                    fgReply
                                }
                            } else {
                                checked(session, request("sync").put("cursor", before), 30_000)
                            }
                            require(reply.optString("kind") == "page")
                            val page = reply.getJSONObject("page")
                            withContext(Dispatchers.IO) { store.applyPage(page, before) }
                            val pendingDeferred = withContext(Dispatchers.IO) { store.deferredCommands().isNotEmpty() }
                            if (pendingDeferred && (!deferredReprojectAttempted ||
                                    (page.optJSONArray("deferred")?.length() ?: 0) > 0)
                            ) {
                                deferredReprojectAttempted = true
                                runCatching { reprojectStoredDeferred(session) }
                            }
                            if (hadPriorCursor) {
                                syncedIncoming = page.optJSONArray("messages")
                                syncedCallEvents = page.optJSONArray("callEvents")
                            }
                            transport = reply.optString("syncTransport").ifEmpty { null }
                            more = page.optBoolean("hasMore")
                        }
                        ensureActive()
                        if (generation != ticket) return@launch
                        state = InboxState.Connected(saved.account, threads, more, transport)
                        publishLocal()
                        syncedIncoming?.let { rows ->
                            unhideThreadsForIncoming(rows)
                            clearRemoteTypingForIncoming(rows)
                            notifySyncedIncomingMessages(rows)
                        }
                        syncedCallEvents?.takeIf { it.length() > 0 }?.let { events ->
                            onCallEvents?.invoke(events)
                        }
                        if (!preferencesLoaded) {
                            preferencesLoaded = true
                            loadThreadPreferences(onlyUnknown = false)
                        }
                    }
                    pollRemoteTyping()
                    if (more) {
                        notice = "仍有消息待同步，正在继续追平…"
                        delay(250)
                    } else {
                        state = InboxState.Connected(saved.account, threads, false, transport)
                        val pulled = refreshRequested
                        refreshRequested = false
                        refreshing = false
                        loadDirectoryMetadata(force = pulled)
                        if (pulled) loadThreadPreferences(onlyUnknown = true)
                        // 事件驱动等待：长连推送就绪时 400ms 检查推送事件 + 25s 前台心跳；否则按 SYNC_INTERVAL_MS 兜底追平。
                        val waitCapMs = if (pushStarted) PUSH_IDLE_SYNC_MS else SYNC_INTERVAL_MS
                        val deadline = System.currentTimeMillis() + waitCapMs
                        var wokeByRefresh = false
                        var wokeByPush = false
                        while (isActive && foreground && generation == ticket) {
                            val remaining = deadline - System.currentTimeMillis()
                            if (remaining <= 0L) break
                            val slice = remaining.coerceAtMost(PUSH_POLL_SLICE_MS)
                            val activeListener = wakeListener
                            val wakeReason = if (activeListener != null) {
                                runCatching {
                                    withTimeoutOrNull(slice) {
                                        select<Int> {
                                            refreshRequests.onReceive { 1 }
                                            activeListener.wakeSignal.onReceive { 2 }
                                        }
                                    }
                                }.getOrNull()
                            } else {
                                if (withTimeoutOrNull(slice) { refreshRequests.receive() } != null) 1 else null
                            }
                            if (wakeReason == 1) {
                                wokeByRefresh = true
                                break
                            }
                            // wakeReason == 2 means the native wake trampoline fired; still poll
                            // takePushEvents/drainPush below so events are consumed exactly once.
                            if (pushStarted) {
                                val events = runCatching { session.takePushEvents(nativeGeneration) }.getOrDefault(0L)
                                if (events != 0L) {
                                    runCatching { session.drainPush() }
                                    wokeByPush = true
                                    break
                                }
                                val now = System.currentTimeMillis()
                                if (now - lastHeartbeatAt >= FOREGROUND_HEARTBEAT_MS) {
                                    lastHeartbeatAt = now
                                    val hbOk = runCatching {
                                        wire.withLock {
                                            val cur = withContext(Dispatchers.IO) { store.cursor() }
                                            val hb = session.call(
                                                request("foreground_heartbeat")
                                                    .put("generation", nativeGeneration)
                                                    .put("cursor", cur),
                                                15_000,
                                            )
                                            hb.optString("kind") != "error"
                                        }
                                    }.getOrDefault(false)
                                    if (!hbOk) {
                                        pushStarted = false
                                        if (wakeGeneration != 0L) {
                                            runCatching { session.setPushWake(wakeGeneration, null) }
                                            wakeGeneration = 0L
                                        }
                                        wakeListener?.close()
                                        wakeListener = null
                                    }
                                }
                            }
                        }
                        if (wokeByRefresh) {
                            refreshing = true
                            refreshRequested = true
                        } else if (wokeByPush) {
                            pollRemoteTyping()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (generation == ticket) {
                    canSend = false
                    refreshing = false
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
                val closingSession = session
                if (closingSession != null && wakeGeneration != 0L) {
                    runCatching { closingSession.setPushWake(wakeGeneration, null) }
                    wakeGeneration = 0L
                }
                wakeListener?.close()
                wakeListener = null
                withContext(NonCancellable + Dispatchers.IO) { closingSession?.close() }
            }
        }
    }

    /**
     * Reproject previously deferred authenticated commands locally (no network).
     * The projected message rows are applied through [MessageStore.applyPage] while the
     * existing sync cursor is preserved (Rust returns an empty cursor by design), then the
     * deferred table is replaced with the still-unprojected remainder.
     */
    private suspend fun reprojectStoredDeferred(session: RustSession) {
        val commands = withContext(Dispatchers.IO) { store.deferredCommands() }
        val input = DeferredCommandCodec.encodeForReprojection(commands) ?: return
        val raw = session.reprojectDeferred(input, saved.account) ?: return
        val reply = runCatching { JSONObject(String(raw, Charsets.UTF_8)) }.getOrNull() ?: return
        withContext(Dispatchers.IO) {
            val currentCursor = store.cursor()
            val page = JSONObject(reply.toString()).apply { put("cursor", currentCursor) }
            store.applyPage(page, currentCursor)
            store.replaceDeferred(reply.optJSONArray("deferred"))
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
                    ?: throw InboxFailure("读取会话偏好失败，请稍后重试。", true)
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
                    ?: throw InboxFailure("修改结果无法识别，请勿重复操作。", false)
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
                // 优先用 conversation_contacts 补齐当前会话列表里商业号（gh_）的资料与偏好。
                // Rust `valid_conversation_peers` 只接受 1..=2 个 business_candidate，不能把整张
                // 会话表一次发过去（会得到 invalid_page）。任何一批失败就停止，保持现状。
                for (batch in DirectoryNamePeers.conversationContactBatches(targets, saved.account)) {
                    val ccReply = runCatching {
                        featureCall(request("conversation_contacts").put("peers", JSONArray(batch)))
                    }.getOrNull() ?: break
                    val ccRows = ccReply.optJSONArray("conversationContacts") ?: break
                    if (ccRows.length() > 0) {
                        val profiles = buildList {
                            for (i in 0 until ccRows.length()) {
                                val obj = ccRows.optJSONObject(i) ?: continue
                                if (obj.optString("id").isNotBlank() && obj.optString("displayName").isNotBlank()) {
                                    add(obj)
                                }
                            }
                        }
                        if (profiles.isNotEmpty()) mergeDirectoryProfiles(profiles)
                    }
                }
                loadDirectoryBatches(
                    threads = targets,
                    own = saved.account,
                    call = { peers -> featureCall(request("directory_names").put("peers", JSONArray(peers))) },
                    merge = { profiles -> mergeDirectoryProfiles(profiles) },
                )
                // 增量同步联系人变更 (contact_changes + contact_change_lookup)
                syncContactChanges()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 一批失败即停：列表保持现状，不重试。
            }
        }
    }

    /**
     * 增量联系人同步（`contact_changes` + `contact_change_lookup`）：
     * 持久化 `contact_cursor`，把新增或变更的联系人资料合并进 `ContactDirectoryStore`。
     */
    suspend fun syncContactChanges(continuation: Boolean = false) {
        if (disposed || !foreground || state !is InboxState.Connected) return
        val storedCursor = workspacePreferences.readContactCursor()
        val msgCursor = withContext(Dispatchers.IO) { store.cursor() }
        val msgCursorArr = JSONArray().apply { for (index in 0 until msgCursor.length()) put(msgCursor.optInt(index) and 0xFF) }
        val reply = runCatching {
            featureCall(
                request("contact_changes")
                    .put("contact_cursor", storedCursor)
                    .put("message_cursor", msgCursorArr)
                    .put("continuation", continuation),
            )
        }.getOrNull() ?: return
        if (reply.optString("kind") != "contact_changes") return
        val changes = reply.optJSONObject("contactChanges")
            ?: reply.optJSONObject("changes")
            ?: reply
        val nextCursor = changes.optString("contactCursor")
            .ifBlank { changes.optString("contact_cursor") }
            .ifBlank { changes.optString("cursor") }
        if (nextCursor.isNotBlank() && nextCursor != storedCursor) {
            workspacePreferences.writeContactCursor(nextCursor)
        }
        val changedPeers = linkedSetOf<String>()
        val directProfiles = mutableListOf<JSONObject>()
        val updatedArr = changes.optJSONArray("updated")
            ?: changes.optJSONArray("contacts")
            ?: changes.optJSONArray("profiles")
            ?: JSONArray()
        for (i in 0 until updatedArr.length()) {
            val item = updatedArr.opt(i)
            when (item) {
                is JSONObject -> {
                    val id = item.optString("id").ifBlank { item.optString("peer") }
                    if (id.isNotBlank() && item.optString("displayName").isNotBlank()) {
                        directProfiles.add(item)
                    } else if (id.isNotBlank()) {
                        changedPeers.add(id)
                    }
                }
                is String -> if (item.isNotBlank()) changedPeers.add(item)
            }
        }
        val peersArr = changes.optJSONArray("peers") ?: changes.optJSONArray("changedPeers")
        if (peersArr != null) {
            for (i in 0 until peersArr.length()) {
                val p = peersArr.optString(i)
                if (p.isNotBlank()) changedPeers.add(p)
            }
        }
        for (peer in changedPeers.take(24)) {
            val obs = runCatching {
                featureCall(request("contact_change_lookup").put("peer", peer))
            }.getOrNull() ?: continue
            val prof = obs.optJSONObject("contact")
                ?: obs.optJSONObject("observation")?.optJSONObject("contact")
                ?: obs.optJSONObject("profile")
            if (prof != null && prof.optString("id").isNotBlank() && prof.optString("displayName").isNotBlank()) {
                directProfiles.add(prof)
            }
        }
        if (directProfiles.isNotEmpty()) {
            mergeDirectoryProfiles(directProfiles)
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

    /** 隐藏会话（仅本机不显示，不删消息；收到新消息时自动重新出现）。 */
    fun hideThread(threadId: String) {
        if (disposed || threadId.isBlank()) return
        if (threadId !in hiddenThreads) {
            hiddenThreads = hiddenThreads + threadId
            workspacePreferences.writeHiddenThreads(hiddenThreads)
            if (selectedThread == threadId) closeThread()
            republishVisible()
        }
    }

    /** 本机标为未读（角标至少显示 1，打开会话或标为已读时清除）。 */
    fun markThreadUnread(threadId: String) {
        if (disposed || threadId.isBlank()) return
        if (threadId !in manualUnreadThreads) {
            manualUnreadThreads = manualUnreadThreads + threadId
            workspacePreferences.writeManualUnread(manualUnreadThreads)
            scope.launch { publishLocal() }
        }
    }

    private fun clearManualUnread(threadIds: Collection<String>) {
        if (manualUnreadThreads.isEmpty() || threadIds.isEmpty()) return
        val remaining = manualUnreadThreads - threadIds.toSet()
        if (remaining.size != manualUnreadThreads.size) {
            manualUnreadThreads = remaining
            workspacePreferences.writeManualUnread(manualUnreadThreads)
        }
    }

    private fun unhideThreadsForIncoming(rows: JSONArray) {
        if (hiddenThreads.isEmpty()) return
        val incomingThreads = mutableSetOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val tid = row.optString("threadID")
            if (tid.isNotBlank() && tid in hiddenThreads) incomingThreads += tid
        }
        if (incomingThreads.isNotEmpty()) {
            hiddenThreads = hiddenThreads - incomingThreads
            workspacePreferences.writeHiddenThreads(hiddenThreads)
            republishVisible()
        }
    }

    /** 置顶优先（组内稳定）+ 隐藏过滤 + 分类筛选；只影响显示，不改任何本机或服务端数据。 */
    private fun republishVisible() {
        val pinned = preferenceEntries.filterValues { it.effectivePinned }.keys
        visibleThreads = orderThreads(threads.filterNot { it.id in hiddenThreads }, pinned)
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
            clearManualUnread(listOf(id))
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
                } else notice = "目标消息已不在本机，或超出最近 1000 条定位范围。"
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
            if (draft.isNotEmpty()) { notice = "请先保存或清空当前草稿，再恢复这条文字。"; return@launch }
            updateDraft(entry.payload.optString("body"))
            notice = "文字已恢复为草稿；发送前请确认接收方和内容。"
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
        val wasManualUnread = threadId in manualUnreadThreads
        if (wasManualUnread) clearManualUnread(listOf(threadId))
        val thread = threads.firstOrNull { it.id == threadId }
        val cutoff = thread?.let { if (it.timestamp >= 10_000_000_000L) it.timestamp / 1_000L else it.timestamp } ?: 0L
        if (cutoff !in 1L..0xffff_ffffL) {
            if (wasManualUnread) scope.launch { publishLocal() }
            return
        }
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
        val manualCleared = visibleThreads.map { it.id }.filter { it in manualUnreadThreads }
        if (manualCleared.isNotEmpty()) clearManualUnread(manualCleared)
        val targets = visibleThreads.mapNotNull { thread ->
            if (thread.unreadCount <= 0) return@mapNotNull null
            val cutoff = if (thread.timestamp >= 10_000_000_000L) thread.timestamp / 1_000L else thread.timestamp
            if (cutoff in 1L..0xffff_ffffL) thread.id to cutoff else null
        }
        if (targets.isEmpty() && manualCleared.isEmpty()) return
        scope.launch {
            try {
                if (targets.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        targets.forEach { (id, cutoff) -> store.markRead(id, cutoff) }
                    }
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
        val session = owner ?: error("连接尚未就绪")
        val lease = nativeGeneration
        check(foreground && state is InboxState.Connected && lease != 0L) { "连接尚未就绪" }
        priorityCalls.incrementAndGet()
        return try {
            wire.withLock {
                check(ticket == generation && foreground && owner === session) { "连接已切换" }
                val bound = bindFeatureRequest(input, saved.account, lease)
                val reply = checked(session, bound, 30_000)
                check(ticket == generation && foreground && owner === session) { "连接已切换" }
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

    /** Large-payload forwarded call for MiniProgram assets and JSAPI bridge. */
    suspend fun featureCallForwarded(input: JSONObject): JSONObject {
        val ticket = generation
        val session = owner ?: error("连接尚未就绪")
        val lease = nativeGeneration
        check(foreground && state is InboxState.Connected && lease != 0L) { "连接尚未就绪" }
        val bound = bindFeatureRequest(input, saved.account, lease)
        return session.callForwarded(bound)
    }

    internal suspend fun takeCallAudio(callId: String): CallNative.AudioPort? {
        val session = owner ?: return null
        val lease = nativeGeneration
        if (lease == 0L) return null
        return session.takeCallAudio(lease, callId)
    }

    internal suspend fun takeCallVideo(callId: String): CallNative.VideoPort? {
        val session = owner ?: return null
        val lease = nativeGeneration
        if (lease == 0L) return null
        return session.takeCallVideo(lease, callId)
    }

    internal suspend fun takeConferenceVideo(callId: String): CallNative.ConferenceVideoGrid? {
        val session = owner ?: return null
        val lease = nativeGeneration
        if (lease == 0L) return null
        return session.takeConferenceVideo(lease, callId)
    }

    internal fun suspendForCallPip(callId: String): Boolean {
        val session = owner ?: return false
        val lease = nativeGeneration
        if (lease == 0L) return false
        return session.suspendForCallPip(lease, callId)
    }

    internal suspend fun takeMiniProgram(sessionId: String): CallNative.MiniProgramPackageHandle? {
        val session = owner ?: return null
        return session.takeMiniProgram(sessionId)
    }

    internal suspend fun restoreMiniProgram(pkg: CallNative.MiniProgramPackageHandle): Int {
        val session = owner ?: return 0
        val lease = nativeGeneration
        if (lease == 0L) return 0
        return session.restoreMiniProgram(lease, pkg)
    }

    /** Send a rich web-share card (e.g. from PiliPlus video detail) into a WeChat thread. */
    suspend fun sendShareCard(
        threadId: String,
        title: String,
        description: String,
        url: String,
    ): Boolean {
        val cleanTitle = title.trim().take(200)
        val cleanUrl = url.trim()
        if (threadId.isBlank() || cleanTitle.isEmpty() || cleanUrl.isEmpty()) return false
        val nowSec = (System.currentTimeMillis() / 1000L).coerceAtLeast(1L)
        val clientId = (System.nanoTime() and 0x7FFF_FFFFL).toInt().coerceAtLeast(1)
        val request = JSONObject().apply {
            put("action", "send_share")
            put("operation", "share_${UUID.randomUUID().toString().replace("-", "").take(16)}")
            put("recipient", threadId)
            put("confirmed_recipient", threadId)
            put("client_id", clientId)
            put("created_at", nowSec)
            put(
                "card",
                JSONObject().apply {
                    put("title", cleanTitle)
                    put("url", cleanUrl)
                    val summary = description.trim().take(240)
                    if (summary.isNotEmpty()) put("summary", summary)
                },
            )
        }
        val reply = runCatching { featureCall(request) }.getOrNull() ?: return false
        return reply.optString("kind") != "problem"
    }

    /** 发送图片消息（Batch 1）。 */
    suspend fun sendPicture(recipient: String, jpeg: ByteArray, quote: QuoteTarget? = null): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        val control = ChatMediaPreparer.pictureControl(saved.account, recipient, quote)
        return wire.withLock { session.sendPicture(control, jpeg) }
    }

    /** 发送原图消息（Batch 1）。 */
    suspend fun sendOriginalPicture(
        recipient: String,
        jpeg: ByteArray,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
        quote: QuoteTarget? = null,
    ): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        return wire.withLock {
            ChatMediaPreparer.uploadOriginalPictureUsingSession(
                app, session, saved.account, recipient, jpeg, sourceFile, byteCount, sha256, quote,
            )
        }
    }

    /** 发送视频消息（Batch 1）。 */
    suspend fun sendVideo(
        recipient: String,
        movie: ByteArray,
        poster: ByteArray,
        durationSeconds: Int = 1,
    ): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        val control = ChatMediaPreparer.videoControl(saved.account, recipient, durationSeconds, null)
        return wire.withLock { session.sendVideo(control, movie, poster) }
    }

    /** 发送原画视频消息（`xm_session_send_original_video`）。 */
    suspend fun sendOriginalVideo(
        recipient: String,
        movie: ByteArray,
        poster: ByteArray,
        durationSeconds: Int,
        displayName: String,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
    ): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        return wire.withLock {
            ChatMediaPreparer.uploadOriginalVideoUsingSession(
                app, session, saved.account, recipient, movie, poster,
                durationSeconds, displayName, sourceFile, byteCount, sha256,
            )
        }
    }

    /** 发送 16 kHz PCM 语音消息（Batch 1）。 */
    suspend fun sendVoice(recipient: String, pcm16kMono: ByteArray): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        val control = ChatMediaPreparer.pictureControl(saved.account, recipient, null)
        return wire.withLock { session.sendVoice(control, pcm16kMono) }
    }

    /** 发送文件消息（Batch 1）。 */
    suspend fun sendFile(
        recipient: String,
        name: String,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
    ): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        return wire.withLock {
            ChatMediaPreparer.uploadFileUsingSession(
                app, session, saved.account, recipient, name, sourceFile, byteCount, sha256,
            )
        }
    }

    /** 发送表情消息（Batch 1）。 */
    suspend fun sendSticker(recipient: String, gifBytes: ByteArray): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        val control = ChatMediaPreparer.pictureControl(saved.account, recipient, null)
        return wire.withLock { session.sendSticker(control, gifBytes) }
    }

    /** 将制作好的表情上传到云端「我的收藏」（`xm_session_save_prepared_sticker`）。 */
    suspend fun savePreparedSticker(gifBytes: ByteArray): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        val control = JSONObject()
            .put("operation", ChatRequests.newOperation())
            .put("id", ChatMediaPreparer.md5Hex(gifBytes))
        return wire.withLock { session.savePreparedSticker(control, gifBytes) }
    }

    /** 下载表情商店整套专辑归档（`xm_session_download_sticker_pack`）。 */
    suspend fun downloadStickerPack(packId: String): ByteArray? {
        val session = owner ?: error("连接尚未就绪")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        val control = JSONObject()
            .put("pack", packId)
            .put("operation", ChatRequests.newOperation())
            .put("resume", false)
            .put("restore_only", false)
        return wire.withLock { session.downloadStickerPack(control) }
    }

    /** 读取表情库原图字节（Batch 1）。 */
    suspend fun loadLibrarySticker(control: JSONObject): Pair<Int, ByteArray?> {
        val session = owner ?: return 1 to null
        if (!foreground || state !is InboxState.Connected) return 1 to null
        return wire.withLock { session.librarySticker(control) }
    }

    /** 判断某 1:1 会话的对方是否正在输入（10s TTL 内）。 */
    fun isPeerTyping(threadId: String): Boolean {
        val until = remoteTypingUntil[threadId] ?: return false
        return until > System.currentTimeMillis()
    }

    /** 移除已处理（通过/拒绝）的好友申请并刷新列表。 */
    fun dismissFriendRequest(serverId: String) {
        if (disposed || serverId.isBlank()) return
        scope.launch {
            withContext(Dispatchers.IO) { store.removeFriendRequest(serverId) }
            publishLocal()
        }
    }

    private fun clearRemoteTypingForIncoming(rows: JSONArray) {
        if (remoteTypingUntil.isEmpty()) return
        val cleared = remoteTypingUntil.toMutableMap()
        var changed = false
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optBoolean("outgoing", false)) continue
            val threadId = row.optString("threadID")
            if (threadId.isNotBlank() && cleared.remove(threadId) != null) changed = true
        }
        if (changed) remoteTypingUntil = cleared
    }

    private suspend fun pollRemoteTyping() {
        val now = System.currentTimeMillis()
        val activeMap = remoteTypingUntil.filterValues { it > now }.toMutableMap()
        val changedByExpiry = activeMap.size != remoteTypingUntil.size
        val reply = runCatching {
            featureCallForwarded(JSONObject().put("action", "take_typing_pushes"))
        }.getOrNull()
        var changedByPush = false
        if (reply != null && reply.optString("kind") == "typing_pushes") {
            val pushes = reply.optJSONArray("typingPushes")
            if (pushes != null) {
                for (i in 0 until pushes.length()) {
                    val push = pushes.optJSONObject(i) ?: continue
                    val sender = push.optString("sender")
                    if (sender.isBlank()) continue
                    val status = push.optString("status").lowercase()
                    if (status == "cancel" || status == "stopped" || status == "idle") {
                        if (activeMap.remove(sender) != null) changedByPush = true
                    } else {
                        activeMap[sender] = now + 10_000L
                        changedByPush = true
                    }
                }
            }
        }
        if (changedByExpiry || changedByPush) {
            remoteTypingUntil = activeMap
        }
    }

    /** 发送带群 @ 提醒的文本消息（Batch 1）。 */
    suspend fun sendTextWithMentions(
        recipient: String,
        body: String,
        mentions: List<String>,
        mentionAll: Boolean,
        quote: QuoteTarget? = null,
    ): JSONObject {
        val req = JSONObject()
            .put("action", "send_text")
            .put("operation", ChatRequests.newOperation())
            .put("recipient", recipient)
            .put("confirmed_recipient", recipient)
            .put("body", body)
            .put("client_id", ChatRequests.newClientID())
            .put("created_at", System.currentTimeMillis() / 1000L)
            .put("mentions", JSONArray(mentions))
            .put("mention_everyone", mentionAll)
            .also { obj -> quote?.let { obj.put("quote", ChatRequests.quoteObject(it)) } }
        return featureCall(req)
    }

    /** 发布朋友圈动态（Batch 2，`xm_session_publish_moment`）。 */
    suspend fun publishMoment(intent: JSONObject, mediaBlobs: List<ByteArray>): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        val lease = nativeGeneration
        check(foreground && state is InboxState.Connected && lease != 0L) { "连接尚未就绪" }
        val control = JSONObject().put("generation", lease).put("intent", intent)
        return MediaNative.Transfer().use { token ->
            wire.withLock { session.publishMoment(control, mediaBlobs, token) }
        }
    }

    /** 保存或编辑云笔记（支持纯文本与图片/视频/文件/语音富媒体附件，`xm_session_favorite_upload`）。 */
    suspend fun uploadFavoriteNote(
        plan: JSONObject,
        operation: String,
        stagedFiles: List<File> = emptyList(),
    ): JSONObject {
        val session = owner ?: error("连接尚未就绪")
        val lease = nativeGeneration
        check(foreground && state is InboxState.Connected && lease != 0L) { "连接尚未就绪" }
        val control = JSONObject()
            .put("account", saved.account)
            .put("generation", lease)
            .put("operation", operation)
            .put("plan", plan)
        val pfds = mutableListOf<android.os.ParcelFileDescriptor>()
        return try {
            val fds = if (stagedFiles.isEmpty()) {
                null
            } else {
                IntArray(stagedFiles.size) { idx ->
                    val pfd = android.os.ParcelFileDescriptor.open(
                        stagedFiles[idx],
                        android.os.ParcelFileDescriptor.MODE_READ_ONLY,
                    )
                    pfds.add(pfd)
                    pfd.fd
                }
            }
            MediaNative.Transfer().use { token ->
                wire.withLock { session.favoriteUpload(control, fds, token) }
            }
        } finally {
            pfds.forEach { runCatching { it.close() } }
        }
    }

    /** 下载朋友圈单条动态的图片/视频/评论媒体（`xm_session_fetch_moments_into` + 账号隔离磁盘缓存）。 */
    suspend fun fetchMomentMedia(
        postId: String,
        version: String,
        index: Int,
        preview: Boolean,
        commentIndex: Int? = null,
        commentKind: String? = null,
    ): Pair<File, String>? {
        val cacheKey = "${postId}_${version.take(12)}_${index}_${if (preview) "p" else "o"}_${commentIndex ?: -1}_${commentKind.orEmpty()}"
        val cached = withContext(Dispatchers.IO) { mediaCache.findFileWithAnyExt("moments", cacheKey) }
        if (cached != null) {
            val inferredKind = if (cached.extension.equals("mp4", ignoreCase = true) || cached.extension.equals("mov", ignoreCase = true)) "video" else "image"
            return cached to inferredKind
        }
        val session = owner ?: return null
        val lease = nativeGeneration
        if (disposed || !foreground || state !is InboxState.Connected || lease == 0L) return null
        val control = JSONObject()
            .put("account", saved.account)
            .put("generation", lease)
            .put("post", postId)
            .put("version", version)
            .put("index", index)
            .put("preview", preview)
            .also { obj ->
                if (commentIndex != null) obj.put("comment_index", commentIndex)
                if (!commentKind.isNullOrBlank()) obj.put("comment_kind", commentKind)
            }
            .toString()
            .toByteArray(Charsets.UTF_8)
        return fetchMomentIntoAccountCache(
            session = session,
            control = control,
            cacheCategory = "moments",
            cacheKey = cacheKey,
        )
    }

    /** 下载云收藏单条附件的缩略图或原文件（`xm_session_fetch_favorite_into` + 账号隔离磁盘缓存）。 */
    suspend fun fetchFavoriteMedia(
        id: Long,
        sequence: Long,
        revision: String,
        index: Int,
        thumbnail: Boolean,
    ): File? {
        if (revision.length != 64 || id <= 0L || sequence <= 0L) return null
        val cacheKey = "${id}_${sequence}_${revision.take(12)}_${index}_${if (thumbnail) "t" else "o"}"
        val cached = withContext(Dispatchers.IO) { mediaCache.findFileWithAnyExt("favorites", cacheKey) }
        if (cached != null) return cached
        val session = owner ?: return null
        val lease = nativeGeneration
        if (disposed || !foreground || state !is InboxState.Connected || lease == 0L) return null
        val control = JSONObject()
            .put("generation", lease)
            .put("account", saved.account)
            .put(
                "selection",
                JSONObject()
                    .put("id", id)
                    .put("sequence", sequence)
                    .put("revision", revision)
                    .put("index", index)
                    .put("thumbnail", thumbnail),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        return fetchIntoAccountCache(
            session = session,
            control = control,
            kind = MediaNative.FAVORITE,
            cacheCategory = "favorites",
            cacheKey = cacheKey,
        )?.first
    }

    /** 拉取视频号封面像素字节（`channels_cover` 动作）。 */
    suspend fun fetchChannelsCover(
        threadId: String,
        serverId: String,
        packetBase64: String,
    ): ByteArray? {
        if (threadId.isBlank() || serverId.isBlank() || packetBase64.isBlank()) return null
        val reply = runCatching {
            featureCall(
                JSONObject()
                    .put("action", "channels_cover")
                    .put(
                        "media",
                        JSONObject()
                            .put("thread", threadId)
                            .put("server_id", serverId)
                            .put("packet", packetBase64),
                    ),
            )
        }.getOrNull() ?: return null
        val pixels = reply.optJSONObject("channelsCover")?.optString("pixels").orEmpty()
        if (pixels.isBlank()) return null
        return runCatching { Base64.decode(pixels, Base64.DEFAULT) }.getOrNull()
    }

    /** 下载视频号媒体文件到本地账号隔离缓存（`xm_session_fetch_channels_into`）。 */
    suspend fun fetchChannelsMedia(
        threadId: String,
        serverId: String,
        packetBase64: String,
    ): File? {
        if (threadId.isBlank() || serverId.isBlank() || packetBase64.isBlank()) return null
        val cacheKey = "${threadId.hashCode()}_${serverId}"
        val cached = withContext(Dispatchers.IO) { mediaCache.findFileWithAnyExt("channels", cacheKey) }
        if (cached != null) return cached
        val session = owner ?: return null
        val lease = nativeGeneration
        if (disposed || !foreground || state !is InboxState.Connected || lease == 0L) return null
        val control = JSONObject()
            .put("generation", lease)
            .put("account", saved.account)
            .put("thread", threadId)
            .put("server_id", serverId)
            .put("packet", packetBase64)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return fetchIntoAccountCache(
            session = session,
            control = control,
            kind = MediaNative.CHANNELS,
            cacheCategory = "channels",
            cacheKey = cacheKey,
        )?.first
    }

    private suspend fun fetchIntoAccountCache(
        session: RustSession,
        control: ByteArray,
        kind: Int,
        cacheCategory: String,
        cacheKey: String,
    ): Pair<File, String>? {
        var staging: File? = null
        return try {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val root = app.cacheDir.canonicalFile
                val temp = File.createTempFile("xm-media-", ".part", root).also { staging = it }
                Os.chmod(temp.path, 0x180) // 0600
                ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                    val transfer = MediaNative.Transfer()
                    try {
                        val receiptBytes = suspendCancellableCoroutine<ByteArray> { continuation ->
                            continuation.invokeOnCancellation { transfer.cancel() }
                            try {
                                if (continuation.isActive) {
                                    val reply = runBlocking {
                                        session.fetchMediaInto(control, descriptor.fd, transfer, kind)
                                    } ?: throw IllegalStateException("Media fetch rejected")
                                    continuation.resume(reply)
                                }
                            } catch (failure: Throwable) {
                                continuation.resumeWithException(failure)
                            }
                        }
                        val reply = JSONObject(String(receiptBytes, Charsets.UTF_8))
                        if (reply.optString("kind") != "verifiedFile") return@withContext null
                        val verified = reply.optJSONObject("verifiedFile") ?: return@withContext null
                        val byteCount = verified.optLong("byteCount", -1L)
                        if (byteCount <= 0L || temp.length() != byteCount) return@withContext null
                        val mediaKind = reply.optString("momentsMediaKind").ifBlank {
                            sniffMediaExt(temp).let { if (it == "mp4") "video" else "image" }
                        }
                        val ext = if (mediaKind == "video") "mp4" else sniffMediaExt(temp)
                        val persisted = mediaCache.putFile(cacheCategory, cacheKey, temp, ext) ?: return@withContext null
                        persisted to mediaKind
                    } finally {
                        transfer.close()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "媒体下载失败($cacheCategory/$cacheKey)", failure)
            null
        } finally {
            staging?.delete()
        }
    }

    /**
     * Moments media uses the two-phase streaming pipeline (`prepare_moments_media`
     * then `moments_media_job_into`), mirroring iOS `SpecializedOperations.stream`.
     * Admission runs on the borrowed session; only the frozen one-shot job writes
     * the private staging file, so large videos never need their bytes on the heap.
     */
    private suspend fun fetchMomentIntoAccountCache(
        session: RustSession,
        control: ByteArray,
        cacheCategory: String,
        cacheKey: String,
    ): Pair<File, String>? {
        var staging: File? = null
        return try {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val failure = ByteArray(RustSession.MOMENTS_FAILURE_BYTES)
                val failureLength = IntArray(1)
                val job = session.prepareMomentsMedia(control, failure, failureLength)
                if (job == null) {
                    val code = MomentsMediaReceipt.refusalCode(failure, failureLength[0])
                    Log.w(TAG, "朋友圈媒体准备被拒绝($cacheCategory/$cacheKey): ${code ?: "invalid_reply"}")
                    return@withContext null
                }
                job.use { prepared ->
                    val root = app.cacheDir.canonicalFile
                    val temp = File.createTempFile("xm-media-", ".part", root).also { staging = it }
                    Os.chmod(temp.path, 0x180) // 0600
                    ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                        val transfer = MediaNative.Transfer()
                        try {
                            val receiptBytes = suspendCancellableCoroutine<ByteArray> { continuation ->
                                continuation.invokeOnCancellation { transfer.cancel() }
                                try {
                                    if (continuation.isActive) {
                                        val reply = session.momentsMediaJobIntoBlocking(
                                            prepared, descriptor.fd, transfer,
                                        ) ?: throw IllegalStateException("Moments media fetch rejected")
                                        continuation.resume(reply)
                                    }
                                } catch (failure: Throwable) {
                                    continuation.resumeWithException(failure)
                                }
                            }
                            val verified = MomentsMediaReceipt.parseVerified(receiptBytes)
                                ?: return@withContext null
                            if (temp.length() != verified.byteCount) return@withContext null
                            val mediaKind = verified.mediaKind
                                ?: sniffMediaExt(temp).let { if (it == "mp4") "video" else "image" }
                            val ext = if (mediaKind == "video") "mp4" else sniffMediaExt(temp)
                            val persisted = mediaCache.putFile(cacheCategory, cacheKey, temp, ext)
                                ?: return@withContext null
                            persisted to mediaKind
                        } finally {
                            transfer.close()
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "朋友圈媒体下载失败($cacheCategory/$cacheKey)", failure)
            null
        } finally {
            staging?.delete()
        }
    }

    private fun sniffMediaExt(file: File): String {
        val header = ByteArray(12)
        val read = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (read >= 8 && header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
        ) return "mp4"
        if (read >= 4 && header[0] == 0x89.toByte() && header[1] == 0x50.toByte() &&
            header[2] == 0x4e.toByte() && header[3] == 0x47.toByte()
        ) return "png"
        if (read >= 3 && header[0] == 0x47.toByte() && header[1] == 0x49.toByte() && header[2] == 0x46.toByte()) return "gif"
        if (read >= 12 && header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte()
        ) return "webp"
        if (read >= 2 && header[0] == 0xff.toByte() && header[1] == 0xd8.toByte()) return "jpg"
        return "bin"
    }

    /** 被动推送心跳（供 LiteTalkSyncService 后台保活触发）。 */
    fun tickPassivePush() {
        val session = owner ?: return
        val lease = nativeGeneration
        if (disposed || lease == 0L) return
        val events = runCatching { session.takePushEvents(lease) }.getOrDefault(0L)
        if (events == 0L) return
        drainPassivePush()
        if ((events and 0x04L) != 0L) {
            if (state is InboxState.Connected) {
                refresh()
            } else if (foreground) {
                restore()
            }
        }
    }

    /** 清空原生被动推送事件队列。 */
    fun drainPassivePush() {
        val session = owner ?: return
        if (disposed) return
        runCatching { session.drainPush() }
    }

    private fun notifySyncedIncomingMessages(rows: JSONArray) {
        if (rows.length() == 0) return
        // 同一同步页内按会话合并，避免突发多条消息连环轰炸通知栏。
        val latestPerThread = LinkedHashMap<String, String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optBoolean("outgoing", false)) continue
            val threadId = row.optString("threadID")
            if (threadId.isBlank() || threadId == saved.account) continue
            val preview = row.optString("body").replace('\n', ' ').trim().take(120)
            latestPerThread[threadId] = preview
        }
        for ((threadId, preview) in latestPerThread) {
            val title = threads.firstOrNull { it.id == threadId }?.title ?: threadId
            val isMuted = preferenceEntries[threadId]?.effectiveMuted == true
            val isActive = foreground && selectedThread == threadId
            NotificationCenter.postMessageNotification(
                context = app,
                threadId = threadId,
                senderTitle = title,
                preview = preview,
                isMuted = isMuted,
                isActiveThread = isActive,
            )
        }
    }

    /** 列出已缓存会话作为联系人快捷列表。 */
    fun knownPeers(): List<Pair<String, String>> =
        threads.filter { it.id != saved.account }.map { it.id to it.title }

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
        val session = owner ?: error("连接尚未就绪")
        val thread = selectedThread ?: error("会话已关闭")
        check(foreground && state is InboxState.Connected) { "连接尚未就绪" }
        priorityCalls.incrementAndGet()
        return try {
            val stored = withContext(Dispatchers.IO) {
                store.message(thread, row.id)
            } ?: error("消息已不在本机")
            val kind = mediaKindOf(stored)
            val cacheKey = "${thread}_${row.id}"
            // 先查账号隔离磁盘缓存，命中即免网络下载。
            val cachedHit = withContext(Dispatchers.IO) {
                when (kind) {
                    MediaReader.Kind.IMAGE -> mediaCache.readBytes("chat_img", cacheKey)?.let { bytes ->
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { bmp ->
                            MediaReader.cachedImage(bmp)
                        }
                    }
                    MediaReader.Kind.VOICE -> mediaCache.readBytes("chat_voice", cacheKey)?.let { bytes ->
                        runCatching {
                            MediaReader.validateWave(bytes)
                            MediaReader.cachedVoice(bytes)
                        }.getOrNull()
                    }
                    MediaReader.Kind.VIDEO -> mediaCache.findFileWithAnyExt("chat_video", cacheKey)?.let { file ->
                        val seconds = stored.optJSONObject("attachedVideo")?.optInt("seconds", 0)?.coerceAtLeast(0) ?: 0
                        MediaReader.cachedVideo(file, seconds)
                    }
                }
            }
            if (cachedHit != null) return cachedHit

            wire.withLock {
                check(ticket == generation && owner === session && foreground && selectedThread == thread)
                currentCoroutineContext().ensureActive()
                val result = MediaReader.read(session, stored, saved.account, kind, app.cacheDir)
                try {
                    currentCoroutineContext().ensureActive()
                    check(ticket == generation && owner === session && foreground && selectedThread == thread)
                    // 后台写入账号隔离缓存，后续读取或预取命中直接复用。
                    withContext(Dispatchers.IO) {
                        when (result) {
                            is MediaReader.Image -> {
                                val out = ByteArrayOutputStream()
                                if (result.bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                                    mediaCache.writeBytes("chat_img", cacheKey, out.toByteArray())
                                }
                            }
                            is MediaReader.Voice -> mediaCache.writeBytes("chat_voice", cacheKey, result.wave)
                            is MediaReader.Video -> mediaCache.putFile("chat_video", cacheKey, result.file, result.file.extension.ifBlank { "mp4" })
                        }
                    }
                    result
                } catch (failure: Throwable) { result.close(); throw failure }
            }
        } finally {
            priorityCalls.decrementAndGet()
        }
    }

    /**
     * 缩略图（图片降采样 / 视频封面）：先查账号隔离缓存，未命中走网络并落盘缓存。
     */
    suspend fun readThumbnail(row: ChatRow): Bitmap? {
        val ticket = generation
        val session = owner ?: return null
        val thread = selectedThread ?: return null
        if (!foreground || state !is InboxState.Connected) return null
        val cacheKey = "${thread}_${row.id}"
        val cached = withContext(Dispatchers.IO) {
            mediaCache.readBytes("chat_thumb", cacheKey)?.let { bytes ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }
        if (cached != null) return cached
        priorityCalls.incrementAndGet()
        return try {
            wire.withLock {
                check(ticket == generation && owner === session && foreground && selectedThread == thread)
                val stored = withContext(Dispatchers.IO) { store.message(thread, row.id) } ?: return@withLock null
                currentCoroutineContext().ensureActive()
                try {
                    MediaReader.readThumbnail(session, stored, saved.account)?.also { bmp ->
                        withContext(Dispatchers.IO) {
                            val out = ByteArrayOutputStream()
                            if (bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)) {
                                mediaCache.writeBytes("chat_thumb", cacheKey, out.toByteArray())
                            }
                        }
                    }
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
        val session = owner ?: error("连接尚未就绪")
        val thread = selectedThread ?: error("会话已关闭")
        check(foreground && state is InboxState.Connected)
        priorityCalls.incrementAndGet()
        return try {
            val stored = withContext(Dispatchers.IO) { store.message(thread, row.id) }
                ?: error("消息已不在本机")
            val prepared = MessageFileReader.prepare(stored, saved.account)
            val cacheKey = "${thread}_${row.id}"
            val cached = withContext(Dispatchers.IO) { mediaCache.findFileWithAnyExt("chat_file", cacheKey) }
            if (cached != null && cached.length() == prepared.bytes) {
                onProgress?.invoke(1f)
                return MessageFileReader.cachedResult(cached, prepared.safeName, cached.length())
            }
            wire.withLock {
                check(ticket == generation && owner === session && foreground && selectedThread == thread)
                currentCoroutineContext().ensureActive()
                val result = MessageFileReader.read(session, stored, saved.account, app.cacheDir, onProgress)
                try {
                    currentCoroutineContext().ensureActive()
                    check(ticket == generation && owner === session && foreground && selectedThread == thread)
                    withContext(Dispatchers.IO) {
                        val ext = prepared.safeName.substringAfterLast('.', "bin").take(8)
                        mediaCache.putFile("chat_file", cacheKey, result.file, ext)
                    }
                    result
                } catch (failure: Throwable) { result.close(); throw failure }
            }
        } finally {
            priorityCalls.decrementAndGet()
        }
    }

    fun sendText(body: String) = submitText(body, null)

    /**
     * 引用回复：与 [sendText] 共用同一条出站队列与回执规则（不重放、不猜回执），
     * 只在 `send_text` 请求体上多一个 `quote` 对象（`session_ffi.rs` 的 `QuoteInput`）。
     */
    fun sendQuote(body: String, quote: QuoteTarget) = submitText(body, quote)

    /**
     * 1:1「正在输入」指示（`send_typing`，见 session_ffi.rs）：best-effort，绝不阻塞输入与发送。
     * Rust 只接受普通个人会话；回复 kind=typing_status，status 为 unsupported_thread /
     * ticket_unavailable / disconnected 时静默；失败只影响指示本身。
     */
    fun sendTyping(thread: String, active: Boolean) {
        if (disposed || !foreground || state !is InboxState.Connected) return
        scope.launch {
            try {
                featureCallForwarded(request("send_typing").put("thread_id", thread).put("active", active).put("mode", "typing"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 指示失败不应打断正常输入
            }
        }
    }

    private fun submitText(body: String, quote: QuoteTarget?) {
        val thread = selectedThread ?: return
        val session = owner ?: return
        if (!foreground || !canSend || sending) return
        if (quote != null && quote.threadID != thread) {
            notice = "引用的消息不属于当前会话。"
            return
        }
        if (body.isBlank() || body.toByteArray(Charsets.UTF_8).size > 4096 || '\u0000' in body) {
            notice = "文字不能为空，且 UTF-8 长度不能超过 4096 字节。"
            return
        }
        val ticket = generation
        val operationID = UUID.randomUUID().toString()
        val clientID = XmNative.textClientId(operationID.toByteArray(Charsets.UTF_8))
        if (clientID == 0L) { notice = "无法生成消息标识。"; return }
        val createdAt = System.currentTimeMillis() / 1000
        val command = request("send_text").put("operation", operationID).put("account", saved.account)
            .put("recipient", thread).put("confirmed_recipient", thread).put("body", body)
            .put("client_id", clientID).put("created_at", createdAt)
            .put("mentions", JSONArray()).put("mention_everyone", false)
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
                    if (phase == "needs_review" && ticket == generation) notice = "发送结果待确认，请勿重复发送。"
                }
            } catch (failure: Exception) {
                if (persisted) withContext(NonCancellable + Dispatchers.IO) {
                    store.settle(operationID, if (submitted) "needs_review" else "not_submitted")
                }
                if (ticket == generation) notice = if (submitted) "发送结果待确认，请勿重复发送。" else "消息尚未发送。"
                if (failure is CancellationException) throw failure
            } finally {
                sending = false
                if (ticket == generation) publishLocal()
            }
        }
    }

    private suspend fun publishLocal() {
        val thread = selectedThread
        val revision = ++messagesRevision
        val selection = selectionRevision
        val boundary = olderBoundary
        val more = hasOlder
        var kinds: Map<String, String> = emptyMap()
        val manualUnreadSnapshot = manualUnreadThreads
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
                    val effectiveUnread = maxOf(it.unreadCount, if (it.threadID in manualUnreadSnapshot) 1 else 0)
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
                        unreadCount = effectiveUnread,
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
            val storedFriendReqs = store.friendRequests().mapNotNull { obj ->
                if (!obj.optBoolean("incoming", true)) return@mapNotNull null
                val peer = obj.optString("peer")
                val serverId = obj.optString("serverID").ifBlank { obj.optString("serverId") }
                val packet = obj.optString("protectedPacket")
                if (peer.isBlank() || serverId.isBlank() || packet.isBlank()) return@mapNotNull null
                IncomingFriendItem(
                    peer = peer,
                    displayName = obj.optString("nickname").ifBlank { peer },
                    greeting = obj.optString("greeting"),
                    serverId = serverId,
                    packet = packet,
                )
            }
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
                friendRequests = storedFriendReqs,
            )
        }
        if (revision == messagesRevision && selection == selectionRevision && selectedThread == thread) {
            threads = local.threads
            messages = local.rows
            senderNames = local.senderNames
            incomingFriends = local.friendRequests
            val mergedDrafts = local.drafts.toMutableMap()
            draftCache.forEach { (k, v) ->
                if (v.isNotBlank()) mergedDrafts[k] = v else mergedDrafts.remove(k)
            }
            draftPreviews = mergedDrafts
            olderBoundary = local.oldest
            hasOlder = local.more
            if (local.windowFull) notice = HISTORY_WINDOW_NOTICE
            canSend = local.allowed && foreground && owner != null && state is InboxState.Connected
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
        val friendRequests: List<IncomingFriendItem>,
    )

    fun pause() {
        retire()
        if (state is InboxState.Connected || state is InboxState.Restoring) state = InboxState.Paused(saved.account)
    }
    fun dispose() {
        if (disposed) return
        disposed = true
        retire()
        scope.cancel()
        draftWrites.close()
    }
    private fun retire() {
        generation++
        nativeGeneration = 0L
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
            "approval_required", "saved_device_approval_required" -> InboxFailure("微信要求重新确认此设备。", false)
            "vault_missing", "vault_invalid", "saved_device_trust_rejected", "account_mismatch" -> InboxFailure("本机授权不可用（$code）。", false)
            "vault_unavailable" -> InboxFailure("请解锁设备后重试访问安全存储。", true)
            else -> InboxFailure("连接暂时不可用（$code）。", true)
        }
    }
    private fun failureText(failure: Exception) = when (failure) {
        is RustSession.TimedOut -> "连接超时，请稍后重试。"
        is InboxFailure -> failure.detail
        else -> "连接或本机消息存储暂时不可用，请重试。"
    }
}

/**
 * Native push-wake listener bridge. JNI calls [onPushWake] from a Rust worker
 * thread; it only wakes the conflated Kotlin channel and never calls back into
 * the bridge, which Rust forbids while holding its wake lock.
 */
internal class PushWakeListener {
    val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var closed = false

    fun onPushWake() {
        if (!closed) wakeSignal.trySend(Unit)
    }

    fun close() {
        closed = true
    }
}

private const val MESSAGE_WINDOW_LIMIT = 1000
private const val HISTORY_WINDOW_NOTICE = "当前最多显示最近 1000 条消息；更早记录请使用本机搜索查找。"
private const val SYNC_INTERVAL_MS = 3_000L
private const val PUSH_IDLE_SYNC_MS = 15_000L
private const val PUSH_POLL_SLICE_MS = 400L
private const val FOREGROUND_HEARTBEAT_MS = 25_000L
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
        else -> error("消息不含可预览的媒体")
    }
}
/**
 * 账号隔离媒体磁盘缓存（AccountMediaCache）已落地，开启有界自动下载预取。
 */
private const val PREFETCH_ENABLED = true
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
    require(batchSize in 1..DIRECTORY_NAME_BATCH_MAX) { "directory_names 每批最多 $DIRECTORY_NAME_BATCH_MAX 个 peer" }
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
 * (`deny_unknown_fields`). Generated from the 97 variants of `enum Request` in
 * rust/crates/protocol-bridge/src/session_ffi.rs, using the `serde(rename)` name where present
 * (`SyncOpenImContacts` → `sync_openim_contacts`, `SubmitFriend` → `send_friend_request`).
 * Regenerate whenever a variant gains or loses `account`/`generation`.
 */
private val ACTIONS_WITH_ACCOUNT = setOf(
    "cloud_favorite_catalog", "cloud_favorite_detail", "cloud_favorite_tag_index", "cloud_favorite_write", "cloud_favorites_page",
    "moment_notices_read", "directory_tools",
    "accept_discovered", "logout", "renew_rejected", "red_packet", "decline_call", "answer_call",
    "join_conference", "create_conference", "invite_conference_members", "dial_voice_call",
    "send_share", "send_mini_program_card", "send_music_card", "send_text",
)

/** Actions whose Rust `Request` variant has no `generation` field; injecting one is rejected. */
private val ACTIONS_WITHOUT_GENERATION = setOf(
    "begin", "begin_saved_device", "poll", "finish", "accept_discovered", "saved_status", "remember",
    "forget", "resume", "logout", "renew_rejected", "sync", "create_chatroom", "notify_conversation_read",
    "open_thread_preferences", "edit_thread_preference", "open_group_management", "edit_group",
    "open_contact_removal", "submit_contact_removal", "open_contact_privacy", "submit_contact_privacy",
    "open_remark", "submit_remark", "contact", "image", "discover_friend", "send_friend_request",
    "accept_incoming_friend", "reject_incoming_friend", "reply_incoming_friend",
    "forwarded", "recall", "send_share", "send_music_card", "send_text",
    "resume_completed_file",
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
