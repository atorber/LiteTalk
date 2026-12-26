package dev.agentwechat.litetalk.call

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Self-managed Android Telecom `ConnectionService` integrating LiteTalk VoIP calls
 * with Android system call focus, Bluetooth headset answer/hangup buttons, and audio routing.
 */
class LiteTalkTelecomService : ConnectionService() {
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        val extras = request?.extras ?: Bundle.EMPTY
        val callId = extras.getString(LiteTalkTelecomBridge.EXTRA_CALL_ID).orEmpty()
        val peerName = extras.getString(LiteTalkTelecomBridge.EXTRA_PEER_NAME).orEmpty()
        val isVideo = extras.getBoolean(LiteTalkTelecomBridge.EXTRA_IS_VIDEO, false)
        return LiteTalkTelecomBridge.createConnection(
            callId = callId,
            peerName = peerName,
            isOutgoing = false,
            isVideo = isVideo,
        ).apply {
            setRinging()
        }
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        val extras = request?.extras ?: Bundle.EMPTY
        val callId = extras.getString(LiteTalkTelecomBridge.EXTRA_CALL_ID).orEmpty()
        val peerName = extras.getString(LiteTalkTelecomBridge.EXTRA_PEER_NAME).orEmpty()
        val isVideo = extras.getBoolean(LiteTalkTelecomBridge.EXTRA_IS_VIDEO, false)
        return LiteTalkTelecomBridge.createConnection(
            callId = callId,
            peerName = peerName,
            isOutgoing = true,
            isVideo = isVideo,
        ).apply {
            setDialing()
        }
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        val callId = request?.extras?.getString(LiteTalkTelecomBridge.EXTRA_CALL_ID).orEmpty()
        LiteTalkTelecomBridge.onSystemRejected(callId)
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        val callId = request?.extras?.getString(LiteTalkTelecomBridge.EXTRA_CALL_ID).orEmpty()
        LiteTalkTelecomBridge.onSystemRejected(callId)
    }
}

internal interface TelecomCallListener {
    fun onTelecomAnswer(callId: String)
    fun onTelecomReject(callId: String)
    fun onTelecomDisconnect(callId: String)
    fun onTelecomMuteChanged(callId: String, muted: Boolean)
    fun onTelecomSpeakerChanged(callId: String, speaker: Boolean)
}

internal class LiteTalkTelecomConnection(
    val callId: String,
    peerName: String,
    val isOutgoing: Boolean,
    val isVideo: Boolean,
) : Connection() {
    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            connectionProperties = PROPERTY_SELF_MANAGED
        }
        connectionCapabilities = CAPABILITY_MUTE or CAPABILITY_SUPPORT_HOLD
        audioModeIsVoip = true
        setCallerDisplayName(peerName.ifBlank { "LiteTalk" }, TelecomManager.PRESENTATION_ALLOWED)
        setAddress(Uri.fromParts("sip", callId.take(16), null), TelecomManager.PRESENTATION_ALLOWED)
    }

    override fun onAnswer() {
        setActive()
        LiteTalkTelecomBridge.listener?.onTelecomAnswer(callId)
    }

    override fun onAnswer(videoState: Int) {
        setActive()
        LiteTalkTelecomBridge.listener?.onTelecomAnswer(callId)
    }

    override fun onReject() {
        LiteTalkTelecomBridge.listener?.onTelecomReject(callId)
        finishWithCause(DisconnectCause.REJECTED)
    }

    override fun onDisconnect() {
        LiteTalkTelecomBridge.listener?.onTelecomDisconnect(callId)
        finishWithCause(DisconnectCause.LOCAL)
    }

    override fun onAbort() {
        LiteTalkTelecomBridge.listener?.onTelecomDisconnect(callId)
        finishWithCause(DisconnectCause.CANCELED)
    }

    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(state: CallAudioState?) {
        if (state == null) return
        LiteTalkTelecomBridge.listener?.onTelecomMuteChanged(callId, state.isMuted)
        val isSpeaker = state.route == CallAudioState.ROUTE_SPEAKER
        LiteTalkTelecomBridge.listener?.onTelecomSpeakerChanged(callId, isSpeaker)
    }

    fun finishWithCause(causeCode: Int) {
        runCatching {
            setDisconnected(DisconnectCause(causeCode))
            destroy()
        }
        LiteTalkTelecomBridge.removeConnection(callId)
    }
}

internal object LiteTalkTelecomBridge {
    private const val ACCOUNT_ID = "litetalk_self_managed_voip"
    const val EXTRA_CALL_ID = "dev.agentwechat.litetalk.EXTRA_CALL_ID"
    const val EXTRA_PEER_NAME = "dev.agentwechat.litetalk.EXTRA_PEER_NAME"
    const val EXTRA_IS_VIDEO = "dev.agentwechat.litetalk.EXTRA_IS_VIDEO"

    @Volatile
    var listener: TelecomCallListener? = null

    private val connections = ConcurrentHashMap<String, LiteTalkTelecomConnection>()

    private fun handle(context: Context): PhoneAccountHandle =
        PhoneAccountHandle(
            ComponentName(context.applicationContext, LiteTalkTelecomService::class.java),
            ACCOUNT_ID,
        )

    fun ensurePhoneAccountRegistered(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching {
            val tm = context.applicationContext.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                ?: return false
            val account = PhoneAccount.builder(handle(context), "小而美通话")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .build()
            tm.registerPhoneAccount(account)
            true
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun reportIncomingCall(context: Context, callId: String, peerName: String, isVideo: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            ensurePhoneAccountRegistered(context)
            val tm = context.applicationContext.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                ?: return
            val extras = Bundle().apply {
                putString(EXTRA_CALL_ID, callId)
                putString(EXTRA_PEER_NAME, peerName)
                putBoolean(EXTRA_IS_VIDEO, isVideo)
            }
            tm.addNewIncomingCall(handle(context), extras)
        }
    }

    @SuppressLint("MissingPermission")
    fun reportOutgoingCall(context: Context, callId: String, peerName: String, isVideo: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            ensurePhoneAccountRegistered(context)
            val tm = context.applicationContext.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                ?: return
            val callExtras = Bundle().apply {
                putString(EXTRA_CALL_ID, callId)
                putString(EXTRA_PEER_NAME, peerName)
                putBoolean(EXTRA_IS_VIDEO, isVideo)
            }
            val bundle = Bundle().apply {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle(context))
                putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, callExtras)
            }
            tm.placeCall(Uri.fromParts("sip", callId.take(16), null), bundle)
        }
    }

    fun markActive(callId: String) {
        connections[callId]?.let { conn ->
            runCatching { conn.setActive() }
        }
    }

    fun markEnded(callId: String, localHangup: Boolean = true) {
        val conn = connections.remove(callId) ?: return
        conn.finishWithCause(if (localHangup) DisconnectCause.LOCAL else DisconnectCause.REMOTE)
    }

    internal fun createConnection(
        callId: String,
        peerName: String,
        isOutgoing: Boolean,
        isVideo: Boolean,
    ): LiteTalkTelecomConnection {
        val conn = LiteTalkTelecomConnection(callId, peerName, isOutgoing, isVideo)
        if (callId.isNotBlank()) {
            connections[callId] = conn
        }
        return conn
    }

    internal fun removeConnection(callId: String) {
        if (callId.isNotBlank()) connections.remove(callId)
    }

    internal fun onSystemRejected(callId: String) {
        if (callId.isNotBlank()) connections.remove(callId)
    }
}
