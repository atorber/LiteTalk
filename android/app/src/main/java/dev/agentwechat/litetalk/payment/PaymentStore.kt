package dev.agentwechat.litetalk.payment

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore-backed WCPaySign key store (aligned with iOS `WCPaySignKeyStore`).
 * Stores a 32-character hex Tenpay signing key sealed with AES-256-GCM.
 */
internal object WCPaySignKeyStore {
    const val DEFAULT_KEY = "3ECA2F6FFA6D4952ABBACA5A7B067D23"
    private const val PREFS = "litetalk.wcpaysign.v1"
    private const val KEY_ENTRY = "default_sealed"
    private const val ALIAS = "litetalk.wcpaysign.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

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
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_ENTRY, null) ?: return null
        return runCatching {
            val decoded = String(decrypt(stored), Charsets.UTF_8).trim()
            decoded.takeIf(::isValidHexKey)
        }.getOrNull()
    }

    fun save(context: Context, key: String): Boolean {
        val trimmed = key.trim()
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (trimmed.isEmpty()) {
            return prefs.edit().remove(KEY_ENTRY).commit()
        }
        if (!isValidHexKey(trimmed)) return false
        return runCatching {
            val sealed = encrypt(trimmed.uppercase().toByteArray(Charsets.UTF_8))
            prefs.edit().putString(KEY_ENTRY, sealed).commit()
        }.getOrDefault(false)
    }

    fun resetToDefault(context: Context): Boolean = save(context, DEFAULT_KEY)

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
