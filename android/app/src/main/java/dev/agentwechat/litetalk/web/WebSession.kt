package dev.agentwechat.litetalk.web

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase

/**
 * Android keeps one WebView data directory for the whole app, so an account switch clears the previous
 * account's cookies and storage before the new account's page opens (iOS keeps one data store per account).
 */
internal object WebSession {
    private const val PREFS = "web-session.v1"
    private const val KEY = "account"

    @SuppressLint("ApplySharedPref")
    fun ensureAccount(context: Context, account: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getString(KEY, null)
        if (last == account) return
        if (last != null) clear()
        prefs.edit().putString(KEY, account).apply()
    }

    @SuppressLint("ApplySharedPref")
    fun clear() {
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        @Suppress("DEPRECATION")
        WebViewDatabase.getInstance(null).clearHttpAuthUsernamePassword()
    }
}
