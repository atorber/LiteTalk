package dev.agentwechat.litetalk.call

import android.content.Context
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.native.CallNative
import dev.agentwechat.litetalk.notifications.NotificationCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.SecureRandom

internal enum class CallPhase {
    Idle,
    Dialing,
    Incoming,
    Connecting,
    Active,
    Ended,
}

internal data class ConferenceParticipant(
    val ticket: Int,
    val identity: String,
    val displayName: String,
)

internal data class ActiveCallSession(
    val id: String,
    val peerId: String,
    val peerName: String,
    val isVideo: Boolean,
    val isOutgoing: Boolean,
    val phase: CallPhase,
    val statusText: String = "",
    val diagnostic: String? = null,
    val elapsedSeconds: Int = 0,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val isCameraEnabled: Boolean = false,
    val isMinimized: Boolean = false,
    val isConference: Boolean = false,
    val groupId: String? = null,
    val participants: List<ConferenceParticipant> = emptyList(),
    val watchingTicket: Int = 0,
    val diagnosticsSummary: String? = null,
)

/**
 * Coordinates 1:1 & multi-party Conference Voice/Video calls between Rust signaling
 * (`dial_voice_call`, `answer_call`, `decline_call`, `create_conference`, `join_conference`,
 * `voice_call_state`, `end_voice_call`, `call_diagnostics`), native audio/video/conference
 * ports, audio loopback preview, and Android PiP.
 */
internal class CallController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val featureCall: suspend (JSONObject) -> JSONObject,
    private val takeAudioPort: suspend (callId: String) -> CallNative.AudioPort?,
    private val takeVideoPort: suspend (callId: String) -> CallNative.VideoPort?,
    private val onSuspendForPip: (callId: String) -> Boolean,
    private val accountId: String = "",
    private val takeConferenceVideo: (suspend (callId: String) -> CallNative.ConferenceVideoGrid?)? = null,
    private val forwardedCall: (suspend (JSONObject) -> JSONObject)? = null,
) : AutoCloseable {
    var session by mutableStateOf<ActiveCallSession?>(null)
        private set

    var inPipMode by mutableStateOf(false)
        private set

    var mediaAttachCount by mutableIntStateOf(0)
        private set

    private val audioEngine = CallAudioEngine(context)
    private val videoEngine = CallVideoEngine(context)
    private val ringbackPlayer = CallRingbackPlayer(context)
    private val secureRandom = SecureRandom()

    private var pollJob: Job? = null
    private var timerJob: Job? = null
    private var conferencePollJob: Job? = null
    private var conferenceGrid: CallNative.ConferenceVideoGrid? = null
    private var audioAttached = false
    private var videoAttached = false
    private var pendingRemoteSurface: Surface? = null
    private var pendingLocalSurface: Surface? = null

    init {
        LiteTalkTelecomBridge.ensurePhoneAccountRegistered(context)
        LiteTalkTelecomBridge.listener = object : TelecomCallListener {
            override fun onTelecomAnswer(callId: String) {
                if (session?.id == callId && session?.phase == CallPhase.Incoming) {
                    answerIncomingCall()
                }
            }

            override fun onTelecomReject(callId: String) {
                if (session?.id == callId && session?.phase == CallPhase.Incoming) {
                    declineIncomingCall()
                }
            }

            override fun onTelecomDisconnect(callId: String) {
                if (session?.id == callId && hasLiveCall) {
                    hangUp()
                }
            }

            override fun onTelecomMuteChanged(callId: String, muted: Boolean) {
                val cur = session ?: return
                if (cur.id == callId && cur.isMuted != muted) {
                    audioEngine.setMuted(muted)
                    session = cur.copy(isMuted = muted)
                }
            }

            override fun onTelecomSpeakerChanged(callId: String, speaker: Boolean) {
                val cur = session ?: return
                if (cur.id == callId && cur.isSpeakerOn != speaker) {
                    audioEngine.setSpeakerphone(speaker)
                    session = cur.copy(isSpeakerOn = speaker)
                }
            }
        }
    }

    val hasLiveCall: Boolean
        get() {
            val phase = session?.phase ?: return false
            return phase == CallPhase.Dialing ||
                phase == CallPhase.Incoming ||
                phase == CallPhase.Connecting ||
                phase == CallPhase.Active
        }

    val shouldEnterPipOnUserLeave: Boolean
        get() {
            val active = session ?: return false
            return active.isVideo &&
                !active.isMinimized &&
                (active.phase == CallPhase.Connecting || active.phase == CallPhase.Active)
        }

    fun startOutgoingCall(peerId: String, peerName: String, video: Boolean) {
        if (hasLiveCall) return
        val callId = generateCallId()
        val createdAtSec = System.currentTimeMillis() / 1000L
        session = ActiveCallSession(
            id = callId,
            peerId = peerId,
            peerName = peerName.ifBlank { peerId },
            isVideo = video,
            isOutgoing = true,
            phase = CallPhase.Dialing,
            statusText = if (video) "正在发起视频通话…" else "正在发起语音通话…",
            isSpeakerOn = video,
            isCameraEnabled = video,
        )
        audioAttached = false
        videoAttached = false
        ringbackPlayer.startOutgoingRingback(useSpeaker = video)
        LiteTalkTelecomBridge.reportOutgoingCall(context, callId, peerName.ifBlank { peerId }, video)

        scope.launch {
            val reply = runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "dial_voice_call")
                        put("id", callId)
                        put("peer", peerId)
                        put("confirmed_peer", peerId)
                        put("created_at", createdAtSec)
                        put("video", video)
                    },
                )
            }.getOrElse { failure ->
                finishCall("呼叫失败：${failure.message ?: "网络异常"}")
                return@launch
            }
            applyVoiceCallReply(reply)
            if (hasLiveCall) {
                startPolling(callId)
            }
        }
    }

    fun presentIncomingCall(callId: String, callerId: String, callerName: String, video: Boolean) {
        if (hasLiveCall) return
        if (!isValidCallId(callId)) return
        session = ActiveCallSession(
            id = callId,
            peerId = callerId,
            peerName = callerName.ifBlank { callerId },
            isVideo = video,
            isOutgoing = false,
            phase = CallPhase.Incoming,
            statusText = if (video) "邀请你视频通话" else "邀请你语音通话",
            isSpeakerOn = video,
            isCameraEnabled = video,
        )
        audioAttached = false
        videoAttached = false
        LiteTalkTelecomBridge.reportIncomingCall(context, callId, callerName.ifBlank { callerId }, video)
        NotificationCenter.postIncomingCallNotification(
            context = context,
            callId = callId,
            callerName = callerName.ifBlank { callerId },
            isVideo = video,
        )
    }

    /**
     * 处理同步页里的 `callEvents`（`call_notifications.rs`）：
     * - `voice` / `video`：若未过期且具备接听资格，弹出全屏振铃与来电通知；
     * - `cancelled`：若对应正在振铃的来电，立即撤销来电通知并结束振铃。
     */
    /** 发起多人音视频会议（群聊通话，`create_conference`）。 */
    fun startConferenceCall(
        groupId: String,
        groupName: String,
        invitees: List<String>,
        video: Boolean,
    ) {
        if (hasLiveCall) return
        val callId = generateCallId()
        val createdAtSec = System.currentTimeMillis() / 1000L
        val cleanInvitees = invitees.filter { it.isNotBlank() && it != accountId }.distinct().take(9)
        session = ActiveCallSession(
            id = callId,
            peerId = groupId,
            peerName = groupName.ifBlank { groupId },
            isVideo = video,
            isOutgoing = true,
            phase = CallPhase.Dialing,
            statusText = if (video) "正在发起群视频会议…" else "正在发起群语音会议…",
            isSpeakerOn = true,
            isCameraEnabled = video,
            isConference = true,
            groupId = groupId,
            participants = cleanInvitees.mapIndexed { idx, id ->
                ConferenceParticipant(ticket = -(idx + 1), identity = id, displayName = id)
            },
        )
        audioAttached = false
        videoAttached = false
        ringbackPlayer.startOutgoingRingback(useSpeaker = true)
        LiteTalkTelecomBridge.reportOutgoingCall(context, callId, groupName.ifBlank { groupId }, video)

        scope.launch {
            val reply = runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "create_conference")
                        put("account", accountId)
                        put("id", callId)
                        put("group", groupId)
                        put("invitees", org.json.JSONArray(cleanInvitees))
                        put("created_at", createdAtSec)
                        put("video", video)
                    },
                )
            }.getOrElse { failure ->
                finishCall("发起群通话失败：${failure.message ?: "网络异常"}")
                return@launch
            }
            applyVoiceCallReply(reply)
            if (hasLiveCall) {
                startPolling(callId)
            }
        }
    }

    /** 加入群多人会议（`join_conference`）。 */
    fun joinIncomingConference(
        callId: String,
        groupId: String,
        callerId: String,
        groupName: String,
        video: Boolean,
    ) {
        if (hasLiveCall) return
        if (!isValidCallId(callId)) return
        session = ActiveCallSession(
            id = callId,
            peerId = callerId,
            peerName = groupName.ifBlank { groupId },
            isVideo = video,
            isOutgoing = false,
            phase = CallPhase.Connecting,
            statusText = "正在加入群通话…",
            isSpeakerOn = true,
            isCameraEnabled = video,
            isConference = true,
            groupId = groupId,
        )
        audioAttached = false
        videoAttached = false
        scope.launch {
            val reply = runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "join_conference")
                        put("account", accountId)
                        put("id", callId)
                        put("group", groupId)
                        put("caller", callerId)
                        put("video", video)
                    },
                )
            }.getOrElse { failure ->
                finishCall("加入群通话失败：${failure.message ?: "连接中断"}")
                return@launch
            }
            applyVoiceCallReply(reply)
            if (hasLiveCall) {
                startPolling(callId)
            }
        }
    }

    fun selectConferenceWatchTarget(ticket: Int) {
        val grid = conferenceGrid ?: return
        if (grid.setWatching(ticket)) {
            session = session?.copy(watchingTicket = ticket)
            val port = grid.videoPort(ticket)
            if (port != null) {
                videoEngine.stop()
                videoEngine.attachRemoteSurface(pendingRemoteSurface)
                videoEngine.attachLocalPreviewSurface(pendingLocalSurface)
                videoEngine.start(port, enableCamera = session?.isCameraEnabled == true)
            }
        }
    }

    fun queryCallDiagnostics() {
        scope.launch {
            val reply = runCatching {
                (forwardedCall ?: featureCall)(JSONObject().put("action", "call_diagnostics"))
            }.getOrNull() ?: return@launch
            val dropped = reply.optJSONObject("callDropped")
            val summary = if (dropped != null && dropped.length() > 0) {
                val keys = mutableListOf<String>()
                val it = dropped.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    keys.add("$k=${dropped.opt(k)}")
                }
                "诊断: ${keys.take(4).joinToString(" · ")}"
            } else {
                "通话链路正常 · 丢包 0"
            }
            session = session?.copy(diagnosticsSummary = summary)
        }
    }

    /** 使用 Rust `xm_call_audio_preview_new` 运行本机回环音频通路自检。 */
    fun runAudioPreviewSelfTest(): Boolean {
        val port = CallNative.openAudioPreview() ?: return false
        return try {
            val pcm = ShortArray(CallNative.AUDIO_FRAME_SAMPLES)
            val gen = port.captureGeneration()
            port.capture(gen, pcm)
            port.render(pcm)
            true
        } catch (_: Throwable) {
            false
        } finally {
            port.close()
        }
    }

    fun handleSyncCallEvents(
        events: org.json.JSONArray,
        resolveName: (String) -> String,
    ) {
        val nowSec = System.currentTimeMillis() / 1000L
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val id = ev.optString("id")
            if (id.isBlank()) continue
            val groupId = ev.optString("group").ifBlank { ev.optString("room") }.takeIf { it.isNotBlank() }
            when (val kind = ev.optString("kind")) {
                "voice", "video", "conference" -> {
                    val expiresAt = ev.optLong("expiresAt", 0L)
                    if (expiresAt > 0L && expiresAt < nowSec) continue
                    if (ev.has("canAnswer") && !ev.optBoolean("canAnswer", true)) continue
                    val caller = ev.optString("caller")
                    if (caller.isBlank()) continue
                    if (groupId != null) {
                        val groupName = resolveName(groupId).ifBlank { groupId }
                        joinIncomingConference(
                            callId = id,
                            groupId = groupId,
                            callerId = caller,
                            groupName = groupName,
                            video = ev.optBoolean("video", kind == "video"),
                        )
                    } else {
                        val callerName = resolveName(caller).ifBlank { caller }
                        presentIncomingCall(
                            callId = id,
                            callerId = caller,
                            callerName = callerName,
                            video = (kind == "video"),
                        )
                    }
                }
                "cancelled" -> {
                    val current = session
                    if (current != null && current.phase == CallPhase.Incoming && current.id == id) {
                        NotificationCenter.cancelCallNotification(context, id)
                        finishCall("对方已取消呼叫")
                    }
                }
            }
        }
    }

    fun answerIncomingCall() {
        val current = session ?: return
        if (current.phase != CallPhase.Incoming) return
        NotificationCenter.cancelCallNotification(context, current.id)
        session = current.copy(phase = CallPhase.Connecting, statusText = "正在接听…")
        scope.launch {
            val reply = runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "answer_call")
                        put("id", current.id)
                        put("caller", current.peerId)
                        put("video", current.isVideo)
                    },
                )
            }.getOrElse { failure ->
                finishCall("接听失败：${failure.message ?: "连接中断"}")
                return@launch
            }
            applyVoiceCallReply(reply)
            if (hasLiveCall) {
                startPolling(current.id)
            }
        }
    }

    fun declineIncomingCall() {
        val current = session ?: return
        if (current.phase != CallPhase.Incoming) return
        NotificationCenter.cancelCallNotification(context, current.id)
        scope.launch {
            runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "decline_call")
                        put("id", current.id)
                        put("caller", current.peerId)
                        put("video", current.isVideo)
                    },
                )
            }
            finishCall("已拒接")
        }
    }

    fun hangUp() {
        val current = session ?: return
        if (current.phase == CallPhase.Incoming) {
            declineIncomingCall()
            return
        }
        val callId = current.id
        LiteTalkTelecomBridge.markEnded(callId, localHangup = true)
        stopMediaAndJobs()
        session = current.copy(phase = CallPhase.Ended, statusText = "通话已结束", isMinimized = false)
        scope.launch {
            runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "end_voice_call")
                        put("id", callId)
                    },
                )
            }
            delay(1200)
            if (session?.id == callId && session?.phase == CallPhase.Ended) {
                session = null
            }
        }
    }

    fun toggleMute() {
        val current = session ?: return
        val next = !current.isMuted
        audioEngine.setMuted(next)
        session = current.copy(isMuted = next)
    }

    fun toggleSpeaker() {
        val current = session ?: return
        val next = !current.isSpeakerOn
        audioEngine.setSpeakerphone(next)
        session = current.copy(isSpeakerOn = next)
    }

    fun toggleCamera() {
        val current = session ?: return
        if (!current.isVideo) return
        val next = !current.isCameraEnabled
        videoEngine.setCameraEnabled(next, micActive = !current.isMuted)
        session = current.copy(isCameraEnabled = next)
    }

    fun switchCamera() {
        val current = session ?: return
        if (!current.isVideo) return
        videoEngine.switchCamera()
    }

    fun setMinimized(minimized: Boolean) {
        val current = session ?: return
        session = current.copy(isMinimized = minimized)
    }

    fun onPictureInPictureChanged(isInPip: Boolean) {
        inPipMode = isInPip
        val current = session ?: return
        if (isInPip) {
            onSuspendForPip(current.id)
            session = current.copy(isMinimized = false)
        }
    }

    fun attachRemoteSurface(surface: Surface?) {
        pendingRemoteSurface = surface
        videoEngine.attachRemoteSurface(surface)
    }

    fun attachLocalPreviewSurface(surface: Surface?) {
        pendingLocalSurface = surface
        videoEngine.attachLocalPreviewSurface(surface)
    }

    fun dismissEnded() {
        if (session?.phase == CallPhase.Ended) {
            session = null
        }
    }

    private fun startPolling(callId: String) {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && session?.id == callId && hasLiveCall) {
                val reply = runCatching {
                    featureCall(
                        JSONObject().apply {
                            put("action", "voice_call_state")
                            put("id", callId)
                        },
                    )
                }.getOrNull()
                if (reply != null) {
                    applyVoiceCallReply(reply)
                }
                delay(700)
            }
        }
    }

    private suspend fun applyVoiceCallReply(reply: JSONObject) {
        val current = session ?: return
        val kind = reply.optString("kind")
        if (kind == "ringing_ended") {
            finishCall("对方已取消")
            return
        }
        if (kind == "problem") {
            val code = reply.optString("code", "error")
            if (code == "cancelled" || code == "invalid_state") {
                finishCall("通话已结束")
            }
            return
        }
        val vc = reply.optJSONObject("voiceCall") ?: return
        val phaseRaw = vc.optString("phase")
        val diagnostic = vc.optString("diagnostic").takeIf { it.isNotBlank() && it != "null" }

        when (phaseRaw) {
            "connecting" -> {
                ringbackPlayer.stopOutgoingRingback()
                session = current.copy(
                    phase = CallPhase.Connecting,
                    statusText = "正在连接…",
                    diagnostic = diagnostic,
                )
            }
            "ringing" -> {
                session = current.copy(
                    phase = CallPhase.Dialing,
                    statusText = "等待对方接听…",
                    diagnostic = diagnostic,
                )
            }
            "ready" -> {
                ringbackPlayer.stopOutgoingRingback()
                LiteTalkTelecomBridge.markActive(current.id)
                val becameActive = current.phase != CallPhase.Active
                session = current.copy(
                    phase = CallPhase.Active,
                    statusText = "通话中",
                    diagnostic = diagnostic,
                )
                if (becameActive) {
                    startTimer(current.id)
                }
                ensureMediaPortsAttached(current)
            }
            "ending", "ended" -> finishCall("通话已结束", diagnostic)
            "peer_busy" -> finishCall("对方忙线中", diagnostic)
            "peer_declined", "declined" -> finishCall("对方已拒绝", diagnostic)
            "no_answer" -> finishCall("对方无应答", diagnostic)
            "relay_unavailable" -> finishCall("语音中继不可用", diagnostic)
            "not_submitted", "unconfirmed" -> finishCall("呼叫未能发出", diagnostic)
        }
    }

    private suspend fun ensureMediaPortsAttached(active: ActiveCallSession) {
        if (!audioAttached) {
            val port = runCatching { takeAudioPort(active.id) }.getOrNull()
            if (port != null) {
                audioAttached = true
                audioEngine.start(port, initialSpeaker = active.isSpeakerOn)
                audioEngine.setMuted(active.isMuted)
                mediaAttachCount++
            }
        }
        val conferenceVideoSource = takeConferenceVideo
        if (active.isConference && active.isVideo && conferenceGrid == null && conferenceVideoSource != null) {
            val grid = runCatching { conferenceVideoSource.invoke(active.id) }.getOrNull()
            if (grid != null) {
                conferenceGrid = grid
                mediaAttachCount++
                startConferenceRosterPolling(active.id, grid)
            }
        } else if (active.isVideo && !videoAttached) {
            val vport = runCatching { takeVideoPort(active.id) }.getOrNull()
            if (vport != null) {
                videoAttached = true
                videoEngine.attachRemoteSurface(pendingRemoteSurface)
                videoEngine.attachLocalPreviewSurface(pendingLocalSurface)
                videoEngine.start(vport, enableCamera = active.isCameraEnabled)
                mediaAttachCount++
            }
        }
    }

    private fun startConferenceRosterPolling(callId: String, grid: CallNative.ConferenceVideoGrid) {
        conferencePollJob?.cancel()
        conferencePollJob = scope.launch {
            while (isActive && session?.id == callId && hasLiveCall && grid.isOpen && !grid.isFailed()) {
                val tickets = grid.tracks()
                val roster = tickets.map { t ->
                    val id = grid.identity(t).ifBlank { "成员#$t" }
                    ConferenceParticipant(ticket = t, identity = id, displayName = id)
                }
                val current = session
                if (current != null && current.id == callId) {
                    var watching = current.watchingTicket
                    if (watching == 0 && tickets.isNotEmpty()) {
                        watching = tickets[0]
                        if (grid.setWatching(watching)) {
                            grid.videoPort(watching)?.let { port ->
                                videoAttached = true
                                videoEngine.attachRemoteSurface(pendingRemoteSurface)
                                videoEngine.attachLocalPreviewSurface(pendingLocalSurface)
                                videoEngine.start(port, enableCamera = current.isCameraEnabled)
                            }
                        }
                    }
                    session = current.copy(participants = roster, watchingTicket = watching)
                }
                delay(1000)
            }
        }
    }

    private fun startTimer(callId: String) {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive && session?.id == callId && session?.phase == CallPhase.Active) {
                delay(1000)
                val current = session ?: break
                if (current.id == callId && current.phase == CallPhase.Active) {
                    session = current.copy(elapsedSeconds = current.elapsedSeconds + 1)
                }
            }
        }
    }

    private fun finishCall(reason: String, diagnostic: String? = null) {
        val current = session ?: return
        val callId = current.id
        NotificationCenter.cancelCallNotification(context, callId)
        LiteTalkTelecomBridge.markEnded(callId, localHangup = false)
        stopMediaAndJobs()
        session = current.copy(
            phase = CallPhase.Ended,
            statusText = reason,
            diagnostic = diagnostic,
            isMinimized = false,
        )
        scope.launch {
            delay(1800)
            if (session?.id == callId && session?.phase == CallPhase.Ended) {
                session = null
            }
        }
    }

    private fun stopMediaAndJobs() {
        ringbackPlayer.stopOutgoingRingback()
        pollJob?.cancel()
        pollJob = null
        timerJob?.cancel()
        timerJob = null
        conferencePollJob?.cancel()
        conferencePollJob = null
        conferenceGrid?.close()
        conferenceGrid = null
        audioEngine.stop()
        videoEngine.stop()
        audioAttached = false
        videoAttached = false
        inPipMode = false
    }

    override fun close() {
        session?.id?.let { LiteTalkTelecomBridge.markEnded(it, localHangup = true) }
        LiteTalkTelecomBridge.listener = null
        ringbackPlayer.close()
        stopMediaAndJobs()
    }

    private fun generateCallId(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(64)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private fun isValidCallId(id: String): Boolean =
        id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }

    companion object {
        private const val HEX = "0123456789abcdef"
    }
}
