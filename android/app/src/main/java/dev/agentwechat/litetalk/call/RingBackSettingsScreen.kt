package dev.agentwechat.litetalk.call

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class RingBackEntry(
    val id: String,
    val title: String,
    val singer: String,
    val ringType: Int,
    val audioUrl: String,
    val finderNonceId: String,
    val startTs: Int,
    val endTs: Int,
)

/**
 * WeChat RingBack (微信来电铃声) settings & search screen backed by Rust `mobile_feature` -> `ringback_action`
 * (`my`, `search`, `set`, `reset`, `history`, `delete_history`, `clear_history`) with clipped audio preview.
 */
@Composable
internal fun RingBackSettingsScreen(
    callFeature: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    val previewPlayer = remember(context) { CallRingbackPlayer(context) }

    var query by remember { mutableStateOf("") }
    var currentRing by remember { mutableStateOf<RingBackEntry?>(null) }
    var searchResults by remember { mutableStateOf<List<RingBackEntry>>(emptyList()) }
    var historyItems by remember { mutableStateOf<List<RingBackEntry>>(emptyList()) }
    var previewingId by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    DisposableEffect(previewPlayer) {
        onDispose { previewPlayer.close() }
    }

    suspend fun callRingBack(params: JSONObject): JSONObject = callFeature(
        JSONObject()
            .put("action", "mobile_feature")
            .put("feature", "ringback_action")
            .put("params", params),
    )

    fun parseItems(reply: JSONObject): List<RingBackEntry> {
        val rb = reply.optJSONObject("ringBack") ?: reply.optJSONObject("result")?.optJSONObject("ringBack") ?: reply
        val arr = rb.optJSONArray("items") ?: JSONArray()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("ringId").ifBlank { obj.optString("ring_id").ifBlank { obj.optString("id") } }
                if (id.isBlank()) continue
                add(
                    RingBackEntry(
                        id = id,
                        title = obj.optString("title").ifBlank { obj.optString("songName").ifBlank { "彩铃 $id" } },
                        singer = obj.optString("singer").ifBlank { obj.optString("author").ifBlank { "微信彩铃" } },
                        ringType = obj.optInt("ringType", obj.optInt("ring_type", 1)),
                        audioUrl = obj.optString("audioUrl").ifBlank { obj.optString("audio_url") },
                        finderNonceId = obj.optString("finderNonceId").ifBlank { obj.optString("finder_nonce_id") },
                        startTs = obj.optInt("startTs", obj.optInt("start_ts", 0)),
                        endTs = obj.optInt("endTs", obj.optInt("end_ts", 0)),
                    ),
                )
            }
        }
    }

    fun loadInitial() {
        scope.launch {
            loading = true
            notice = null
            runCatching {
                val myReply = callRingBack(JSONObject().put("op", "my"))
                currentRing = parseItems(myReply).firstOrNull()
                val histReply = callRingBack(JSONObject().put("op", "history"))
                historyItems = parseItems(histReply)
            }.onFailure {
                notice = it.message ?: "读取我的来电铃声失败"
            }
            loading = false
        }
    }

    fun search() {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            searchResults = emptyList()
            return
        }
        scope.launch {
            loading = true
            notice = null
            runCatching {
                val reply = callRingBack(
                    JSONObject()
                        .put("op", "search")
                        .put("query", trimmed)
                        .put("offset", 0),
                )
                searchResults = parseItems(reply)
                if (searchResults.isEmpty()) {
                    notice = "未搜索到与「$trimmed」相关的来电铃声。"
                }
            }.onFailure {
                notice = it.message ?: "搜索来电铃声失败"
            }
            loading = false
        }
    }

    fun setAsMyRing(item: RingBackEntry) {
        scope.launch {
            loading = true
            runCatching {
                val params = JSONObject()
                    .put("op", "set")
                    .put("ring_id", item.id)
                    .put("ring_type", item.ringType)
                    .put("start_ts", item.startTs)
                    .put("end_ts", item.endTs)
                if (item.finderNonceId.isNotBlank()) {
                    params.put("finder_nonce_id", item.finderNonceId)
                }
                callRingBack(params)
            }.onSuccess { reply ->
                if (reply.optString("kind") == "problem" || reply.optString("kind") == "error") {
                    notice = reply.optString("message").ifBlank { "设置铃声失败" }
                } else {
                    currentRing = item
                    notice = "已将「${item.title}」设为你的微信来电铃声。"
                }
            }.onFailure {
                notice = it.message ?: "设置铃声失败"
            }
            loading = false
        }
    }

    fun resetMyRing() {
        scope.launch {
            loading = true
            runCatching {
                callRingBack(JSONObject().put("op", "reset"))
            }.onSuccess {
                currentRing = null
                notice = "已恢复微信默认来电铃声。"
            }.onFailure {
                notice = it.message ?: "恢复默认铃声失败"
            }
            loading = false
        }
    }

    fun togglePreview(item: RingBackEntry) {
        if (previewingId == item.id) {
            previewPlayer.stopPreview { previewingId = it }
            return
        }
        if (item.audioUrl.isNotBlank()) {
            previewPlayer.startPreview(
                ringId = item.id,
                audioUrl = item.audioUrl,
                startSec = item.startTs,
                endSec = item.endTs,
                onStateChanged = { previewingId = it },
            )
            return
        }
        if (item.finderNonceId.isNotBlank()) {
            scope.launch {
                loading = true
                runCatching {
                    val reply = callRingBack(
                        JSONObject()
                            .put("op", "resolve_finder")
                            .put("ring_id", item.id)
                            .put("finder_nonce_id", item.finderNonceId),
                    )
                    val localPath = reply.optJSONObject("finderVideo")?.optString("localPath").orEmpty()
                    val resolvedUrl = parseItems(reply).firstOrNull()?.audioUrl.orEmpty()
                    val source = localPath.ifBlank { resolvedUrl }
                    if (source.isNotBlank()) {
                        previewPlayer.startPreview(
                            ringId = item.id,
                            audioUrl = source,
                            startSec = item.startTs,
                            endSec = item.endTs,
                            onStateChanged = { previewingId = it },
                        )
                    } else {
                        notice = "该铃声暂未提供可试听音频地址。"
                    }
                }.onFailure {
                    notice = it.message ?: "解析试听音频失败"
                }
                loading = false
            }
        } else {
            notice = "该铃声暂未提供在线试听地址，仍可直接设为来电铃声。"
        }
    }

    LaunchedEffect(Unit) { loadInitial() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.groupedBackground),
    ) {
        PyInlineTopBar(
            title = "来电铃声与通话",
            onBack = onBack,
            actions = {
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable { loadInitial() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PyIcons.refresh, contentDescription = "刷新", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
            },
        )

        Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
            PySearchField(
                value = query,
                onValueChange = {
                    query = it
                    if (it.isBlank()) searchResults = emptyList()
                },
                placeholder = "搜索微信来电铃声歌曲或歌手",
                onSubmit = { search() },
            )
        }

        if (loading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            notice?.let { msg ->
                item {
                    PyNotice(
                        content = msg,
                        action = PyNoticeAction("知道了", onClick = { notice = null }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item {
                PySectionHeader("当前我的来电铃声")
                PyGroupedCard {
                    val active = currentRing
                    if (active == null) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("默认微信铃声", style = type.headline, color = colors.primaryText)
                            Text("拨出语音/视频通话时已启用本地柔和回铃音，来电同步接入系统 Telecom 通话焦点。", style = type.caption, color = colors.secondaryText)
                        }
                    } else {
                        RingBackItemRow(
                            item = active,
                            isCurrent = true,
                            isPreviewing = previewingId == active.id,
                            onPreview = { togglePreview(active) },
                            onSelect = null,
                        )
                        PyRowDivider()
                        Box(modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 10.dp)) {
                            PySecondaryButton(
                                text = "恢复默认铃声",
                                onClick = { resetMyRing() },
                                enabled = !loading,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            if (searchResults.isNotEmpty()) {
                item {
                    PySectionHeader("搜索结果（${searchResults.size}）")
                    PyGroupedCard {
                        searchResults.forEachIndexed { idx, item ->
                            if (idx > 0) PyRowDivider()
                            RingBackItemRow(
                                item = item,
                                isCurrent = currentRing?.id == item.id,
                                isPreviewing = previewingId == item.id,
                                onPreview = { togglePreview(item) },
                                onSelect = { setAsMyRing(item) },
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) { PySectionHeader("历史使用过的铃声") }
                    if (historyItems.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    runCatching { callRingBack(JSONObject().put("op", "clear_history")) }
                                        .onSuccess {
                                            historyItems = emptyList()
                                            notice = "已清空历史铃声记录。"
                                        }
                                }
                            },
                        ) {
                            Text("清空", style = type.caption, color = colors.destructive)
                        }
                    }
                }
                PyGroupedCard {
                    if (historyItems.isEmpty()) {
                        PyEmptyState(
                            icon = PyIcons.music,
                            title = "暂无历史铃声",
                            description = "在上方搜索歌名或歌手后，可试听并设为微信来电铃声。",
                        )
                    } else {
                        historyItems.forEachIndexed { idx, item ->
                            if (idx > 0) PyRowDivider()
                            RingBackItemRow(
                                item = item,
                                isCurrent = currentRing?.id == item.id,
                                isPreviewing = previewingId == item.id,
                                onPreview = { togglePreview(item) },
                                onSelect = { setAsMyRing(item) },
                                onDeleteHistory = {
                                    scope.launch {
                                        runCatching {
                                            callRingBack(
                                                JSONObject()
                                                    .put("op", "delete_history")
                                                    .put("ring_id", item.id)
                                                    .put("ring_type", item.ringType),
                                            )
                                        }.onSuccess {
                                            historyItems = historyItems.filterNot { it.id == item.id }
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RingBackItemRow(
    item: RingBackEntry,
    isCurrent: Boolean,
    isPreviewing: Boolean,
    onPreview: () -> Unit,
    onSelect: (() -> Unit)?,
    onDeleteHistory: (() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isPreviewing) colors.accent else colors.groupedBackground)
                .clickable(onClick = onPreview),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isPreviewing) PyIcons.pause else PyIcons.play,
                contentDescription = if (isPreviewing) "停止试听" else "试听",
                tint = if (isPreviewing) androidx.compose.ui.graphics.Color.White else colors.accent,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.title, style = type.body, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val clipInfo = if (item.endTs > item.startTs) " · ${item.startTs}s–${item.endTs}s" else ""
            Text("${item.singer}$clipInfo", style = type.caption, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (isCurrent) {
            Icon(PyIcons.check, contentDescription = "当前使用", tint = colors.accent, modifier = Modifier.size(18.dp))
        } else if (onSelect != null) {
            TextButton(onClick = onSelect) {
                Text("设为铃声", style = type.footnote, color = colors.accent)
            }
        }
        if (onDeleteHistory != null) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onDeleteHistory),
                contentAlignment = Alignment.Center,
            ) {
                Icon(PyIcons.delete, contentDescription = "移除记录", tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
            }
        }
    }
}
