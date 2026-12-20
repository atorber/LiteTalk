package dev.agentwechat.litetalk.payments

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
 * 转账查询/收款的 WCPaySign 密钥，对应 iOS `WCPaySignKeyStore`（Keychain）。
 *
 * 安卓侧用 Android Keystore 的不可导出 AES-256-GCM 密钥加密后存进应用私有
 * SharedPreferences，语义仍是「本机保存、随应用卸载消失」。默认密钥与 iOS 一致：
 * 未配置时按默认值发起查询（Rust 侧的 `DEFAULT_WCPAY_SIGN_KEY`）。
 */
internal object WcPaySignKey {
    const val DEFAULT = "3ECA2F6FFA6D4952ABBACA5A7B067D23"

    private const val PREFS = "payment-sign.v1"
    private const val KEY = "wcpaysign"
    private const val ALIAS = "litetalk.wcpaysign.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    private val HEX = Regex("[0-9A-Fa-f]{32}")

    fun valid(value: String): Boolean = HEX.matches(value.trim())

    /** 已保存的自定义密钥；没有保存或无法解密时返回 null。 */
    fun read(context: Context): String? {
        val stored = prefs(context).getString(KEY, null) ?: return null
        val value = runCatching { decrypt(stored) }.getOrNull() ?: return null
        val text = value.toString(Charsets.UTF_8).trim()
        return text.takeIf(::valid)
    }

    /** 空值表示删除本机密钥并回到默认密钥。 */
    fun save(context: Context, value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return prefs(context).edit().remove(KEY).commit()
        if (!valid(trimmed)) return false
        val stored = runCatching { encrypt(trimmed.toByteArray(Charsets.UTF_8)) }.getOrNull() ?: return false
        return prefs(context).edit().putString(KEY, stored).commit()
    }

    fun readOrInitialize(context: Context): String = read(context) ?: DEFAULT

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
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

    private fun encrypt(value: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ciphertext = cipher.doFinal(value)
        val iv = cipher.iv
        check(iv != null && iv.isNotEmpty() && ciphertext.isNotEmpty())
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): ByteArray {
        val separator = stored.indexOf(':')
        if (separator <= 0) throw IllegalArgumentException("no IV")
        val iv = Base64.decode(stored.substring(0, separator), Base64.NO_WRAP)
        val ciphertext = Base64.decode(stored.substring(separator + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }
}

