package dev.agentwechat.litetalk

import android.app.Application
import dev.agentwechat.litetalk.mediacache.MediaCacheAndroid
import dev.agentwechat.litetalk.security.AndroidKeystoreVault

/**
 * Gives the Keystore vault the application context before any network or
 * session object exists. Without it the vault reports "unavailable" and the
 * Rust core correctly refuses to remember credentials.
 */
class LiteTalkApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AndroidKeystoreVault.install(this)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        MediaCacheAndroid.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MediaCacheAndroid.onTrimMemory(level)
    }
}