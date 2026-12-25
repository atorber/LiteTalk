package dev.agentwechat.litetalk.workspace

import android.content.Context
import android.util.Base64
import java.util.Locale
import org.json.JSONObject

/**
 * A saved enrollment from the QR flow. [profile] is the same non-secret route
 * the native host accepted; a fresh pairing binds the Keystore slot to exactly
 * these bytes, so a first reopen passes them as both route and vault binding.
 */
internal class SavedAccount(val account: String, val profile: ByteArray) {
    val vault: ByteArray get() = profile
}

/** Reads the bindings [dev.agentwechat.litetalk.login.LoginController] writes. */
internal object RouteStore {
    private const val FILE = "discovered_routes"
    private const val PREFIX = "account."
    private val ACCOUNT = Regex("[A-Za-z0-9_.-]{1,128}")

    fun accepted(context: Context): List<SavedAccount> {
        val entries = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).all
        val accounts = ArrayList<SavedAccount>()
        for ((key, value) in entries) {
            if (!key.startsWith(PREFIX) || value !is String) continue
            val binding = runCatching { JSONObject(value) }.getOrNull() ?: continue
            if (binding.optInt("version") != 1) continue
            if (!binding.optBoolean("accepted", false)) continue
            val account = binding.optString("account", "")
            if (!ACCOUNT.matches(account)) continue
            if (key != PREFIX + account.lowercase(Locale.ROOT)) continue
            val encoded = binding.optString("pairedProfile")
            if (encoded.length !in 1..32_768) continue
            val profile = runCatching {
                Base64.decode(encoded, Base64.DEFAULT)
            }.getOrNull() ?: continue
            if (profile.isEmpty() || profile.size > 16 * 1024) continue
            val routeAccount = runCatching {
                JSONObject(String(profile, Charsets.UTF_8)).getString("account")
            }.getOrNull()
            if (routeAccount != account) continue
            if (accounts.any { it.account == account }) continue
            accounts += SavedAccount(account, profile)
        }
        return accounts.sortedBy { it.account.lowercase(Locale.ROOT) }
    }
}
