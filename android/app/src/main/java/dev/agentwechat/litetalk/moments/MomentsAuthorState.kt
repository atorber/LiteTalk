package dev.agentwechat.litetalk.moments

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.math.BigInteger
import kotlin.coroutines.coroutineContext
import dev.agentwechat.litetalk.i18n.tr

internal data class MomentsAuthorPage(
    val posts: List<MomentPost>, val more: Boolean, val next: String,
    val md5: String, val tips: String, val unchanged: Boolean,
) {
    companion object {
        fun parse(reply: JSONObject, account: String, username: String): MomentsAuthorPage {
            checkMomentsReply(reply, account, "moments_user_page")
            require(reply.getString("account") == account && reply.getString("username") == username) { tr("作者朋友圈响应不匹配。") }
            val page = reply.getJSONObject("momentsUserPage")
            require(page.getString("username") == username) { tr("作者朋友圈响应不匹配。") }
            val array = page.getJSONArray("posts")
            require(array.length() <= 500)
            val posts = List(array.length()) { parseMoment(array.getJSONObject(it)) }
            require(posts.all { it.publisher == username } && posts.map { it.id }.distinct().size == posts.size) { tr("作者朋友圈包含其他作者或重复动态。") }
            val next = page.getString("nextMaxId")
            require(next.toULongOrNull()?.toString() == next) { tr("作者朋友圈游标无效。") }
            val md5 = page.getString("md5")
            require(md5.toByteArray(Charsets.UTF_8).size <= 4096)
            val tips = if (page.isNull("retTips")) "" else page.getString("retTips")
            require(tips.length <= 16384)
            val unchanged = page.getBoolean("unchanged")
            require(!unchanged || posts.isEmpty()) { tr("未变化响应包含意外动态。") }
            return MomentsAuthorPage(posts, page.getBoolean("canLoadMore"), next, md5, tips, unchanged)
        }
    }
}

/** Explicit user-page cursors never read or overwrite the main feed's native cursor. */
internal class MomentsAuthorState(private val account: String, val username: String, val title: String) {
    var posts by mutableStateOf<List<MomentPost>>(emptyList()); private set
    var more by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var refreshing by mutableStateOf(false); private set
    var loadingMore by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var tips by mutableStateOf(""); private set
    var limited by mutableStateOf(false); private set
    var blocked by mutableStateOf(false); private set
    /** 最近一次失败的读取类型："refresh"（重新读取头部）或 "more"（续页）。 */
    var failedMode by mutableStateOf<String?>(null); private set
    var lastAutoCursor by mutableStateOf<String?>(null); private set
    private var next = "0"
    private var md5 = ""
    private var loaded = false
    private val visited = mutableSetOf<String>()
    private var token = 0L
    private var job: Job? = null
    private var active = true

    /** 下一次续页游标的身份；作者页只用自己的 next/md5，与首页窗口互不相干。 */
    val autoCursor: String get() = next

    fun cancel() {
        token++; job?.cancel(); job = null
        busy = false; refreshing = false; loadingMore = false
    }
    fun setActive(value: Boolean) { active = value; if (!value) cancel() }

    fun load(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject, append: Boolean = false): Boolean {
        if (!active || busy || (append && (!more || blocked || limited))) return false
        val request = ++token
        val cursor = if (append) next else "0"
        // Rust expects a JSON u64 number, not a quoted string or floating-point value.
        val payload = JSONObject().put("action", "moments_user_page").put("username", username)
            .put("maxId", BigInteger(cursor)).put("md5", if (append || blocked) "" else md5)
        busy = true; error = null
        refreshing = !append && loaded
        loadingMore = append
        failedMode = null
        if (!append) lastAutoCursor = null
        job = scope.launch {
            try {
                val reply = call(payload)
                coroutineContext.ensureActive()
                if (!active || token != request) return@launch
                val page = MomentsAuthorPage.parse(reply, account, username)
                if (page.unchanged) {
                    require(!append && loaded) { tr("尚无作者列表，无法应用未变化响应，请重试刷新。") }
                    tips = page.tips
                    return@launch // Keep the older next cursor/more flag, just like Swift.
                }
                val advancing = !page.more || (page.next != "0" && page.next != cursor && (!append || page.next !in visited))
                require(advancing) { tr("作者分页游标未推进或重复，请刷新。") }
                if (append) {
                    val merged = posts.associateBy { it.id }.toMutableMap()
                    page.posts.forEach { merged[it.id] = it }
                    val ordered = merged.values.sortedByDescending { it.id.toULong() }
                    posts = ordered.take(500)
                    limited = ordered.size >= 500
                    visited.add(page.next)
                    next = page.next; md5 = page.md5; more = page.more; tips = page.tips
                    loaded = true; blocked = false
                } else {
                    // 刷新只替换头部：已经翻过的旧页原样保留，并且继续沿用旧的 next/md5 游标。
                    val merged = mergeRefreshedPage(
                        existing = posts,
                        incoming = page.posts,
                        id = { it.id },
                        existingNext = next.takeIf { more },
                        incomingNext = page.next.takeIf { page.more },
                    )
                    val ordered = merged.items.sortedByDescending { it.id.toULong() }
                    posts = ordered.take(500)
                    limited = ordered.size >= 500
                    tips = page.tips
                    loaded = true; blocked = false
                    if (!merged.keptTail) {
                        visited.clear()
                        visited.add(page.next)
                        next = page.next; md5 = page.md5; more = page.more
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (token == request && active) {
                    error = failure.message ?: tr("作者朋友圈读取失败。")
                    blocked = true
                    failedMode = if (append) "more" else "refresh"
                }
            } finally {
                if (token == request) { busy = false; refreshing = false; loadingMore = false; job = null }
            }
        }
        return true
    }

    fun autoLoadGate(nearEnd: Boolean): AutoLoadGate = AutoLoadGate(
        hasMore = more && !blocked && !limited,
        cursor = autoCursor,
        loading = busy,
        error = error,
        nearEnd = nearEnd,
        inFlight = busy,
        lastAutoCursor = lastAutoCursor,
    )

    /** 滚到接近末尾时自动续页；同一个游标只会自动请求一次，失败后交给人工重试。 */
    fun autoLoadMore(nearEnd: Boolean, scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject): Boolean {
        val gate = autoLoadGate(nearEnd)
        if (!shouldTriggerAutoLoad(gate)) return false
        lastAutoCursor = gate.cursor
        return load(scope, call, append = true)
    }
}
