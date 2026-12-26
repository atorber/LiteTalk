package dev.agentwechat.litetalk

import android.app.Application
import android.content.ComponentCallbacks2
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImageCache
import dev.agentwechat.litetalk.mediacache.MediaCacheAndroid
import dev.agentwechat.litetalk.notifications.NotificationCenter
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
        NotificationCenter.ensureChannels(this)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        BoundedRemoteImageCache.clear()
        MediaCacheAndroid.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            BoundedRemoteImageCache.trimToBytes(BoundedRemoteImageCache.DEFAULT_MAX_MEMORY_BYTES / 4)
            MediaCacheAndroid.onTrimMemory(level)
        }
    }
}
