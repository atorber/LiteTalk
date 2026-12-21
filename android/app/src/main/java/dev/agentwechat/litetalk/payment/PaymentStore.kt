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
