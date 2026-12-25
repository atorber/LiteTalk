package dev.agentwechat.litetalk.emojistore

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.stickers.StickerMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 表情商店 + 联想搜表情。入口：从「发现」或表情页进入（lead 接线）。 */
@Composable
internal fun EmojiStorePanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val colors = PyTheme.colors
    val library = remember(account, context) {
        EmojiStoreLibrary(context.applicationContext.cacheDir, account)
    }
    var tab by remember(account) { mutableStateOf(0) }
    var listState by remember(account) { mutableStateOf(EmojiStoreListState()) }
    var recommendState by remember(account) { mutableStateOf(EmojiRecommendState()) }
    var query by remember(account) { mutableStateOf("") }
    var openedPack by remember(account) { mutableStateOf<EmojiStorePack?>(null) }
    var detailState by remember(account) { mutableStateOf(EmojiStoreDetailState()) }
    var previewItem by remember(account) { mutableStateOf<EmojiStoreItem?>(null) }
    var installedIds by remember(account) { mutableStateOf(emptySet<String>()) }
    var refreshKey by remember(account) { mutableStateOf(0) }

    LaunchedEffect(account, refreshKey) {
        installedIds = withContext(Dispatchers.IO) {
            library.packs().filter { it.items.isNotEmpty() }.mapTo(HashSet()) { it.productId }
        }
        listState = loadEmojiStore(call, listState, reset = true)
    }

    fun openPack(pack: EmojiStorePack) {
        openedPack = pack
        detailState = EmojiStoreDetailState(installed = pack.productId in installedIds)
        scope.launch { detailState = loadEmojiStoreDetail(call, pack, detailState) }
    }

    fun runSearch(reset: Boolean) {
        if (reset && query.trim().isEmpty()) return
        scope.launch {
            recommendState = searchEmojiStore(call, recommendState, query, reset = reset)
        }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(
            title = tr("表情商店"),
            onBack = onBack,
            actions = {
                Icon(
                    imageVector = PyIcons.refresh,
                    contentDescription = tr("刷新"),
                    tint = colors.accent,
                    modifier = Modifier
                        .size(32.dp)
                        .clickableNoRipple(enabled = !listState.loading) { refreshKey += 1 }
                        .padding(6.dp),
                )
            },
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            PySegmentedControl(
                options = listOf(tr("表情商店"), tr("联想搜索")),
                selectedIndex = tab,
                onSelect = { tab = it },
                modifier = Modifier.padding(vertical = 8.dp),
            )
            if (tab == 0) {
                EmojiStoreListContent(
                    state = listState,
                    onOpen = { pack -> openPack(pack) },
                    onLoadMore = {
                        scope.launch { listState = loadEmojiStore(call, listState, reset = false) }
                    },
                )
            } else {
                EmojiStoreRecommendContent(
                    state = recommendState,
                    query = query,
                    onQueryChange = { next ->
                        query = next
                        if (next.isEmpty()) recommendState = EmojiRecommendState()
                    },
                    onSearch = { runSearch(reset = true) },
                    onKeyword = { keyword ->
                        query = keyword
                        recommendState = recommendState.beginSearch(reset = true)
                        scope.launch {
                            recommendState = searchEmojiStore(call, recommendState, keyword, reset = true)
                        }
                    },
                    onLoadMore = { runSearch(reset = false) },
                    onOpen = { item -> previewItem = item },
                )
            }
            Spacer(Modifier.size(24.dp))
        }
    }

    openedPack?.let { pack ->
        EmojiStoreDetailDialog(
            pack = pack,
            state = detailState,
            onDismiss = { openedPack = null },
            onInstall = {
                val current = detailState
                if (current.canInstall) {
                    detailState = current.beginInstall()
                    val items = current.items
                    scope.launch {
                        val result = installEmojiStorePack(
                            call = call,
                            library = library,
                            pack = pack,
                            items = items,
                            detail = current.detail,
                            onProgress = { done, total ->
                                detailState = detailState.applyInstallProgress(done, total)
                            },
                            normalize = { bytes -> normalizeEmojiSticker(bytes) },
                        )
                        detailState = detailState.finishInstall(result)
                        if (result.saved) installedIds = installedIds + pack.productId
                    }
                }
            },
            onRemove = {
                scope.launch {
                    val removed = withContext(Dispatchers.IO) { library.removePack(pack.productId) }
                    if (removed) {
                        installedIds = installedIds - pack.productId
                        detailState = detailState.afterRemove()
                    }
                }
            },
        )
    }

    previewItem?.let { item ->
        PyDialog(
            onDismiss = { previewItem = null },
            title = item.displayMeaning,
            size = PyDialogSize.Sm,
        ) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                EmojiStoreRemoteImage(
                    url = item.previewUrl,
                    modifier = Modifier.size(160.dp),
                    corner = 12.dp,
                    contentDescription = item.displayMeaning,
                    contentScale = ContentScale.Fit,
                )
            }
        }
    }
}

/** 本地缓存前统一过 StickerMedia：能发送就原样，否则退到有界静帧，仍不能发送则算失败。 */
private suspend fun normalizeEmojiSticker(bytes: ByteArray): ByteArray? {
    val usable = withContext(Dispatchers.Default) { StickerMedia.canSend(bytes) }
    if (usable) return bytes
    val still = withContext(Dispatchers.Default) { StickerMedia.stillPreview(bytes) } ?: return null
    val stillUsable = withContext(Dispatchers.Default) {
        still.isNotEmpty() && StickerMedia.canSend(still)
    }
    return if (stillUsable) still else null
}

private fun Modifier.clickableNoRipple(enabled: Boolean, onClick: () -> Unit): Modifier =
    this.clickable(enabled = enabled, onClick = onClick)

@Composable
private fun EmojiStoreLoadingRow(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PySpinner()
        Spacer(Modifier.size(8.dp))
        Text(text, style = PyTheme.type.body, color = PyTheme.colors.secondaryText)
    }
}

@Composable
private fun EmojiStoreListContent(
    state: EmojiStoreListState,
    onOpen: (EmojiStorePack) -> Unit,
    onLoadMore: () -> Unit,
) {
    val colors = PyTheme.colors
    when {
        state.loading -> EmojiStoreLoadingRow(tr("正在加载表情…"))
        state.packs.isEmpty() -> PyEmptyState(
            icon = PyIcons.sticker,
            title = tr("暂无表情专辑"),
            description = state.error ?: tr("连接微信账号后可浏览表情商店。"),
        )
        else -> Column(Modifier.fillMaxWidth()) {
            state.error?.let { message ->
                PyNotice(content = message, tone = PyNoticeTone.Error)
                Spacer(Modifier.size(8.dp))
            }
            PyGroupedCard {
                state.packs.forEachIndexed { index, pack ->
                    if (index > 0) PyRowDivider()
                    EmojiStorePackRow(pack = pack, onClick = { onOpen(pack) })
                }
            }
            if (state.hasMore && !state.cursor.isNullOrEmpty()) {
                Box(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.loadingMore) {
                        PySpinner()
                    } else {
                        TextButton(onClick = onLoadMore) {
                            Text(tr("加载更多"), style = PyTheme.type.subheadline, color = colors.tintTeal)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiStorePackRow(pack: EmojiStorePack, onClick: () -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EmojiStoreRemoteImage(
            url = pack.iconUrl ?: pack.coverUrl,
            modifier = Modifier.size(48.dp),
            corner = 10.dp,
            contentDescription = pack.packName,
            contentScale = ContentScale.Crop,
        )
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = pack.packName,
                style = type.headline,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (pack.packDesc.isNotEmpty()) {
                Text(
                    text = pack.packDesc,
                    style = type.caption,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.size(8.dp))
        Text(
            text = pack.price.ifEmpty { tr("免费") },
            style = type.caption,
            color = colors.tintTeal,
        )
    }
}

@Composable
private fun EmojiStoreDetailDialog(
    pack: EmojiStorePack,
    state: EmojiStoreDetailState,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = PyTheme.colors
    val install = state.install
    PyDialog(onDismiss = onDismiss, title = pack.packName, size = PyDialogSize.Lg) {
        val description = state.description(pack)
        if (description.isNotEmpty()) {
            Text(description, style = PyTheme.type.subheadline, color = colors.secondaryText)
            Spacer(Modifier.size(12.dp))
        }
        if (!state.loading && state.items.isNotEmpty()) {
            Column(Modifier.fillMaxWidth()) {
                if (install.installing) {
                    val total = install.totalCount.coerceAtLeast(1)
                    val fraction = (install.downloadedCount.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.tintTeal,
                        trackColor = colors.separator,
                    )
                    Spacer(Modifier.size(6.dp))
                    Text(
                        tr("正在下载并缓存（{0}/{1}）…", install.downloadedCount, install.totalCount),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickableNoRipple(enabled = state.canInstall, onClick = onInstall)
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (state.installed) PyIcons.check else PyIcons.add,
                            contentDescription = null,
                            tint = colors.tintTeal,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            if (state.installed) tr("重新缓存到我的表情库") else tr("添加到我的表情库"),
                            style = PyTheme.type.body,
                            color = colors.tintTeal,
                        )
                        Spacer(Modifier.weight(1f))
                        if (state.installed) {
                            Text(tr("已添加"), style = PyTheme.type.caption, color = colors.secondaryText)
                        }
                    }
                    if (state.installed) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickableNoRipple(enabled = true, onClick = onRemove)
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = PyIcons.delete,
                                contentDescription = null,
                                tint = colors.destructive,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.size(8.dp))
                            Text(tr("从我的表情库移除"), style = PyTheme.type.body, color = colors.destructive)
                        }
                    }
                    install.notice?.let {
                        Text(it, style = PyTheme.type.caption, color = colors.tintTeal)
                    }
                    install.error?.let {
                        Text(it, style = PyTheme.type.caption, color = colors.tintOrange)
                    }
                }
                Spacer(Modifier.size(12.dp))
            }
        }
        if (state.loading) {
            EmojiStoreLoadingRow(tr("正在加载专辑详情…"))
        } else {
            PySectionHeader(tr("表情列表 ({0})", state.items.size))
            if (state.items.isNotEmpty()) {
                PyGroupedCard {
                    state.items.forEachIndexed { index, item ->
                        if (index > 0) PyRowDivider()
                        EmojiStoreDetailRow(item)
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiStoreDetailRow(item: EmojiStoreItem) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EmojiStoreRemoteImage(
            url = item.previewUrl,
            modifier = Modifier.size(48.dp),
            corner = 10.dp,
            contentDescription = item.displayMeaning,
            contentScale = ContentScale.Fit,
        )
        Spacer(Modifier.size(12.dp))
        Text(item.displayMeaning, style = PyTheme.type.subheadline, color = PyTheme.colors.primaryText)
    }
}

@Composable
private fun EmojiStoreRecommendContent(
    state: EmojiRecommendState,
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onKeyword: (String) -> Unit,
    onLoadMore: () -> Unit,
    onOpen: (EmojiStoreItem) -> Unit,
) {
    val colors = PyTheme.colors
    Column(Modifier.fillMaxWidth()) {
        PySearchField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = tr("输入关键词搜表情，如开心、谢谢"),
            onSubmit = onSearch,
        )
        Spacer(Modifier.size(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                tr("开心"),
                tr("谢谢"),
                tr("哈哈"),
                tr("点赞"),
                tr("晚安"),
                tr("加油"),
                tr("委屈"),
                tr("OK"),
            ).forEach { keyword ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.secondaryText.copy(alpha = 0.10f))
                        .clickable { onKeyword(keyword) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(keyword, style = PyTheme.type.caption, color = colors.secondaryText)
                }
            }
        }
        Spacer(Modifier.size(8.dp))
        PyPrimaryButton(
            text = tr("搜索"),
            onClick = onSearch,
            enabled = !state.loading && query.trim().isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.size(12.dp))
        when {
            state.loading -> EmojiStoreLoadingRow(tr("正在联想表情…"))
            state.items.isEmpty() -> PyEmptyState(
                icon = PyIcons.search,
                title = if (state.error == null) tr("输入关键词联想搜图") else tr("暂未找到相关表情"),
                description = state.error
                    ?: tr("输入如「开心」「赞」「晚安」后点击搜索，点按表情即可直接发送。"),
            )
            else -> Column(Modifier.fillMaxWidth()) {
                state.error?.let { message ->
                    PyNotice(content = message, tone = PyNoticeTone.Error)
                    Spacer(Modifier.size(8.dp))
                }
                EmojiStoreRecommendGrid(items = state.items, onOpen = onOpen)
                if (state.hasMore && !state.cursor.isNullOrEmpty()) {
                    Box(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (state.loadingMore) {
                            PySpinner()
                        } else {
                            TextButton(onClick = onLoadMore) {
                                Text(tr("加载更多"), style = PyTheme.type.subheadline, color = colors.tintTeal)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmojiStoreRecommendGrid(
    items: List<EmojiStoreItem>,
    onOpen: (EmojiStoreItem) -> Unit,
) {
    val colors = PyTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.chunked(4).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                rowItems.forEach { item ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.secondaryText.copy(alpha = 0.08f))
                            .clickable { onOpen(item) },
                        contentAlignment = Alignment.Center,
                    ) {
                        EmojiStoreRemoteImage(
                            url = item.previewUrl,
                            modifier = Modifier.fillMaxSize(),
                            corner = 10.dp,
                            contentDescription = item.meaning.ifEmpty { tr("联想表情") },
                            contentScale = ContentScale.Fit,
                        )
                    }
                }
                repeat(4 - rowItems.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}