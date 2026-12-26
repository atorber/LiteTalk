package dev.agentwechat.litetalk.moments

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.security.KeystoreAesGcmBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

internal data class ArchivedMomentRecord(
    val id: String,
    val publisher: String,
    val author: String,
    val createdAt: Long,
    val content: String,
    val location: String,
    val shareTitle: String,
    val shareSource: String,
    val mediaCount: Int,
    val deletedRemotely: Boolean,
    val retainedAt: Long,
)

internal data class MomentsAlbumProfile(
    val coverCaption: String = "",
    val bgmTitle: String = "",
    val collapseMarketingFeeds: Boolean = true,
)

/**
 * Android Keystore AES-256-GCM sealed Moments local retained archive (aligned with iOS Keychain-sealed SQLite archive).
 * Retains viewed timeline posts on-device so remotely deleted posts and "On This Day" shared memories remain accessible.
 */
internal object MomentsSealedArchive {
    private const val ALIAS = "litetalk.moments.archive.v1"
    private const val PREFS = "litetalk.moments.archive.store.v1"
    private const val MAX_RECORDS = 500

    private val box = KeystoreAesGcmBox(ALIAS)

    private fun entryKey(account: String): String =
        "archive_${account.trim().hashCode().toUInt().toString(16)}"

    private fun profileKey(account: String): String =
        "album_profile_${account.trim().hashCode().toUInt().toString(16)}"

    fun retainPosts(context: Context, account: String, posts: List<MomentPost>) {
        if (account.isBlank() || posts.isEmpty()) return
        val existing = loadAll(context, account).associateBy { it.id }.toMutableMap()
        val now = System.currentTimeMillis() / 1000L
        posts.forEach { post ->
            val prev = existing[post.id]
            existing[post.id] = ArchivedMomentRecord(
                id = post.id,
                publisher = post.publisher,
                author = post.author,
                createdAt = post.createdAt,
                content = post.content.ifBlank { prev?.content.orEmpty() },
                location = post.location.ifBlank { prev?.location.orEmpty() },
                shareTitle = post.shareTitle.ifBlank { prev?.shareTitle.orEmpty() },
                shareSource = post.shareSource.ifBlank { prev?.shareSource.orEmpty() },
                mediaCount = maxOf(post.mediaCount, prev?.mediaCount ?: 0),
                deletedRemotely = post.deleted || (prev?.deletedRemotely == true),
                retainedAt = prev?.retainedAt ?: now,
            )
        }
        val ordered = existing.values
            .sortedByDescending { it.createdAt }
            .take(MAX_RECORDS)
        saveRecords(context, account, ordered)
    }

    fun markDeleted(context: Context, account: String, postId: String) {
        if (account.isBlank() || postId.isBlank()) return
        val current = loadAll(context, account)
        val updated = current.map { if (it.id == postId) it.copy(deletedRemotely = true) else it }
        saveRecords(context, account, updated)
    }

    fun loadAll(context: Context, account: String): List<ArchivedMomentRecord> {
        if (account.isBlank()) return emptyList()
        val raw = box.load(context, PREFS, entryKey(account)) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(String(raw, Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isBlank()) continue
                    add(
                        ArchivedMomentRecord(
                            id = id,
                            publisher = o.optString("publisher"),
                            author = o.optString("author").ifBlank { o.optString("publisher") },
                            createdAt = o.optLong("createdAt", 0L),
                            content = o.optString("content"),
                            location = o.optString("location"),
                            shareTitle = o.optString("shareTitle"),
                            shareSource = o.optString("shareSource"),
                            mediaCount = o.optInt("mediaCount", 0),
                            deletedRemotely = o.optBoolean("deletedRemotely", false),
                            retainedAt = o.optLong("retainedAt", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun clear(context: Context, account: String) {
        if (account.isBlank()) return
        box.remove(context, PREFS, entryKey(account))
    }

    fun isSameMonthDayEarlierYear(createdAtSec: Long, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (createdAtSec <= 0L) return false
        val postCal = Calendar.getInstance().apply { timeInMillis = createdAtSec * 1000L }
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        return postCal.get(Calendar.MONTH) == nowCal.get(Calendar.MONTH) &&
            postCal.get(Calendar.DAY_OF_MONTH) == nowCal.get(Calendar.DAY_OF_MONTH) &&
            postCal.get(Calendar.YEAR) < nowCal.get(Calendar.YEAR)
    }

    fun loadAlbumProfile(context: Context, account: String): MomentsAlbumProfile {
        if (account.isBlank()) return MomentsAlbumProfile()
        val raw = box.load(context, PREFS, profileKey(account)) ?: return MomentsAlbumProfile()
        return runCatching {
            val o = JSONObject(String(raw, Charsets.UTF_8))
            MomentsAlbumProfile(
                coverCaption = o.optString("coverCaption"),
                bgmTitle = o.optString("bgmTitle"),
                collapseMarketingFeeds = o.optBoolean("collapseMarketingFeeds", true),
            )
        }.getOrDefault(MomentsAlbumProfile())
    }

    fun saveAlbumProfile(context: Context, account: String, profile: MomentsAlbumProfile) {
        if (account.isBlank()) return
        val json = JSONObject()
            .put("coverCaption", profile.coverCaption.trim())
            .put("bgmTitle", profile.bgmTitle.trim())
            .put("collapseMarketingFeeds", profile.collapseMarketingFeeds)
            .toString()
        box.save(context, PREFS, profileKey(account), json.toByteArray(Charsets.UTF_8))
    }

    private fun saveRecords(context: Context, account: String, records: List<ArchivedMomentRecord>) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("publisher", r.publisher)
                    .put("author", r.author)
                    .put("createdAt", r.createdAt)
                    .put("content", r.content)
                    .put("location", r.location)
                    .put("shareTitle", r.shareTitle)
                    .put("shareSource", r.shareSource)
                    .put("mediaCount", r.mediaCount)
                    .put("deletedRemotely", r.deletedRemotely)
                    .put("retainedAt", r.retainedAt),
            )
        }
        box.save(context, PREFS, entryKey(account), arr.toString().toByteArray(Charsets.UTF_8))
    }
}

private enum class ArchiveFilter(val label: String) {
    ALL("全部留存"),
    DELETED("已删留存"),
    MEMORIES("共同回忆"),
}

@Composable
internal fun MomentsArchiveScreen(
    account: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var records by remember(account) { mutableStateOf<List<ArchivedMomentRecord>>(emptyList()) }
    var filter by remember { mutableStateOf(ArchiveFilter.ALL) }
    var query by remember { mutableStateOf("") }
    var albumProfile by remember(account) { mutableStateOf(MomentsAlbumProfile()) }
    var coverCaption by remember(account) { mutableStateOf("") }
    var bgmTitle by remember(account) { mutableStateOf("") }
    var savedBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(account) {
        val loaded = withContext(Dispatchers.IO) { MomentsSealedArchive.loadAll(context, account) }
        val profile = withContext(Dispatchers.IO) { MomentsSealedArchive.loadAlbumProfile(context, account) }
        records = loaded
        albumProfile = profile
        coverCaption = profile.coverCaption
        bgmTitle = profile.bgmTitle
    }

    val filtered = remember(records, filter, query) {
        val q = query.trim().lowercase()
        records.filter { rec ->
            val modeOk = when (filter) {
                ArchiveFilter.ALL -> true
                ArchiveFilter.DELETED -> rec.deletedRemotely
                ArchiveFilter.MEMORIES -> MomentsSealedArchive.isSameMonthDayEarlierYear(rec.createdAt)
            }
            val queryOk = q.isEmpty() ||
                rec.author.lowercase().contains(q) ||
                rec.content.lowercase().contains(q) ||
                rec.shareTitle.lowercase().contains(q) ||
                rec.location.lowercase().contains(q)
            modeOk && queryOk
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.groupedBackground),
    ) {
        PyInlineTopBar(
            title = "加密留存归档与相册",
            onBack = onBack,
            actions = {
                if (records.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                MomentsSealedArchive.clear(context, account)
                            }
                            records = emptyList()
                            savedBanner = "已清空本机加密留存归档。"
                        },
                    ) {
                        Text("清空", style = type.caption, color = colors.destructive)
                    }
                }
            },
        )

        Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索留存动态作者、正文或位置",
                onSubmit = {},
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ArchiveFilter.entries.forEach { tab ->
                    PyFilterPill(
                        label = tab.label,
                        selected = filter == tab,
                        onClick = { filter = tab },
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                PySectionHeader("相册封面、BGM 与营销折叠偏好")
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = coverCaption,
                            onValueChange = { coverCaption = it.take(40) },
                            label = { Text("相册封面签名 / 主题") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = bgmTitle,
                            onValueChange = { bgmTitle = it.take(60) },
                            label = { Text("相册背景音乐（BGM 名称或链接）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    albumProfile = albumProfile.copy(collapseMarketingFeeds = !albumProfile.collapseMarketingFeeds)
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (albumProfile.collapseMarketingFeeds) "已开启：自动折叠营销推广动态" else "已关闭：展开全部推广动态",
                                style = type.footnote,
                                color = colors.secondaryText,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(PyIcons.check, contentDescription = null, tint = if (albumProfile.collapseMarketingFeeds) colors.accent else colors.tertiaryText, modifier = Modifier.size(16.dp))
                        }
                        PyPrimaryButton(
                            text = "加密保存到本机",
                            onClick = {
                                val next = albumProfile.copy(coverCaption = coverCaption, bgmTitle = bgmTitle)
                                albumProfile = next
                                scope.launch(Dispatchers.IO) {
                                    MomentsSealedArchive.saveAlbumProfile(context, account, next)
                                }
                                savedBanner = "相册封面、BGM 与折叠设置已通过 Keystore AES-GCM 密封保存。"
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        savedBanner?.let {
                            Text(it, style = type.caption, color = colors.accent)
                        }
                    }
                }
            }

            item {
                PySectionHeader("Keystore 加密留存记录（${filtered.size}/${records.size}）")
            }

            if (filtered.isEmpty()) {
                item {
                    PyGroupedCard {
                        PyEmptyState(
                            icon = PyIcons.lock,
                            title = if (filter == ArchiveFilter.MEMORIES) "今天暂无往年今日回忆" else "暂无匹配的留存动态",
                            description = "浏览朋友圈时会自动使用 Android Keystore AES-256-GCM 加密留存，好友后续删除的动态也会保留在此。",
                        )
                    }
                }
            } else {
                items(filtered, key = { it.id }) { rec ->
                    PyGroupedCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(rec.author, style = type.headline, color = colors.primaryText, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (rec.deletedRemotely) {
                                    Text("已删留存", style = type.caption, color = colors.destructive)
                                }
                            }
                            if (rec.content.isNotBlank()) {
                                Text(rec.content, style = type.body, color = colors.primaryText)
                            }
                            if (rec.shareTitle.isNotBlank()) {
                                Text(
                                    "分享：${rec.shareTitle}" + rec.shareSource.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                                    style = type.footnote,
                                    color = colors.accent,
                                )
                            }
                            val timeStr = if (rec.createdAt > 0L) {
                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(rec.createdAt * 1000L))
                            } else {
                                ""
                            }
                            val meta = listOfNotNull(
                                timeStr.takeIf { it.isNotBlank() },
                                rec.location.takeIf { it.isNotBlank() },
                                if (rec.mediaCount > 0) "${rec.mediaCount} 个媒体" else null,
                            ).joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(meta, style = type.caption, color = colors.secondaryText)
                            }
                        }
                    }
                }
            }
        }
    }
}
