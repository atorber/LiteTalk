package dev.agentwechat.litetalk.privatechat

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import dev.agentwechat.litetalk.i18n.tr

/**
 * 私密会话私钥的硬件包裹层。
 *
 * Android 没有 Secure Enclave，因此这里用 AndroidKeyStore 里一把**不可导出**的
 * AES-256-GCM 密钥包裹 P-256 私钥，并且这把 AES 密钥：
 * - 每次使用都要一次强生物识别（`setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)`，
 *   旧系统退化为 `setUserAuthenticationValidityDurationSeconds(-1)`）；
 * - 录入新的生物特征后立即失效（`setInvalidatedByBiometricEnrollment(true)`），
 *   与 iOS 的 `biometryCurrentSet` 对齐；
 * - 不允许设备凭据（PIN/图案）回退：提示框只允许 `BIOMETRIC_STRONG`，
 *   并且必须给一个显式的「取消」按钮。
 *
 * 包裹后的密文（版本 + 12 字节 IV + GCM 数据）由 [PrivateVault.storeWrappedKey] 落盘。
 * 不支持强生物识别或系统低于 API 28 时，私密会话整体不可用（不做降级）。
 */
internal class PrivateKeyStore(private val alias: String) {
    companion object {
        const val MIN_SDK = 28
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val VERSION: Byte = 1
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        const val MAX_BLOB_BYTES = 4096

        fun supported(): Boolean = Build.VERSION.SDK_INT >= MIN_SDK

        fun aliasFor(token: String): String = "xme-private-v1-" + token
    }

    fun hasKey(): Boolean = try {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        store.containsAlias(alias)
    } catch (failure: Exception) {
        false
    }

    fun deleteKey(): Boolean = try {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
        true
    } catch (failure: Exception) {
        false
    }

    /** 生成（或重建）包裹密钥；失败时返回 false，调用方必须保持锁定。 */
    fun createKey(): Boolean {
        if (!supported()) return false
        return try {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val builder = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            } else {
                @Suppress("DEPRECATION")
                builder.setUserAuthenticationValidityDurationSeconds(-1)
            }
            generator.init(builder.build())
            generator.generateKey()
            true
        } catch (failure: Exception) {
            false
        }
    }

    /** 加密用 Cipher；必须交给 [PrivateBiometrics.authenticate] 的 CryptoObject 才能 doFinal。 */
    fun encryptCipher(): Cipher? = try {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val key = store.getKey(alias, null) ?: return null
        Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    } catch (failure: Exception) {
        null
    }

    /** 解密用 Cipher；[wrapped] 必须是本类 [seal] 产出的布局。 */
    fun decryptCipher(wrapped: ByteArray): Cipher? {
        if (wrapped.size <= 1 + IV_BYTES || wrapped.size > MAX_BLOB_BYTES) return null
        if (wrapped[0] != VERSION) return null
        return try {
            val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = store.getKey(alias, null) ?: return null
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, wrapped, 1, IV_BYTES))
            }
        } catch (failure: Exception) {
            null
        }
    }

    fun seal(cipher: Cipher, plain: ByteArray): ByteArray? = try {
        val iv = cipher.iv
        if (iv.size != IV_BYTES) {
            null
        } else {
            byteArrayOf(VERSION) + iv + cipher.doFinal(plain)
        }
    } catch (failure: Exception) {
        null
    }

    fun open(cipher: Cipher, wrapped: ByteArray): ByteArray? = try {
        if (wrapped.size <= 1 + IV_BYTES) {
            null
        } else {
            cipher.doFinal(wrapped, 1 + IV_BYTES, wrapped.size - 1 - IV_BYTES)
        }
    } catch (failure: Exception) {
        null
    }
}

/**
 * 被包裹明文的布局：`[4 字节大端 pkcs8 长度][pkcs8][65 字节未压缩公钥]`。
 * 解包时以名片的**压缩**公钥为准重建身份，并核对 blob 里的未压缩公钥与密钥对自洽，
 * 任何不一致都返回 null（视为密钥已作废）。
 */
internal object PrivateKeyBlob {
    private const val PUBLIC_BYTES = 65

    fun pack(identity: PrivateIdentity): ByteArray {
        val pkcs8 = PrivateKeys.pkcs8(identity)
        val public = PrivateMessageCodec.uncompressedPoint(identity.publicKey.w)
        val out = ByteArray(4 + pkcs8.size + PUBLIC_BYTES)
        out[0] = (pkcs8.size ushr 24).toByte()
        out[1] = (pkcs8.size ushr 16).toByte()
        out[2] = (pkcs8.size ushr 8).toByte()
        out[3] = pkcs8.size.toByte()
        System.arraycopy(pkcs8, 0, out, 4, pkcs8.size)
        System.arraycopy(public, 0, out, 4 + pkcs8.size, PUBLIC_BYTES)
        return out
    }

    fun unpack(blob: ByteArray, expectedCompressed: ByteArray): PrivateIdentity? {
        if (blob.size < 4 + PUBLIC_BYTES) return null
        val size = ((blob[0].toInt() and 0xff) shl 24) or
            ((blob[1].toInt() and 0xff) shl 16) or
            ((blob[2].toInt() and 0xff) shl 8) or
            (blob[3].toInt() and 0xff)
        if (size <= 0 || blob.size != 4 + size + PUBLIC_BYTES) return null
        val pkcs8 = blob.copyOfRange(4, 4 + size)
        val public = blob.copyOfRange(4 + size, blob.size)
        return try {
            if (expectedCompressed.size != 33) return null
            val identity = PrivateKeys.fromPkcs8(pkcs8, expectedCompressed)
            if (!PrivateKeys.matches(identity)) return null
            if (!PrivateMessageCodec.uncompressedPoint(identity.publicKey.w).contentEquals(public)) {
                return null
            }
            identity
        } catch (failure: Exception) {
            null
        }
    }
}

/** 强生物识别提示；不提供设备凭据回退。 */
internal object PrivateBiometrics {
    val UNAVAILABLE: String get() = tr("此设备不支持强生物识别，私密会话不可用。")

    fun available(activity: FragmentActivity): Boolean {
        if (!PrivateKeyStore.supported()) return false
        return try {
            BiometricManager.from(activity).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG,
            ) == BiometricManager.BIOMETRIC_SUCCESS
        } catch (failure: Exception) {
            false
        }
    }

    /**
     * 展示一次强生物识别提示。成功时把**已通过认证的** Cipher 交给 [onSuccess]；
     * 任何失败（取消、错误、密钥失效）都走 [onFailure]，调用方必须保持锁定。
     */
    fun authenticate(
        activity: FragmentActivity,
        title: String,
        subtitle: String,
        cipher: Cipher,
        onSuccess: (Cipher) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        val executor = activity.mainExecutor
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val used = result.cryptoObject?.cipher
                    if (used == null) {
                        onFailure(tr("未取得可用的密钥句柄。"))
                    } else {
                        onSuccess(used)
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFailure(errString.toString())
                }

                override fun onAuthenticationFailed() {
                    // 单次识别失败不结束流程，等待用户重试。
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText(tr("取消"))
            .setConfirmationRequired(false)
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }
}
