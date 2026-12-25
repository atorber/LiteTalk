package dev.agentwechat.litetalk

import android.app.Application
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
}