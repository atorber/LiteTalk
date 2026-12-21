package dev.agentwechat.litetalk.privatechat

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.PrivateKey
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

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
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(peerKey(account, peer), null) ?: return null
        return runCatching {
            val obj = JSONObject(String(decrypt(raw), Charsets.UTF_8))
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
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return runCatching {
            prefs.edit().putString(peerKey(account, peer), encrypt(obj.toString().toByteArray(Charsets.UTF_8))).commit()
        }.getOrDefault(false)
    }

    fun loadMessages(context: Context, account: String, peer: String): List<SealedPrivateRecord> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(logKey(account, peer), null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(String(decrypt(raw), Charsets.UTF_8))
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
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(logKey(account, peer), encrypt(arr.toString().toByteArray(Charsets.UTF_8))).commit()
        return next
    }

    /** Destroys local pairing key material & sealed private history for this peer only. */
    fun destroyPeer(context: Context, account: String, peer: String): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.edit()
            .remove(peerKey(account, peer))
            .remove(logKey(account, peer))
            .commit()
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val out = cipher.doFinal(plain)
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): ByteArray {
        val idx = stored.indexOf(':')
        require(idx > 0)
        val iv = Base64.decode(stored.substring(0, idx), Base64.NO_WRAP)
        val body = Base64.decode(stored.substring(idx + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(body)
    }
}
