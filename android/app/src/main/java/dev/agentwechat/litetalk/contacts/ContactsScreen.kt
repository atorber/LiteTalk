package dev.agentwechat.litetalk.contacts

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.Collator
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Read-only contacts entry. Host owns connection, generation injection, and session serialization;
 * key this composition by account + connected lease so cached private rows cannot cross accounts.
 * onOpenThread navigates only; this feature does not send a message or mutate remote contacts.
 *
 * [onBack] is null when this page is a tab root (no back button, no BackHandler at the root list);
 * pushed sub pages (contact detail / label browser) always keep their own back.
 */
@Composable
internal fun ContactsScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: (() -> Unit)? = null,
    onOpenThread: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val directoryStore = remember(account) { ContactDirectoryStore(context, account) }
    DisposableEffect(directoryStore) { onDispose { directoryStore.close() } }
    val model = remember(account) { ContactsModel(directoryStore, call) }
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(ContactCategory.ALL) }
    var selected by remember { mutableStateOf<String?>(null) }
    var showingLabels by remember { mutableStateOf(false) }
    var visibleLimit by remember { mutableStateOf(100) }
    val collator = remember { Collator.getInstance(Locale.CHINA) }
    LaunchedEffect(Unit) {
        model.loadCache()
        model.readPages()
        if (model.notice == null) model.readNames(model.rows.filter { it.profile == null }.map { it.id })
    }
    LaunchedEffect(query, category) { visibleLimit = 100 }
    val leave: () -> Unit = { if (selected != null) selected = null else if (showingLabels) showingLabels = false else onBack?.invoke() }
    // 标签根页面（列表）不拦截系统返回；只有推入的二级页面（联系人资料 / 标签页）才返回上一层。
    if (onBack != null || selected != null || showingLabels) BackHandler(onBack = leave)

    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxSize()) {
        val id = selected
        if (id == null && !showingLabels) {
            PyLargeTitle(
                title = "通讯录",
                subtitle = model.cachedAt?.let { time ->
                    "${if (model.showingCache || model.notice != null) "缓存资料，可离线浏览" else "目录已刷新"} · ${DateFormat.getDateTimeInstance().format(Date(time))}"
                },
            )
        } else {
            PyInlineTopBar(title = if (id != null) "联系人资料" else "联系人标签", onBack = leave)
        }
        if (id != null) {
            ContactDetail(model, id, onOpenThread, Modifier.fillMaxWidth().weight(1f))
        } else if (showingLabels) {
            ContactLabelsBrowser(model, Modifier.fillMaxWidth().weight(1f)) { selected = it }
        } else {
            PySearchField(
                value = query,
                onValueChange = { if (it.length <= 512) query = it },
                placeholder = "搜索当前已读取的名称、备注或账号",
                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ContactCategory.entries.forEach { item ->
                    FilterChip(selected = category == item, onClick = { category = item }, label = { Text(item.title) })
                }
            }
            val matches = remember(model.rows, query, category) {
                model.rows.filter { (category == ContactCategory.ALL || it.category == category) && it.matches(query) }
                    .sortedWith { a, b -> collator.compare(a.title, b.title).takeIf { it != 0 } ?: a.id.compareTo(b.id) }
            }
            val pending = model.rows.filter { it.profile == null }.map { it.id }
            val shown = matches.take(visibleLimit)
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "已读取 ${model.rows.size} 条 · ${if (model.more) "目录尚未读完" else "本轮目录读取完成"} · ${matches.size} 条匹配",
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        Text(
                            "名称按批次补全，搜索仅覆盖已读取资料；公众号与服务号以返回资料分类。",
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        model.notice?.let { Text(it, style = type.footnote, color = colors.destructive) }
                        if (model.loading) CircularProgressIndicator(Modifier.padding(vertical = 4.dp).size(24.dp))
                    }
                }
                item {
                    PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                        ContactActionRow("联系人标签", onClick = { showingLabels = true }, icon = PyIcons.contacts)
                        PyRowDivider()
                        ContactActionRow(
                            title = "同步企业微信",
                            onClick = { scope.launch { model.readOpenIM() } },
                            enabled = !model.loading,
                            icon = PyIcons.refresh,
                        )
                        PyRowDivider()
                        ContactActionRow(
                            title = if (model.started && model.more) "继续同步目录" else "重新同步目录",
                            onClick = {
                                scope.launch {
                                    model.readPages()
                                    if (model.notice == null) model.readNames(model.rows.filter { it.profile == null }.map { it.id })
                                }
                            },
                            enabled = !model.loading,
                            icon = PyIcons.refresh,
                        )
                        if (pending.isNotEmpty()) {
                            PyRowDivider()
                            ContactActionRow(
                                title = "补全名称（余 ${pending.size}）",
                                onClick = { scope.launch { model.readNames(pending) } },
                                enabled = !model.loading,
                                icon = PyIcons.add,
                            )
                        }
                    }
                }
                if (matches.isEmpty() && !model.loading) item {
                    PyEmptyState(
                        icon = if (query.isBlank()) PyIcons.contacts else PyIcons.search,
                        title = if (query.isBlank()) "此分类暂无已读取记录" else "没有匹配结果，可继续同步或补全名称后重试。",
                    )
                }
                itemsIndexed(shown, key = { _, row -> row.id }) { index, row ->
                    ContactCardRow(
                        id = row.id,
                        title = row.title,
                        subtitle = "${row.category.title} · ${row.id}",
                        isFirst = index == 0,
                        isLast = index == shown.lastIndex,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                        onClick = { selected = row.id },
                    )
                }
                if (matches.size > visibleLimit) item {
                    PySecondaryButton(
                        text = "显示更多（${matches.size - visibleLimit}）",
                        onClick = { visibleLimit += 100 },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

/**
 * 分组卡片里的一行操作：accent 文字 + 右侧 chevron；禁用时文字与图标变灰。
 * 行内自带横向 16 / 纵向 7 的留白（[PyGroupedCard] 内边距为 0）。
 */
@Composable
internal fun ContactActionRow(
    title: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val colors = PyTheme.colors
    val tint = if (enabled) colors.accent else colors.tertiaryText
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = title,
            style = PyTheme.type.body,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
    }
}

/**
 * 长列表里的单行：整张卡片在视觉上连续（首行上圆角、末行下圆角），行间用 [PyRowDivider]。
 * 不用 [PyGroupedCard] 包整段列表，是为了在 [LazyColumn] 里保持按需组合。
 */
@Composable
internal fun ContactCardRow(
    id: String,
    title: String,
    subtitle: String,
    isFirst: Boolean,
    isLast: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val shape = RoundedCornerShape(
        topStart = if (isFirst) PyDim.cardCorner else 0.dp,
        topEnd = if (isFirst) PyDim.cardCorner else 0.dp,
        bottomStart = if (isLast) PyDim.cardCorner else 0.dp,
        bottomEnd = if (isLast) PyDim.cardCorner else 0.dp,
    )
    Column(modifier.fillMaxWidth().clip(shape).background(colors.cardBackground)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PyAvatar(id = title.ifBlank { id }, size = 36.dp)
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = type.body, color = colors.primaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = type.footnote, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
        }
        if (!isLast) PyRowDivider()
    }
}

/** Detail reads are cancelled on navigation; late responses are checked before publication. */
@Composable
private fun ContactDetail(
    model: ContactsModel,
    id: String,
    onOpenThread: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var profile by remember(id) { mutableStateOf(model.rows.firstOrNull { it.id == id }?.profile) }
    var loading by remember(id) { mutableStateOf(true) }
    var failure by remember(id) { mutableStateOf<String?>(null) }
    var refresh by remember(id) { mutableStateOf(0) }
    var avatar by remember(id) { mutableStateOf<Bitmap?>(null) }
    var avatarLoading by remember(id) { mutableStateOf(false) }
    var avatarFailure by remember(id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(id, refresh) {
        loading = true; failure = null
        try { profile = model.detail(id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { failure = error.message ?: "无法读取联系人资料" }
        finally { loading = false }
    }
    val colors = PyTheme.colors
    val type = PyTheme.type
    val title = profile?.text("remark") ?: profile?.text("displayName") ?: id
    SelectionContainer {
        LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
        ) {
            item {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val bitmap = avatar
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "联系人头像",
                            modifier = Modifier.size(80.dp).clip(RoundedCornerShape(80.dp * PyDim.avatarCornerRatio)),
                        )
                    } else {
                        PyAvatar(id = title, size = 80.dp)
                    }
                    Text(title, style = type.headline, color = colors.primaryText, textAlign = TextAlign.Center)
                    Text(id, style = type.footnote, color = colors.secondaryText, textAlign = TextAlign.Center)
                    if (loading) CircularProgressIndicator(Modifier.padding(vertical = 4.dp).size(24.dp))
                    failure?.let { Text(it, style = type.footnote, color = colors.destructive, textAlign = TextAlign.Center) }
                    avatarFailure?.let { Text(it, style = type.footnote, color = colors.destructive, textAlign = TextAlign.Center) }
                }
            }
            item {
                PyPrimaryButton(
                    text = "打开聊天",
                    onClick = { onOpenThread(id) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = profile != null,
                )
            }
            item {
                PyGroupedCard {
                    ContactActionRow("刷新资料", onClick = { refresh++ }, enabled = !loading, icon = PyIcons.refresh)
                    PyRowDivider()
                    ContactActionRow(
                        title = if (avatarLoading) "正在读取头像…" else "读取头像",
                        onClick = {
                            scope.launch {
                                avatarLoading = true; avatarFailure = null
                                try { avatar = model.avatar(id) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (error: Exception) { avatarFailure = error.message ?: "无法读取头像" }
                                finally { avatarLoading = false }
                            }
                        },
                        enabled = !avatarLoading,
                        icon = PyIcons.image,
                    )
                }
            }
            if (id.endsWith("@chatroom")) item { ContactRosterBrowser(model, id) }
            val value = profile
            if (value != null) {
                val fields = profileFields(value)
                if (fields.isNotEmpty()) item {
                    PyGroupedCard {
                        fields.forEachIndexed { index, (label, content) ->
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(label, style = type.footnote, color = colors.secondaryText)
                                Text(content, style = type.body, color = colors.primaryText)
                            }
                            if (index != fields.lastIndex) PyRowDivider()
                        }
                    }
                }
            }
        }
    }
}

/** Only fields actually returned by Rust are displayed; absent values are not invented. */
private fun profileFields(profile: JSONObject): List<Pair<String, String>> = buildList {
    listOf("nickname" to "昵称", "remark" to "备注", "alias" to "微信号", "corpName" to "企业",
        "country" to "国家／地区", "province" to "省份", "city" to "城市", "signature" to "个性签名").forEach { (key, title) ->
        profile.text(key)?.let { add(title to it) }
    }
    when (profile.optInt("sex")) { 1 -> add("性别" to "男"); 2 -> add("性别" to "女") }
    profile.text("businessKind")?.let {
        add("账号类型" to when (it) { "official" -> "公众号"; "service" -> "服务号"; else -> "其他商业账号（类型尚未识别）" })
    }
    val created = profile.optLong("contactCreateTime")
    if (created in 1..4_294_967_295L) add("添加时间" to DateFormat.getDateInstance().format(Date(created * 1000)))
    if (profile.has("source")) add("添加来源代码" to profile.optInt("source").toString())
    val custom = profile.optJSONArray("customInfo")
    if (custom != null) for (i in 0 until minOf(custom.length(), 64)) {
        val field = custom.optJSONObject(i) ?: continue
        val title = field.text("title") ?: continue
        val value = field.text("value") ?: continue
        add("企业资料 ${i + 1} · $title" to value)
    }
}
