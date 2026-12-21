package dev.agentwechat.litetalk.calls

import android.content.Context
import android.media.AudioManager
import dev.agentwechat.litetalk.calls.video.CallVideoSession
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.native.XmNative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 通话宿主：控制面走 featureCall（白名单注入 account/generation），音频端口走 native 租约。 */
internal interface CallHost {
    val account: String
    val connected: Boolean
    val recordPermissionGranted: Boolean

    /** 返回 null = 没有提交（会话 / 租约不可用），调用方绝不能因此重试。 */
    suspend fun call(input: JSONObject): JSONObject?

    /** 取一次通话的音频端口；0 = 这一版通话没有可用端口。 */
    suspend fun takeAudio(id: String): Long

    /** 取一次视频通话的解码/采集端口；0 = 这一版通话没有视频端口。 */
    suspend fun takeVideo(id: String): Long
}

/** 通话界面状态（对齐 iOS VoiceCallDisplay 的可观察子集）。 */
internal data class CallDisplay(
    val id: String,
    val name: String,
    val outgoing: Boolean,
    val video: Boolean,
    val directPeer: String?,
    val conferenceGroup: String?,
    val phase: CallPhase = CallPhase.CONNECTING,
    val muted: Boolean = true,
    val speakerEnabled: Boolean = false,
    val endRequested: Boolean = false,
    val invitedMembers: Set<String> = emptySet(),
    val invitationSummary: JSONObject? = null,
    val pendingInvite: String? = null,
    val pendingInviteDeadlineMillis: Long = 0L,
    val invitationsHeld: Boolean = false,
    val roster: JSONObject? = null,
    val terminalReceipt: CallTerminalReceipt? = null,
) {
    val conference: Boolean get() = conferenceGroup != null
}

/**
 * 通话控制器：一次通话一条协程。提交前先在 [CallActionLedger] 预约（同 id 永不重发）；
 * 之后每 320 ms 轮询 voice_call_state，ready 时取音频端口并启动 [CallAudioEngine]；
 * 终态时拼接文案并收尾。任何回执不明都记 unconfirmed，绝不自动重试。
 */
internal class CallController(
    private val host: CallHost,
    private val ledger: CallActionLedger,
    private val scope: CoroutineScope,
    private val audioManager: AudioManager? = null,
    private val appContext: Context? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val notices = CallNotices()

    var noticeState by mutableStateOf(CallNotices.State(null, emptyList()))
        private set
    var call by mutableStateOf<CallDisplay?>(null)
        private set
    var actionNotice by mutableStateOf<String?>(null)
        private set
    var declining by mutableStateOf<String?>(null)
        private set

    private var job: Job? = null
    private var epoch = 0L
    private var audio: CallAudioEngine? = null

    /** 视频通话会话（Video 通话 READY 后创建，全部 teardown 路径先 close）。 */
    var videoSession by mutableStateOf<CallVideoSession?>(null)
        private set

    private fun closeVideo() {
        videoSession?.close()
        videoSession = null
    }

    /** 启动时把上次中断的未定通话标记为已知晓（只提示一次）。 */
    fun acknowledgeInterrupted(): String? {
        val receipt = ledger.acknowledgeInterrupted() ?: return null
        val text = receipt.title ?: CallPhase.UNCONFIRMED.title
        actionNotice = text
        return text
    }

    /** 应用同步页带来的 callEvents；返回真正新出现、可以响铃的横幅。 */
    fun applyCallEvents(events: JSONArray?): CallNotices.Ringtone? {
        val ringtone = notices.apply(events, nowSeconds())
        noticeState = notices.state()
        return ringtone
    }

    fun expireNotices() {
        notices.expire(nowSeconds())
        noticeState = notices.state()
    }

    fun dismissActionNotice() {
        actionNotice = null
    }

    fun canDial(): Boolean =
        host.connected && host.recordPermissionGranted && call == null && declining == null &&
            noticeState.active == null && !ledger.failedJournal

    fun canAnswer(notice: CallNotices.Notice): Boolean =
        host.connected && host.recordPermissionGranted && call == null && declining == null &&
            noticeState.active?.id == notice.id && notice.canAnswer && notice.deadlineSeconds > nowSeconds() &&
            !ledger.failedJournal

    fun canJoin(conference: CallNotices.Conference): Boolean =
        host.connected && host.recordPermissionGranted && call == null && declining == null &&
            noticeState.conferences.any { it.id == conference.id } && conference.canJoin &&
            conference.deadlineSeconds > nowSeconds() && !ledger.failedJournal

    fun canStartConference(group: String): Boolean =
        host.connected && host.recordPermissionGranted && call == null && declining == null &&
            noticeState.active == null && CallNotices.validRoom(group) &&
            noticeState.conferences.none { it.groupId == group && it.deadlineSeconds > nowSeconds() } &&
            !ledger.failedJournal

    /** 发起直聊语音通话。 */
    fun dial(peer: String, confirmedPeer: String, name: String, video: Boolean = false) {
        if (!canDial() || peer != confirmedPeer) return
        if (peer == host.account || peer.contains("@") || peer.isBlank()) return
        val id = CallRequests.newCallId()
        launch(id, name, outgoing = true, video = video, directPeer = peer, conferenceGroup = null, emptySet()) { now ->
            CallRequests.dial(host.account, id, peer, confirmedPeer, now, video)
        }
    }

    /** 接听一条来电横幅。 */
    fun answer(notice: CallNotices.Notice, name: String) {
        if (!canAnswer(notice)) return
        val id = notice.id
        launch(id, name, outgoing = false, video = notice.video, directPeer = notice.caller, conferenceGroup = null, emptySet()) {
            CallRequests.answer(host.account, id, notice.caller, notice.video)
        }
    }

    /** 加入群通话邀请。 */
    fun joinConference(conference: CallNotices.Conference, name: String, video: Boolean = false) {
        if (!canJoin(conference)) return
        val id = conference.id
        launch(id, name, outgoing = false, video = video, directPeer = null, conferenceGroup = conference.groupId, emptySet()) {
            CallRequests.joinConference(host.account, id, conference.groupId, conference.caller, video)
        }
    }

    /** 发起群通话（首批邀请随 create_conference 一起提交）。 */
    fun createConference(group: String, invitees: List<String>, name: String, video: Boolean = false) {
        if (!canStartConference(group)) return
        val members = normalizeMembers(invitees)
        if (members.isEmpty()) {
            actionNotice = tr("请选择要邀请的群成员。")
            return
        }
        val id = CallRequests.newCallId()
        launch(id, name, outgoing = true, video = video, directPeer = null, conferenceGroup = group, members.toSet()) { now ->
            CallRequests.createConference(host.account, id, group, members, now, video)
        }
    }

    /** 通话中追加邀请（一次只发一批，回执不明即停止再次邀请）。 */
    fun inviteMembers(invitees: List<String>) {
        val current = call ?: return
        val group = current.conferenceGroup ?: return
        if (current.phase != CallPhase.READY || current.pendingInvite != null || current.invitationsHeld) return
        val members = normalizeMembers(invitees).filter { it !in current.invitedMembers }
        if (members.isEmpty()) {
            actionNotice = tr("这些成员已邀请过，不会重复邀请。")
            return
        }
        val id = newCallOperationId()
        if (!ledger.reserve(id)) {
            actionNotice = if (ledger.failedJournal) tr("无法保存本机确认，未提交邀请。") else tr("本次邀请暂不可处理，不会重复提交。")
            return
        }
        call = current.copy(pendingInvite = id, pendingInviteDeadlineMillis = nowMillis() + INVITE_DEADLINE_MILLIS)
        actionNotice = null
        val callId = current.id
        scope.launch {
            val reply = host.call(CallRequests.inviteMembers(host.account, id, callId, group, members, nowSeconds()))
            val display = call ?: return@launch
            if (display.id != callId) return@launch
            if (reply?.optString("kind") == "conference_invite_not_submitted") {
                if (display.pendingInvite == id) {
                    call = display.copy(pendingInvite = null, pendingInviteDeadlineMillis = 0L)
                    actionNotice = tr("未提交群通话邀请。")
                }
            } else {
                // 即时回执丢失时只有本通通话自己的回执能定案；绝不重发。
                call = display.copy(invitedMembers = display.invitedMembers + members)
            }
        }
    }

    /** 拒接来电横幅（先预约再提交，回执不明记 unconfirmed）。 */
    fun decline(notice: CallNotices.Notice) {
        if (declining != null || call != null) return
        if (noticeState.active?.id != notice.id || !notice.canDecline) return
        if (notice.deadlineSeconds <= nowSeconds()) return
        declining = notice.id
        actionNotice = null
        scope.launch {
            try {
                if (!host.connected) {
                    actionNotice = tr("会话正在同步，未提交拒接。")
                    return@launch
                }
                if (!ledger.reserve(notice.id, trackOutcome = true)) {
                    notices.hide(notice.id)
                    noticeState = notices.state()
                    actionNotice = if (ledger.failedJournal) {
                        tr("无法保存本机确认，未提交拒接。")
                    } else {
                        tr("这通邀请已处理或暂不可处理，不会重复提交。")
                    }
                    return@launch
                }
                ledger.recordTerminal(notice.id, CallTerminalReceipt("reject", "requested"))
                notices.hide(notice.id)
                noticeState = notices.state()
                val reply = host.call(CallRequests.decline(host.account, notice.id, notice.caller, notice.video))
                val receipt = CallRequests.declineReceipt(reply)
                if (receipt != null && receipt.account == host.account && receipt.id == notice.id && receipt.caller == notice.caller) {
                    val evidence = when (receipt.outcome) {
                        "declined" -> "confirmed"
                        "ended", "not_submitted" -> "not_submitted"
                        else -> "unconfirmed"
                    }
                    ledger.recordTerminal(notice.id, CallTerminalReceipt("reject", evidence))
                    ledger.record(notice.id, receipt.journalOutcome)
                    actionNotice = receipt.title
                } else {
                    ledger.record(notice.id, "unconfirmed")
                    actionNotice = tr("拒接结果未确认，不会自动重试。")
                }
            } finally {
                if (declining == notice.id) declining = null
            }
        }
    }

    /** 用户挂断：先本地停音频并置 ending，再发一次 end_voice_call。 */
    fun end() {
        val current = call ?: return
        val id = current.id
        if (!current.endRequested) {
            call = current.copy(phase = CallPhase.ENDING, endRequested = true)
            closeVideo()
            audio?.stop()
            ledger.recordTerminal(id, CallTerminalReceipt.END_REQUESTED)
        }
        scope.launch { requestEnd(id) }
    }

    fun toggleMute() {
        val current = call ?: return
        if (current.phase != CallPhase.READY) return
        val engine = audio ?: return
        if (!engine.setMuted(!current.muted)) return
        call = current.copy(muted = engine.isMuted)
        videoSession?.updateMicrophone(!engine.isMuted)
    }

    fun toggleSpeaker() {
        val current = call ?: return
        val manager = audioManager ?: return
        val next = !current.speakerEnabled
        val applied = try {
            manager.isSpeakerphoneOn = next
            true
        } catch (_: Exception) {
            false
        }
        if (applied) call = current.copy(speakerEnabled = next)
    }

    /** 离开页面 / 账号切换：作废在途通话并释放音频端口，绝不发任何网络请求。 */
    fun cancel() {
        epoch++
        job?.cancel()
        job = null
        closeVideo()
        audio?.free()
        audio = null
        call = null
    }

    private fun normalizeMembers(invitees: List<String>): List<String> =
        invitees.asSequence()
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != host.account && !it.contains("@") }
            .distinct()
            .take(MAX_INVITEES)
            .toList()

    private fun launch(
        id: String,
        name: String,
        outgoing: Boolean,
        video: Boolean,
        directPeer: String?,
        conferenceGroup: String?,
        initialInvitees: Set<String>,
        build: (Long) -> JSONObject,
    ) {
        if (call != null) return
        val ticket = ++epoch
        call = CallDisplay(
            id = id,
            name = name,
            outgoing = outgoing,
            video = video,
            directPeer = directPeer,
            conferenceGroup = conferenceGroup,
            speakerEnabled = video,
            invitedMembers = initialInvitees,
        )
        actionNotice = null
        job = scope.launch {
            try {
                runCall(ticket, id, outgoing, build)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (ticket == epoch && call?.id == id) {
                    ledger.record(id, "unconfirmed")
                    actionNotice = CallPhase.UNCONFIRMED.title
                }
            } finally {
                if (ticket == epoch && call?.id == id) {
                    closeVideo()
                    audio?.free()
                    audio = null
                    call = null
                    job = null
                }
            }
        }
    }

    private fun owns(ticket: Long, id: String): Boolean = ticket == epoch && call?.id == id

    private suspend fun runCall(ticket: Long, id: String, outgoing: Boolean, build: (Long) -> JSONObject) {
        if (!host.connected || !host.recordPermissionGranted) {
            actionNotice = CallPhase.NOT_SUBMITTED.title + " [CALL-SELECTION]"
            return
        }
        if (!ledger.reserve(id, trackOutcome = true)) {
            actionNotice = if (ledger.failedJournal) {
                tr("无法保存本机确认，未提交通话请求。")
            } else {
                tr("本次通话暂不可处理，不会重复提交。")
            }
            return
        }
        val display = call ?: return
        if (display.conferenceGroup != null) {
            notices.hideConference(id)
        } else if (!outgoing) {
            notices.hide(id)
        }
        noticeState = notices.state()
        val initial = CallRequests.voiceCall(host.call(build(nowSeconds())))
        if (!owns(ticket, id)) return
        if (initial == null || initial.id != id) {
            ledger.record(id, "unconfirmed")
            actionNotice = CallPhase.UNCONFIRMED.title
            requestEnd(id)
            return
        }
        if (initial.phase.terminal) {
            initial.terminalReceipt?.let { ledger.recordTerminal(id, it) }
            ledger.record(id, initial.phase.journalOutcome)
            actionNotice = (initial.terminalReceipt?.title ?: initial.phase.title) +
                (initial.diagnostic?.let { " [$it]" } ?: "")
            return
        }
        val limit = nowMillis() + MAX_CALL_MILLIS
        while (owns(ticket, id) && nowMillis() < limit) {
            val state = host.call(CallRequests.state(id))
            if (!owns(ticket, id)) return
            if (CallRequests.errorKind(state) == "busy") {
                delay(BUSY_RETRY_MILLIS)
                continue
            }
            val reply = CallRequests.voiceCall(state)
            if (reply == null || reply.id != id) {
                ledger.record(id, "unconfirmed")
                actionNotice = CallPhase.UNCONFIRMED.title
                break
            }
            reply.terminalReceipt?.let { ledger.recordTerminal(id, it) }
            var inviteNotice: String? = null
            val pending = call?.pendingInvite
            val result = reply.inviteResult
            if (result != null && pending != null && result.optString("id") == pending) {
                var next = call!!.copy(pendingInvite = null, pendingInviteDeadlineMillis = 0L)
                when (result.optString("status")) {
                    "reported" -> inviteNotice = CallRequests.inviteResultText(result)
                    "not_submitted" -> inviteNotice = tr("邀请未提交，群成员或通话状态已变化。")
                    "unconfirmed" -> {
                        next = next.copy(invitationsHeld = true)
                        inviteNotice = tr("邀请结果未确认，本次通话不会再次发送邀请。")
                    }
                }
                call = next
                actionNotice = inviteNotice
            } else if (pending != null && (call?.pendingInviteDeadlineMillis ?: 0L) <= nowMillis()) {
                call = call!!.copy(pendingInvite = null, pendingInviteDeadlineMillis = 0L, invitationsHeld = true)
                inviteNotice = tr("邀请结果未确认，本次通话不会再次发送邀请。")
                actionNotice = inviteNotice
            }
            if (reply.phase.terminal) {
                ledger.record(id, reply.phase.journalOutcome)
                val group = call?.conference == true
                val status = if (group && reply.phase == CallPhase.NO_ANSWER) {
                    tr("没有成员加入，群通话已结束。")
                } else {
                    reply.phase.title
                }
                if (call?.pendingInvite != null) inviteNotice = tr("最后一批邀请未确认。")
                val terminalText = reply.terminalReceipt?.title
                val primary = if (reply.phase == CallPhase.ENDED || reply.phase == CallPhase.UNCONFIRMED) {
                    terminalText ?: status
                } else {
                    status
                }
                val peerText = reply.peerOutcome?.title
                actionNotice = listOfNotNull(
                    peerText?.takeIf { it != primary },
                    primary,
                    terminalText?.takeIf { it != primary },
                    reply.diagnostic?.let { "[$it]" },
                    CallRequests.invitationSummaryText(reply.invitationSummary),
                    inviteNotice,
                ).joinToString(" ")
                return
            }
            val current = call ?: return
            var next = current.copy(invitationSummary = reply.invitationSummary ?: current.invitationSummary)
            if (reply.roster != null) next = next.copy(roster = reply.roster)
            call = next
            val phase = current.phase
            if (reply.phase == CallPhase.READY && (phase == CallPhase.CONNECTING || phase == CallPhase.RINGING)) {
                val port = host.takeAudio(id)
                if (!owns(ticket, id) || call?.phase == CallPhase.ENDING) {
                    if (port != 0L) {
                        XmNative.callAudioStop(port)
                        XmNative.callAudioFree(port)
                    }
                    continue
                }
                if (port == 0L) {
                    actionNotice = tr("无法开启本机通话音频，正在结束通话。")
                    break
                }
                val engine = CallAudioEngine(port) { reason -> onAudioEnded(id, reason) }
                val started = try {
                    engine.start()
                    true
                } catch (_: Exception) {
                    false
                }
                if (!started) {
                    engine.free()
                    actionNotice = tr("无法开启本机通话音频，正在结束通话。")
                    break
                }
                audio = engine
                val unmuted = engine.setMuted(false)
                call = call!!.copy(phase = CallPhase.READY, muted = !unmuted)
                if (audioManager != null) {
                    try {
                        audioManager.isSpeakerphoneOn = call!!.speakerEnabled
                    } catch (_: Exception) {
                    }
                }
                val ready = call!!
                val context = appContext
                if (ready.video && context != null) {
                    val videoPort = host.takeVideo(id)
                    if (owns(ticket, id) && videoPort != 0L && call?.phase == CallPhase.READY) {
                        val session = CallVideoSession(
                            context = context,
                            port = videoPort,
                            conference = ready.conference,
                            callTitle = ready.name,
                            onNotice = { actionNotice = it },
                        )
                        session.start()
                        session.updateMicrophone(!ready.muted)
                        videoSession = session
                    } else if (videoPort != 0L) {
                        XmNative.callVideoFree(videoPort)
                    }
                }
            } else if (reply.phase == CallPhase.RINGING && phase == CallPhase.CONNECTING) {
                call = call!!.copy(phase = CallPhase.RINGING)
            } else if (reply.phase == CallPhase.CONNECTING && phase == CallPhase.RINGING) {
                call = call!!.copy(phase = CallPhase.CONNECTING)
            } else if (reply.phase == CallPhase.ENDING) {
                closeVideo()
                audio?.stop()
                call = call!!.copy(phase = CallPhase.ENDING)
            }
            delay(POLL_INTERVAL_MILLIS)
        }
        if (owns(ticket, id)) {
            closeVideo()
            audio?.stop()
            requestEnd(id)
        }
    }

    private suspend fun requestEnd(id: String) {
        val current = call ?: return
        if (current.id != id) return
        if (!current.endRequested) {
            call = current.copy(endRequested = true, phase = CallPhase.ENDING)
            closeVideo()
            audio?.stop()
            ledger.recordTerminal(id, CallTerminalReceipt.END_REQUESTED)
        }
        val reply = CallRequests.voiceCall(host.call(CallRequests.end(id)))
        if (reply == null || reply.id != id) return
        reply.terminalReceipt?.let { ledger.recordTerminal(id, it) }
        if (reply.phase.terminal) ledger.record(id, reply.phase.journalOutcome)
    }

    private fun onAudioEnded(id: String, reason: String) {
        scope.launch {
            if (call?.id != id) return@launch
            actionNotice = tr("通话音频已中断，正在结束通话。")
            end()
        }
    }

    companion object {
        private const val POLL_INTERVAL_MILLIS = 320L
        private const val BUSY_RETRY_MILLIS = 160L
        private const val MAX_CALL_MILLIS = 65L * 60L * 1000L
        private const val INVITE_DEADLINE_MILLIS = 45_000L
        private const val MAX_INVITEES = 40
    }
}
