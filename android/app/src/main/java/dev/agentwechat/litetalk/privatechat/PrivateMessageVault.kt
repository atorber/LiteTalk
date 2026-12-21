package dev.agentwechat.litetalk.privatechat

import android.content.Context
import android.util.Base64
import dev.agentwechat.litetalk.security.KeystoreAesGcmBox
import org.json.JSONArray
import org.json.JSONObject
import java.security.PrivateKey
import java.util.UUID

internal data class PrivatePeerState(
    val localCard: PrivateMessageCodec.Card,
    val remoteCard: PrivateMessageCodec.Card?,
    val privateKeyPkcs8: ByteArray,
    val enabled: Boolean,
) {
    fun pair(): PrivateMessageCodec.Pair? =
        remoteCard?.let { runCatching { PrivateMessageCodec.Pair(localCard, it) }.getOrNull() }

    fun privateKey(): PrivateKey = PrivateMessageCodec.decodePrivateKey(privateKeyPkcs8)
}

internal data class SealedPrivateRecord(
    val id: String,
    val outgoing: Boolean,
    val timestamp: Long,
    val text: String,
)

/**
 * Android Keystore-sealed vault for E2EE private chat pairings and local encrypted messages.
 * Supports complete per-peer local destruction without affecting the remote peer.
 */
internal object PrivateMessageVault {
    private const val PREFS = "litetalk.private.vault.v1"
    private const val ALIAS = "litetalk.private.vault.v1"

    private val box = KeystoreAesGcmBox(ALIAS)

    private fun peerKey(account: String, peer: String): String =
        "pair:" + Base64.encodeToString("$account\u0000$peer".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun logKey(account: String, peer: String): String =
        "msgs:" + Base64.encodeToString("$account\u0000$peer".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    fun loadOrCreatePeer(context: Context, account: String, peer: String): PrivatePeerState {
        loadPeer(context, account, peer)?.let { return it }
        val kp = PrivateMessageCodec.generateP256KeyPair()
        val card = PrivateMessageCodec.Card(
            version = 1,
            account = account,
            peer = peer,
            publicKeyCompressed = PrivateMessageCodec.compressP256PublicKey(kp.public),
        )
        val created = PrivatePeerState(card, null, kp.private.encoded, enabled = false)
        savePeer(context, account, peer, created)
        return created
    }

    fun loadPeer(context: Context, account: String, peer: String): PrivatePeerState? {
        val raw = box.load(context, PREFS, peerKey(account, peer)) ?: return null
        return runCatching {
            val obj = JSONObject(String(raw, Charsets.UTF_8))
            val localPk = Base64.decode(obj.getString("localPub"), Base64.DEFAULT)
            val localCard = PrivateMessageCodec.Card(1, account, peer, localPk)
            val remoteCard = obj.optString("remotePub").takeIf { it.isNotBlank() }?.let {
                PrivateMessageCodec.Card(1, peer, account, Base64.decode(it, Base64.DEFAULT))
            }
            val priv = Base64.decode(obj.getString("priv"), Base64.DEFAULT)
            PrivatePeerState(localCard, remoteCard, priv, obj.optBoolean("enabled", false))
        }.getOrNull()
    }

    fun savePeer(context: Context, account: String, peer: String, state: PrivatePeerState): Boolean {
        val obj = JSONObject()
            .put("localPub", Base64.encodeToString(state.localCard.publicKeyCompressed, Base64.NO_WRAP))
            .put("priv", Base64.encodeToString(state.privateKeyPkcs8, Base64.NO_WRAP))
            .put("enabled", state.enabled)
        state.remoteCard?.let {
            obj.put("remotePub", Base64.encodeToString(it.publicKeyCompressed, Base64.NO_WRAP))
        }
        return box.save(context, PREFS, peerKey(account, peer), obj.toString().toByteArray(Charsets.UTF_8))
    }

    fun loadMessages(context: Context, account: String, peer: String): List<SealedPrivateRecord> {
        val raw = box.load(context, PREFS, logKey(account, peer)) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(String(raw, Charsets.UTF_8))
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                SealedPrivateRecord(
                    id = o.getString("id"),
                    outgoing = o.getBoolean("outgoing"),
                    timestamp = o.getLong("timestamp"),
                    text = o.getString("text"),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun appendMessage(
        context: Context,
        account: String,
        peer: String,
        outgoing: Boolean,
        text: String,
        id: String = UUID.randomUUID().toString(),
    ): List<SealedPrivateRecord> {
        val next = loadMessages(context, account, peer) + SealedPrivateRecord(
            id = id,
            outgoing = outgoing,
            timestamp = System.currentTimeMillis() / 1000L,
            text = text,
        )
        val arr = JSONArray()
        next.takeLast(500).forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("outgoing", r.outgoing)
                    .put("timestamp", r.timestamp)
                    .put("text", r.text),
            )
        }
        box.save(context, PREFS, logKey(account, peer), arr.toString().toByteArray(Charsets.UTF_8))
        return next
    }

    /** Destroys local pairing key material & sealed private history for this peer only. */
    fun destroyPeer(context: Context, account: String, peer: String): Boolean =
        box.remove(context, PREFS, peerKey(account, peer), logKey(account, peer))
}
