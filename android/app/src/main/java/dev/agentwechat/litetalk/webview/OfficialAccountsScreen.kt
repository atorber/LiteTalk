package dev.agentwechat.litetalk.webview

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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class BizAccountItem(
    val username: String,
    val nickname: String,
    val signature: String,
    val followed: Boolean = false,
)

internal data class BizArticleItem(
    val title: String,
    val digest: String,
    val url: String,
    val publishTime: String,
)

internal data class BizMenuItem(
    val id: Int,
    val name: String,
    val key: String,
    val url: String?,
)

/**
 * Official Accounts Hub & BizProfileV2 reader (aligned with iOS `OfficialAccountsHub` & `OfficialAccountsAndSearchPanels`).
 */
@Composable
internal fun OfficialAccountsScreen(
    call: suspend (JSONObject) -> JSONObject,
    onOpenUrl: (url: String, title: String?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialBizUsername: String? = null,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var selectedBiz by remember(initialBizUsername) { mutableStateOf(initialBizUsername) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<BizAccountItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    BackHandler {
        if (selectedBiz != null && initialBizUsername == null) {
            selectedBiz = null
        } else {
            onBack()
        }
    }

    val activeBiz = selectedBiz
    if (activeBiz != null) {
        BizProfileDetailScreen(
            bizUsername = activeBiz,
            call = call,
            onOpenUrl = onOpenUrl,
            onBack = {
                if (initialBizUsername != null) onBack() else selectedBiz = null
            },
            modifier = modifier,
        )
        return
    }

    fun searchAccounts() {
        val q = query.trim()
        if (q.isEmpty()) return
        scope.launch {
            searching = true
            error = null
            runCatching {
                val reply = call(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "biz_search")
                        .put("params", JSONObject().put("query", q).put("offset", 0)),
                )
                if (reply.optString("kind") == "error") {
                    error = reply.optString("message").ifBlank { "搜索公众号失败" }
                } else {
                    val data = reply.optJSONObject("result") ?: reply
                    val arr = data.optJSONArray("accounts")
                        ?: data.optJSONArray("items")
                        ?: data.optJSONArray("list")
                        ?: JSONArray()
                    val parsed = buildList {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val user = obj.optString("username").ifBlank { obj.optString("user_name") }
                            if (user.isBlank()) continue
                            add(
                                BizAccountItem(
                                    username = user,
                                    nickname = obj.optString("nickname").ifBlank { obj.optString("title").ifBlank { user } },
                                    signature = obj.optString("signature").ifBlank { obj.optString("desc") },
                                    followed = obj.optBoolean("followed", false),
                                ),
                            )
                        }
                    }
                    results = parsed
                }
            }.onFailure { error = it.message ?: "网络请求失败" }
            searching = false
        }
    }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = "公众号", onBack = onBack)
        PyRowDivider()
        Column(Modifier.padding(horizontal = PyDim.pagePadding, vertical = 10.dp)) {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索公众号名称或 gh_ 账号",
                onSubmit = { searchAccounts() },
            )
            if (query.trim().startsWith("gh_")) {
                Spacer(Modifier.height(8.dp))
                PySecondaryButton(
                    text = "直接打开 ${query.trim()}",
                    onClick = { selectedBiz = query.trim() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        error?.let {
            Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }
        if (searching) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(26.dp))
            }
        } else if (results.isEmpty()) {
            PyEmptyState(
                icon = PyIcons.officialAccount,
                title = "公众号聚合",
                description = "搜索公众号名称或直接输入 gh_ 原始 ID 查看历史文章与菜单，文章将通过内置 GetA8Key 鉴权浏览器打开。",
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            ) {
                item {
                    PyGroupedCard {
                        results.forEachIndexed { idx, acc ->
                            if (idx > 0) PyRowDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectedBiz = acc.username }
                                    .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                PyAvatar(id = acc.username, label = acc.nickname, size = 44.dp)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(acc.nickname, style = type.headline, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (acc.signature.isNotBlank()) {
                                        Text(acc.signature, style = type.footnote, color = colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BizProfileDetailScreen(
    bizUsername: String,
    call: suspend (JSONObject) -> JSONObject,
    onOpenUrl: (url: String, title: String?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var loading by remember(bizUsername) { mutableStateOf(true) }
    var nickname by remember(bizUsername) { mutableStateOf(bizUsername) }
    var signature by remember(bizUsername) { mutableStateOf("") }
    var followed by remember(bizUsername) { mutableStateOf(false) }
    var articles by remember(bizUsername) { mutableStateOf<List<BizArticleItem>>(emptyList()) }
    var menus by remember(bizUsername) { mutableStateOf<List<BizMenuItem>>(emptyList()) }
    var nextOffset by remember(bizUsername) { mutableStateOf<String?>(null) }
    var notice by remember(bizUsername) { mutableStateOf<String?>(null) }

    fun loadProfile(offset: String? = null) {
        scope.launch {
            loading = true
            notice = null
            runCatching {
                val params = JSONObject()
                    .put("biz_username", bizUsername)
                    .put("page_size", 15)
                if (!offset.isNullOrBlank()) params.put("offset_base64", offset)
                val reply = call(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "biz_profile_v2")
                        .put("params", params),
                )
                if (reply.optString("kind") == "error") {
                    notice = reply.optString("message").ifBlank { "读取公众号资料失败" }
                } else {
                    val data = reply.optJSONObject("result") ?: reply.optJSONObject("bizProfile") ?: reply
                    val info = data.optJSONObject("account") ?: data.optJSONObject("profile") ?: data
                    nickname = info.optString("nickname").ifBlank { nickname }
                    signature = info.optString("signature").ifBlank { info.optString("desc").ifBlank { signature } }
                    followed = info.optBoolean("followed", info.optBoolean("is_followed", followed))
                    nextOffset = data.optString("nextOffsetBase64").ifBlank { data.optString("next_offset_base64") }.ifBlank { null }

                    val artArr = data.optJSONArray("articles") ?: data.optJSONArray("messages") ?: JSONArray()
                    val parsedArticles = buildList {
                        for (i in 0 until artArr.length()) {
                            val a = artArr.optJSONObject(i) ?: continue
                            val artUrl = a.optString("url").ifBlank { a.optString("content_url") }
                            if (artUrl.isBlank()) continue
                            add(
                                BizArticleItem(
                                    title = a.optString("title").ifBlank { "公众号文章" },
                                    digest = a.optString("digest").ifBlank { a.optString("summary") },
                                    url = artUrl,
                                    publishTime = a.optString("publishTime").ifBlank { a.optString("publish_time") },
                                ),
                            )
                        }
                    }
                    articles = if (offset == null) parsedArticles else articles + parsedArticles

                    val menuArr = data.optJSONArray("menus") ?: data.optJSONArray("buttons") ?: JSONArray()
                    if (offset == null) {
                        menus = buildList {
                            for (i in 0 until menuArr.length()) {
                                val m = menuArr.optJSONObject(i) ?: continue
                                add(
                                    BizMenuItem(
                                        id = m.optInt("id"),
                                        name = m.optString("name").ifBlank { "菜单" },
                                        key = m.optString("key"),
                                        url = m.optString("url").ifBlank { null },
                                    ),
                                )
                            }
                        }
                    }
                }
            }.onFailure { notice = it.message ?: "读取失败" }
            loading = false
        }
    }

    LaunchedEffect(bizUsername) { loadProfile(null) }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = nickname, onBack = onBack)
        PyRowDivider()
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                PyGroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PyAvatar(id = bizUsername, label = nickname, size = 54.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(nickname, style = type.headline, color = colors.primaryText)
                                Text(bizUsername, style = type.caption, color = colors.secondaryText)
                            }
                        }
                        if (signature.isNotBlank()) {
                            Text(signature, style = type.subheadline, color = colors.secondaryText)
                        }
                        PyPrimaryButton(
                            text = if (followed) "取消关注" else "关注公众号",
                            onClick = {
                                scope.launch {
                                    val target = !followed
                                    val reply = runCatching {
                                        call(
                                            JSONObject()
                                                .put("action", "mobile_feature")
                                                .put("feature", "biz_follow")
                                                .put("params", JSONObject().put("biz_username", bizUsername).put("follow", target)),
                                        )
                                    }.getOrNull()
                                    if (reply != null && reply.optString("kind") != "error") {
                                        followed = target
                                        notice = if (target) "已关注" else "已取消关注"
                                    } else {
                                        notice = reply?.optString("message")?.ifBlank { null } ?: "操作失败"
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (menus.isNotEmpty()) {
                item {
                    PySectionHeader("自定义菜单")
                    PyGroupedCard {
                        menus.forEachIndexed { idx, menu ->
                            if (idx > 0) PyRowDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (!menu.url.isNullOrBlank()) {
                                            onOpenUrl(menu.url, menu.name)
                                        } else {
                                            scope.launch {
                                                val r = runCatching {
                                                    call(
                                                        JSONObject()
                                                            .put("action", "mobile_feature")
                                                            .put("feature", "biz_menu_click")
                                                            .put(
                                                                "params",
                                                                JSONObject()
                                                                    .put("biz_username", bizUsername)
                                                                    .put("button_id", menu.id)
                                                                    .put("key", menu.key),
                                                            ),
                                                    )
                                                }.getOrNull()
                                                notice = if (r?.optString("kind") == "error") r.optString("message") else "已触发菜单「${menu.name}」"
                                            }
                                        }
                                    }
                                    .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(menu.name, style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                                Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }

            notice?.let { msg ->
                item {
                    Text(msg, style = type.footnote, color = colors.secondaryText)
                }
            }

            item { PySectionHeader("历史文章") }

            if (loading && articles.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(26.dp))
                    }
                }
            } else if (articles.isEmpty()) {
                item {
                    PyEmptyState(icon = PyIcons.officialAccount, title = "暂无文章", description = "未拉取到该公众号的历史文章。")
                }
            } else {
                items(articles) { art ->
                    PyGroupedCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenUrl(art.url, art.title) }
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(art.title, style = type.body.copy(fontWeight = FontWeight.Medium), color = colors.primaryText)
                            if (art.digest.isNotBlank()) {
                                Text(art.digest, style = type.footnote, color = colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            if (art.publishTime.isNotBlank()) {
                                Text(art.publishTime, style = type.caption, color = colors.tertiaryText)
                            }
                        }
                    }
                }
                if (!nextOffset.isNullOrBlank()) {
                    item {
                        PySecondaryButton(
                            text = if (loading) "加载中…" else "加载更多文章",
                            enabled = !loading,
                            onClick = { loadProfile(nextOffset) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
