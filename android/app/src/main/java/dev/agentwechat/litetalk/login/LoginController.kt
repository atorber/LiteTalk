package dev.agentwechat.litetalk.login

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.native.RustSession
import dev.agentwechat.litetalk.workspace.AccountLogoutJournal
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

internal sealed interface LoginState {
    data object Idle : LoginState
    data object Preparing : LoginState
    data class Waiting(val qr: Bitmap, val seconds: Int) : LoginState
    data class Scanned(val seconds: Int) : LoginState
    data object Discovering : LoginState
    data class Discovered(val account: String) : LoginState
    data class Accepting(val account: String) : LoginState
    data class Accepted(val account: String) : LoginState
    data class Cancelled(val background: Boolean) : LoginState
    data object Expired : LoginState
    data class Failed(val message: String) : LoginState
}

/** Foreground-only enrollment. Raw responses and credentials never enter UI state or logs. */
internal class LoginController(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var operation: Job? = null
    private var owner: Owner? = null
    private var generation = 0L
    private var foreground = false
    var state: LoginState by mutableStateOf(LoginState.Idle)
        private set

    fun setForeground(value: Boolean) {
        foreground = value
        if (!value) cancel(background = true)
    }

    fun start() {
        if (!foreground || operation?.isActive == true) return
        retire()
        val ticket = generation
        state = LoginState.Preparing
        operation = scope.launch {
            var pending: Owner? = null
            var countdown: Job? = null
            var keepForConfirmation = false
            try {
                val installation = withContext(Dispatchers.IO) { installationID(app) }
                val current = withTimeout(60_000) {
                    Owner(RustSession.discover(installation)).also { pending = it }
                }
                ensureActive()
                if (generation != ticket || !foreground) return@launch
                owner = current
                val challenge = checked(boundedCall(current, request("begin").put("qr_refreshes", 0), 60_000))
                require(challenge.getString("kind") == "challenge")
                require(challenge.getInt("qrRefreshesRemaining") == 0)
                val scan = challenge.getInt("qrScanSeconds").also { require(it in 1..240) }
                val approval = challenge.getInt("qrApprovalSeconds").also { require(it in scan..900) }
                val qr = withContext(Dispatchers.Default) { decodeQR(challenge) }
                var deadline = SystemClock.elapsedRealtime() + scan * 1_000L
                val hardDeadline = SystemClock.elapsedRealtime() + approval * 1_000L
                var scanned = false
                state = LoginState.Waiting(qr, scan)
                countdown = launch {
                    while (true) {
                        delay(1_000)
                        val left = ((deadline - SystemClock.elapsedRealtime() + 999) / 1_000).toInt()
                        if (left <= 0) {
                            state = LoginState.Expired
                            withContext(Dispatchers.IO) { current.close() }
                            break
                        }
                        state = if (scanned) LoginState.Scanned(left) else LoginState.Waiting(qr, left)
                    }
                }
                while (true) {
                    ensureActive()
                    val now = SystemClock.elapsedRealtime()
                    if (now >= deadline || now >= hardDeadline) throw ExpiredLogin()
                    // Poll no faster than once a second, even when the server replies immediately.
                    delay(1_000)
                    val reply = checked(boundedCall(current, request("poll"), 45_000))
                    ensureActive()
                    // A native reply can arrive after the countdown has closed the owner.
                    // Do not resurrect an expired QR or begin the discovery exchange then.
                    if (state == LoginState.Expired || SystemClock.elapsedRealtime() >= deadline ||
                        SystemClock.elapsedRealtime() >= hardDeadline) throw ExpiredLogin()
                    when (reply.getString("kind")) {
                        "waiting", "scanned" -> {
                            val isScanned = reply.getString("kind") == "scanned"
                            require(!scanned || isScanned)
                            val seconds = reply.getInt("pairingSeconds").also { require(it in 1..900) }
                            val serverDeadline = SystemClock.elapsedRealtime() + seconds * 1_000L
                            deadline = if (isScanned && !scanned) minOf(serverDeadline, hardDeadline)
                                else minOf(deadline, serverDeadline, hardDeadline)
                            scanned = isScanned
                            val left = ((deadline - SystemClock.elapsedRealtime()) / 1_000).toInt()
                            if (left <= 0) throw ExpiredLogin()
                            state = if (scanned) LoginState.Scanned(left) else LoginState.Waiting(qr, left)
                        }
                        "approved" -> {
                            countdown?.cancel()
                            countdown = null
                            state = LoginState.Discovering
                            // In discovery mode finish only stages the verified account; it does not save credentials.
                            val found = checked(boundedCall(current, request("finish"), 60_000))
                            require(found.getString("kind") == "discovered")
                            val account = found.getString("account")
                            require(account.matches(Regex("[A-Za-z0-9_.-]{1,128}")))
                            val encodedProfile = found.getString("pairedProfile")
                            require(encodedProfile.length in 1..32_768)
                            val profile = Base64.decode(encodedProfile, Base64.DEFAULT)
                            require(profile.size in 1..16_384)
                            require(JSONObject(String(profile, Charsets.UTF_8)).getString("account") == account)
                            current.profile = encodedProfile
                            ensureActive()
                            state = LoginState.Discovered(account)
                            keepForConfirmation = true
                            break
                        }
                        else -> error("Unexpected pairing state")
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (generation == ticket) state = LoginState.Expired
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ExpiredLogin) {
                if (generation == ticket) state = LoginState.Expired
            } catch (failure: LoginFailure) {
                if (generation == ticket && state != LoginState.Expired) state = failure.state
            } catch (_: Exception) {
                if (generation == ticket && state != LoginState.Expired) {
                    state = LoginState.Failed(tr("无法完成扫码登录，请检查网络后重新获取二维码。"))
                }
            } finally {
                countdown?.cancel()
                if (!keepForConfirmation) {
                    if (owner === pending) owner = null
                    withContext(NonCancellable + Dispatchers.IO) { pending?.close() }
                }
            }
        }
    }

    /** Called exclusively by the explicit confirmation button. Never invoked by polling. */
    fun accept() {
        if (!foreground || operation?.isActive == true) return
        val account = (state as? LoginState.Discovered)?.account ?: return
        val pending = owner ?: return
        val ticket = generation
        state = LoginState.Accepting(account)
        operation = scope.launch {
            try {
                // Persist the non-secret binding before the only credential-writing operation.
                // Keep a pending record on uncertain completion, rather than silently overwriting it.
                withContext(Dispatchers.IO) { saveBinding(account, requireNotNull(pending.profile), false) }
                ensureActive()
                val reply = checked(boundedCall(pending, request("accept_discovered").put("account", account), 30_000))
                require(reply.getString("kind") == "connected" && reply.getString("account") == account)
                withContext(Dispatchers.IO) { saveBinding(account, requireNotNull(pending.profile), true) }
                // The QR flow re-approved this account: the earlier logout record no longer
                // blocks restoration and nothing from that intent is ever submitted again.
                withContext(Dispatchers.IO) { AccountLogoutJournal.open(app, account).clearAfterReapproval() }
                ensureActive()
                if (generation == ticket) state = LoginState.Accepted(account)
            } catch (_: TimeoutCancellationException) {
                if (generation == ticket) state = LoginState.Failed(tr("确认未完成，请重新扫码核对本机授权状态。"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LoginFailure) {
                if (generation == ticket) state = failure.state
            } catch (_: Exception) {
                if (generation == ticket) state = LoginState.Failed(tr("无法保存账号，请重新扫码。"))
            } finally {
                if (owner === pending) owner = null
                withContext(NonCancellable + Dispatchers.IO) { pending.close() }
            }
        }
    }

    fun cancel(background: Boolean = false) {
        val active = owner != null || operation?.isActive == true
        retire()
        if (active || state is LoginState.Discovered) state = LoginState.Cancelled(background)
    }

    fun dispose() {
        cancel()
        scope.cancel()
    }

    private fun retire() {
        generation++
        operation?.cancel()
        operation = null
        val previous = owner
        owner = null
        // close also interrupts in-flight native polling. It must never block the UI thread.
        if (previous != null) scope.launch(NonCancellable + Dispatchers.IO) { previous.close() }
    }

    private class Owner(val session: RustSession) {
        private val closed = AtomicBoolean(false)
        var profile: String? = null
        fun close() { if (closed.compareAndSet(false, true)) session.close() }
    }

    private suspend fun boundedCall(owner: Owner, input: JSONObject, milliseconds: Long): JSONObject = coroutineScope {
        // JNI calls are blocking: a coroutine timeout alone cannot interrupt their socket read.
        val watchdog = launch(Dispatchers.IO) {
            delay(milliseconds)
            owner.close()
        }
        try {
            withTimeout(milliseconds) { owner.session.call(input) }
        } finally {
            watchdog.cancel()
        }
    }

    private fun saveBinding(account: String, profile: String, accepted: Boolean) {
        val preferences = app.getSharedPreferences("discovered_routes", Context.MODE_PRIVATE)
        val key = "account.${account.lowercase(java.util.Locale.ROOT)}"
        if (!accepted && preferences.contains(key)) {
            // A logged-out account keeps its binding until it is removed; a fresh QR
            // approval of that same account is the way back in, so only a live
            // (record-free) enrollment refuses to be paired twice.
            val signedOut = runCatching { AccountLogoutJournal.open(app, account).load() != null }.getOrDefault(false)
            if (!signedOut) {
                throw LoginFailure(LoginState.Failed(tr("此账号已有本机授权记录，请返回已保存账号恢复连接。")))
            }
        }
        val binding = JSONObject().put("version", 1).put("account", account)
            .put("pairedProfile", profile).put("accepted", accepted)
        check(preferences.edit().putString(key, binding.toString()).commit())
    }

    private class ExpiredLogin : Exception()
    private class LoginFailure(val state: LoginState) : Exception()

    private fun checked(reply: JSONObject): JSONObject {
        if (reply.optString("kind") == "error") {
            val state = when (reply.optString("error")) {
                "expired" -> LoginState.Expired
                "cancelled" -> LoginState.Cancelled(false)
                "rejected" -> LoginState.Failed(tr("微信已拒绝此次扫码授权，可以重新获取二维码。"))
                "account_mismatch" -> LoginState.Failed(tr("账号校验未通过，请重新扫码。"))
                else -> LoginState.Failed(tr("登录暂时不可用，请检查网络和本机安全存储后重试。"))
            }
            throw LoginFailure(state)
        }
        return reply
    }

    private fun request(action: String) = JSONObject().put("action", action)

    private fun decodeQR(reply: JSONObject): Bitmap {
        val values = reply.getJSONArray("qr")
        require(values.length() in 1..192 * 1024)
        val bytes = ByteArray(values.length()) { index ->
            values.getInt(index).also { require(it in 0..255) }.toByte()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048)
        return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }
}

/** UUID only; authorization material remains in the Rust host's secure storage. */
internal fun installationID(context: Context): ByteArray {
    val preferences = context.getSharedPreferences("installation", Context.MODE_PRIVATE)
    val saved = preferences.getString("uuid", null)
    val id = if (saved != null) UUID.fromString(saved) else UUID.randomUUID().also {
        check(preferences.edit().putString("uuid", it.toString()).commit())
    }
    return ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
}
