package dev.agentwechat.litetalk.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Shared AES-256-GCM sealing helper backed by a named Android Keystore alias.
 * Each caller keeps its own Keystore alias and SharedPreferences file so
 * security domains remain isolated while sharing one audited cipher implementation.
 */
internal class KeystoreAesGcmBox(private val alias: String) {
    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        (store.getKey(alias, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore",
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(value: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(value)
        val iv = cipher.iv
        check(iv != null && iv.isNotEmpty() && ciphertext.isNotEmpty())
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    fun decrypt(stored: String): ByteArray {
        val separator = stored.indexOf(':')
        if (separator <= 0) throw IllegalArgumentException("vault record has no IV")
        val iv = Base64.decode(stored.substring(0, separator), Base64.NO_WRAP)
        val ciphertext = Base64.decode(stored.substring(separator + 1), Base64.NO_WRAP)
        if (iv.isEmpty() || ciphertext.isEmpty()) {
            throw IllegalArgumentException("vault record is empty")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    fun save(context: Context, prefsName: String, entryKey: String, value: ByteArray): Boolean =
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            prefs.edit().putString(entryKey, encrypt(value)).commit()
        }.getOrDefault(false)

    fun load(context: Context, prefsName: String, entryKey: String): ByteArray? {
        val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val stored = prefs.getString(entryKey, null) ?: return null
        return runCatching { decrypt(stored) }.getOrNull()
    }

    fun remove(context: Context, prefsName: String, vararg entryKeys: String): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        entryKeys.forEach { editor.remove(it) }
        return editor.commit()
    }

    private companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun sha256Hex(value: String): String =
    sha256Hex(value.toByteArray(Charsets.UTF_8))

/**
 * Android half of `session_vault.rs`: the iOS app stores remembered session
 * credentials in the Keychain; here they live in app-private SharedPreferences,
 * sealed with a non-exportable AES-GCM key held by Android Keystore.
 *
 * The C hook (`xm_vault_*` in jni_bridge.c) uses the same status codes the iOS
 * Keychain implementation returns, because that is what the Rust mapping
 * already understands: 0 ok, -25300 missing, -26275 invalid, anything else
 * unavailable.
 *
 * The content is the exact opaque bytes the Rust core asks to remember; this
 * class never interprets them. The slot is a 64-byte installation/profile
 * token that namespaces entries so one profile cannot read another.
 */
object AndroidKeystoreVault {
    private const val PREFS = "litetalk.vault.v1"
    private const val ALIAS = "litetalk.vault.v1"

    private const val OK = 0
    private const val MISSING = -25300
    private const val INVALID = -26275
    private const val UNAVAILABLE = -1

    private val box = KeystoreAesGcmBox(ALIAS)

    @Volatile
    private var appContext: Context? = null

    /** Call once from Application.onCreate before the core can touch a vault. */
    fun install(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun storageKey(slot: ByteArray): String =
        Base64.encodeToString(slot + byteArrayOf(0x01), Base64.NO_WRAP)

    @JvmStatic
    @Synchronized
    fun status(slot: ByteArray): Int {
        val prefs = prefs() ?: return UNAVAILABLE
        return try {
            if (prefs.contains(storageKey(slot))) OK else MISSING
        } catch (_: Throwable) {
            UNAVAILABLE
        }
    }

    /** Null means "missing or unreadable" to the Rust caller. */
    @JvmStatic
    @Synchronized
    fun load(slot: ByteArray): ByteArray? {
        val prefs = prefs() ?: return null
        val stored = try {
            prefs.getString(storageKey(slot), null)
        } catch (_: Throwable) {
            null
        } ?: return null
        return try {
            box.decrypt(stored)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    @Synchronized
    fun save(slot: ByteArray, value: ByteArray): Int {
        val prefs = prefs() ?: return UNAVAILABLE
        return try {
            val stored = box.encrypt(value)
            // commit(), not apply(): the Rust call expects durability once it
            // returns, and the payload is at most 512 KiB.
            if (prefs.edit().putString(storageKey(slot), stored).commit()) OK else UNAVAILABLE
        } catch (_: Throwable) {
            UNAVAILABLE
        }
    }

    @JvmStatic
    @Synchronized
    fun delete(slot: ByteArray): Int {
        val prefs = prefs() ?: return UNAVAILABLE
        return try {
            val key = storageKey(slot)
            if (!prefs.contains(key)) return MISSING
            if (prefs.edit().remove(key).commit()) OK else UNAVAILABLE
        } catch (_: Throwable) {
            UNAVAILABLE
        }
    }
}