package dev.agentwechat.litetalk.payment

import android.content.Context
import dev.agentwechat.litetalk.security.KeystoreAesGcmBox

/**
 * Android Keystore-backed WCPaySign key store (aligned with iOS `WCPaySignKeyStore`).
 * Stores a 32-character hex Tenpay signing key sealed with AES-256-GCM.
 */
internal object WCPaySignKeyStore {
    const val DEFAULT_KEY = "3ECA2F6FFA6D4952ABBACA5A7B067D23"
    private const val PREFS = "litetalk.wcpaysign.v1"
    private const val KEY_ENTRY = "default_sealed"
    private const val ALIAS = "litetalk.wcpaysign.v1"

    private val box = KeystoreAesGcmBox(ALIAS)

    fun isValidHexKey(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.length == 32 && trimmed.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }
    }

    fun readOrInitialize(context: Context): String {
        read(context)?.let { return it }
        save(context, DEFAULT_KEY)
        return DEFAULT_KEY
    }

    fun read(context: Context): String? {
        val bytes = box.load(context, PREFS, KEY_ENTRY) ?: return null
        return String(bytes, Charsets.UTF_8).trim().takeIf(::isValidHexKey)
    }

    fun save(context: Context, key: String): Boolean {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            return box.remove(context, PREFS, KEY_ENTRY)
        }
        if (!isValidHexKey(trimmed)) return false
        return box.save(context, PREFS, KEY_ENTRY, trimmed.uppercase().toByteArray(Charsets.UTF_8))
    }

    fun resetToDefault(context: Context): Boolean = save(context, DEFAULT_KEY)
}

/**
 * Persistent anti-replay journal for payment mutations (Red Packet open, Transfer confirm/refund).
 * Prevents accidental duplicate submissions across dialog reopens, retries, or process restarts.
 */
internal object PaymentActionJournal {
    private const val PREFS = "litetalk.payment.journal.v1"
    private const val IN_FLIGHT_PREFIX = "inflight:"
    private const val SETTLED_PREFIX = "settled:"

    enum class State { NONE, IN_FLIGHT, SETTLED }

    private fun entryKey(account: String, kind: String, peer: String, messageId: String): String {
        val raw = "${account.trim()}|${kind.trim()}|${peer.trim()}|${messageId.trim()}"
        return raw.hashCode().toUInt().toString(16) + "_" + messageId.takeLast(16)
    }

    fun state(
        context: Context,
        account: String,
        kind: String,
        peer: String,
        messageId: String,
    ): State {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(entryKey(account, kind, peer, messageId), null) ?: return State.NONE
        return when {
            raw.startsWith(SETTLED_PREFIX) -> State.SETTLED
            raw.startsWith(IN_FLIGHT_PREFIX) -> State.IN_FLIGHT
            else -> State.NONE
        }
    }

    fun note(
        context: Context,
        account: String,
        kind: String,
        peer: String,
        messageId: String,
    ): String? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(entryKey(account, kind, peer, messageId), null) ?: return null
        return raw.substringAfter(":", "").ifBlank { null }
    }

    fun markInFlight(
        context: Context,
        account: String,
        kind: String,
        peer: String,
        messageId: String,
        label: String,
    ): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = entryKey(account, kind, peer, messageId)
        val existing = prefs.getString(key, null)
        if (existing != null && (existing.startsWith(IN_FLIGHT_PREFIX) || existing.startsWith(SETTLED_PREFIX))) {
            return false
        }
        return prefs.edit().putString(key, "$IN_FLIGHT_PREFIX$label").commit()
    }

    fun markSettled(
        context: Context,
        account: String,
        kind: String,
        peer: String,
        messageId: String,
        label: String,
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(entryKey(account, kind, peer, messageId), "$SETTLED_PREFIX$label").apply()
    }

    fun clearInFlight(
        context: Context,
        account: String,
        kind: String,
        peer: String,
        messageId: String,
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = entryKey(account, kind, peer, messageId)
        val existing = prefs.getString(key, null)
        if (existing != null && existing.startsWith(IN_FLIGHT_PREFIX)) {
            prefs.edit().remove(key).apply()
        }
    }
}

