package dev.agentwechat.litetalk.workspace

import android.content.Context
import java.util.Base64
import java.util.Locale
import org.json.JSONObject

/**
 * A saved enrollment from the QR flow. [profile] is the route the native host
 * opens (refreshable); [vault] is the exact non-secret route bytes `accept_discovered`
 * bound the Keystore slot to. A first pairing passes the same bytes for both.
 */
internal class SavedAccount(val account: String, val profile: ByteArray, val vault: ByteArray = profile)

/**
 * Pure binding codec shared by [RouteStore] and the host tests. A binding is
 * `{version:1, account, pairedProfile, accepted, routeProfile?}`; every field is
 * re-validated on read because the preferences file is plain app storage.
 */
internal object RouteBindings {
    private const val PREFIX = "account."
    private val ACCOUNT = Regex("[A-Za-z0-9_.-]{1,128}")
    const val MAX_PROFILE_BYTES = 16 * 1024
    private const val MAX_ENCODED = 32_768

    fun key(account: String): String = PREFIX + account.lowercase(Locale.ROOT)

    class Decoded(val account: String, val pairedProfile: ByteArray, val routeProfile: ByteArray)

    /** Parses one stored binding; null when anything is missing or inconsistent. */
    fun decode(storedKey: String, value: String): Decoded? {
        if (!storedKey.startsWith(PREFIX) || value.length > MAX_ENCODED * 2) return null
        val binding = runCatching { JSONObject(value) }.getOrNull() ?: return null
        if (binding.optInt("version") != 1) return null
        if (!binding.optBoolean("accepted", false)) return null
        val account = binding.optString("account", "")
        if (!ACCOUNT.matches(account)) return null
        if (storedKey != key(account)) return null
        val paired = decodeProfile(binding.optString("pairedProfile")) ?: return null
        if (accountOf(paired) != account) return null
        val route = if (binding.has("routeProfile")) {
            decodeProfile(binding.optString("routeProfile")) ?: return null
        } else {
            paired
        }
        if (accountOf(route) != account) return null
        return Decoded(account, paired, route)
    }

    /** The initial binding written by the QR flow. */
    fun encode(account: String, pairedProfile: String): String = JSONObject().put("version", 1)
        .put("account", account).put("pairedProfile", pairedProfile).put("accepted", true).toString()

    /**
     * Replaces the active route of [value] with [freshRoute]. The caller must have
     * checked that the fresh route still describes the same enrollment (the Rust
     * `direct_profiles_match` check) before calling this; a stale paired profile is
     * never replaced so the vault slot keeps its original bytes.
     */
    fun withRoute(value: String, freshRoute: ByteArray): String? {
        if (freshRoute.isEmpty() || freshRoute.size > MAX_PROFILE_BYTES) return null
        val encoded = runCatching { JSONObject(value) }.getOrNull() ?: return null
        if (encoded.optString("pairedProfile").isBlank()) return null
        // The refreshed route must belong to the same account; the caller additionally
        // checks it against the paired bytes with the Rust identity comparison.
        if (accountOf(freshRoute) != encoded.optString("account", "")) return null
        return encoded.put("version", 1).put("accepted", true)
            .put("routeProfile", Base64.getEncoder().encodeToString(freshRoute)).toString()
    }

    fun encodeProfile(profile: ByteArray): String = Base64.getEncoder().encodeToString(profile)

    fun decodeProfile(encoded: String): ByteArray? {
        if (encoded.length !in 1..MAX_ENCODED) return null
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_PROFILE_BYTES) return null
        return bytes
    }

    fun accountOf(profile: ByteArray): String? = runCatching {
        JSONObject(String(profile, Charsets.UTF_8)).getString("account")
    }.getOrNull()
}

/** Reads and updates the bindings [dev.agentwechat.litetalk.login.LoginController] writes. */
internal object RouteStore {
    private const val FILE = "discovered_routes"

    fun preferences(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun accepted(context: Context): List<SavedAccount> {
        val entries = preferences(context).all
        val accounts = ArrayList<SavedAccount>()
        for ((key, value) in entries) {
            if (value !is String) continue
            val decoded = RouteBindings.decode(key, value) ?: continue
            if (accounts.any { it.account == decoded.account }) continue
            accounts += SavedAccount(decoded.account, decoded.routeProfile, decoded.pairedProfile)
        }
        return accounts.sortedBy { it.account.lowercase(Locale.ROOT) }
    }

    /** Persists a refreshed route; false when the stored binding is gone or unreadable. */
    fun updateRoute(context: Context, account: String, freshRoute: ByteArray): SavedAccount? {
        val preferences = preferences(context)
        val key = RouteBindings.key(account)
        val value = preferences.getString(key, null) ?: return null
        val decoded = RouteBindings.decode(key, value) ?: return null
        val updated = RouteBindings.withRoute(value, freshRoute) ?: return null
        if (!preferences.edit().putString(key, updated).commit()) return null
        return SavedAccount(decoded.account, freshRoute, decoded.pairedProfile)
    }

    /** Removes the local enrollment. Returns true when nothing is left for [account]. */
    fun forget(context: Context, account: String): Boolean {
        val preferences = preferences(context)
        val key = RouteBindings.key(account)
        if (!preferences.edit().remove(key).commit()) return false
        return !preferences.contains(key)
    }
}
