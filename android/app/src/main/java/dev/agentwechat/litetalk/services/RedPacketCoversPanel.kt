package dev.agentwechat.litetalk.services

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

private val CoverTopColor = Color(red = 0.86f, green = 0.18f, blue = 0.16f)
private val CoverBottomColor = Color(red = 0.55f, green = 0.05f, blue = 0.07f)
private val CoverGold = Color(red = 0.95f, green = 0.78f, blue = 0.4f)
private val CoverCream = Color(red = 1.0f, green = 0.9f, blue = 0.6f)

/** iOS `MyRedPacketCoversPanel`: my red packet covers, cover story, and cover links. */
@Composable
internal fun RedPacketCoversPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()
    var state by remember(account) { mutableStateOf(RedPacketCoversState(loading = true)) }
    var queryId by rememberSaveable(account) { mutableStateOf("") }
    var showManualLookup by rememberSaveable(account) { mutableStateOf(false) }
    var detailTarget by remember(account) { mutableStateOf<RedPacketDetailTarget?>(null) }

    val load: suspend () -> Unit = {
        if (account.isBlank()) {
            state = state.fail(tr("连接微信账号后可查看红包封面。"))
        } else {
            state = state.startLoading()
            when (val result = ServicesGateway.redPacketCovers(call)) {
                is ServicesResult.Ok -> state = state.finishLoading(result.value)
                is ServicesResult.Error -> state = state.fail(servicesErrorMessage(result.message))
            }
        }
    }
    LaunchedEffect(account) { load() }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("我的红包封面"),
            onBack = onBack,
            actions = {
                ServicesTextAction(
                    text = tr("刷新"),
                    onClick = { scope.launch { load() } },
                    enabled = !state.loading,
                )
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when {
                state.loading -> ServicesLoading(tr("正在加载红包封面…"))
                state.covers.isEmpty() -> PyEmptyState(
                    icon = PyIcons.image,
                    title = tr("暂无红包封面"),
                    description = state.error ?: tr("当前账号暂无可用红包封面。"),
                )
                else -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    state.covers.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            pair.forEach { cover ->
                                RedPacketCoverCard(
                                    cover = cover,
                                    onClick = {
                                        detailTarget = RedPacketDetailTarget(
                                            cover = cover,
                                            lookupId = RedPacketCoverRules.lookupId(cover),
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showManualLookup = !showManualLookup }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("按红包/封面 ID 查询"),
                    style = PyTheme.type.subheadline,
                    color = colors.accent,
                    modifier = Modifier.weight(1f),
                )
                Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.secondaryText, modifier = Modifier.size(16.dp))
            }
            if (showManualLookup) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ServicesTextField(
                        value = queryId,
                        onValueChange = { queryId = it },
                        modifier = Modifier.weight(1f),
                        placeholder = tr("输入封面/红包 ID"),
                        singleLine = true,
                    )
                    Spacer(Modifier.width(4.dp))
                    ServicesTextAction(
                        text = tr("查询"),
                        onClick = {
                            val id = queryId.trim()
                            if (id.isNotEmpty()) {
                                detailTarget = RedPacketDetailTarget(cover = null, lookupId = id)
                            }
                        },
                        enabled = queryId.trim().isNotEmpty(),
                    )
                }
            }
        }
    }

    detailTarget?.let { target ->
        RedPacketCoverDetailDialog(
            target = target,
            account = account,
            call = call,
            onDismiss = { detailTarget = null },
        )
    }
}

@Composable
private fun RedPacketCoverCard(
    cover: RedPacketCover,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(CoverTopColor, CoverBottomColor)))
            .border(1.5.dp, CoverGold, shape)
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.fillMaxWidth().height(170.dp)) {
            ServicesRemoteImage(
                url = cover.thumbUrl,
                contentDescription = cover.title.takeIf { it.isNotBlank() },
                modifier = Modifier.fillMaxSize(),
                corner = 10.dp,
            )
            if (cover.remain > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = tr("剩余 {0}", cover.remain),
                        style = PyTheme.type.caption2.copy(fontWeight = FontWeight.Medium),
                        color = Color.White,
                    )
                }
            }
        }
        Text(
            text = cover.title.ifBlank { tr("红包封面") },
            style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.SemiBold),
            color = CoverCream,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val packetId = cover.packetId?.trim().orEmpty()
        val buttonText = cover.buttonText?.trim().orEmpty()
        when {
            packetId.isNotEmpty() -> Text(
                text = packetId,
                style = PyTheme.type.caption2,
                color = CoverCream.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            buttonText.isNotEmpty() -> Text(
                text = buttonText,
                style = PyTheme.type.caption2,
                color = CoverCream.copy(alpha = 0.8f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RedPacketCoverDetailDialog(
    target: RedPacketDetailTarget,
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val autoId = remember(target) { RedPacketCoverRules.storyLookupId(target.cover, target.lookupId) }
    val initialManualId = remember(target) {
        val packetId = target.cover?.packetId?.trim().orEmpty()
        if (packetId.isNotEmpty()) packetId else target.lookupId.trim()
    }
    var manualPacketId by remember(target) { mutableStateOf(initialManualId) }
    var showManualLookup by remember(target) { mutableStateOf(false) }
    var storyState by remember(target) { mutableStateOf(RedPacketStoryState(loading = autoId != null)) }
    var linkError by remember(target) { mutableStateOf<String?>(null) }

    val loadStory: suspend (String) -> Unit = { rawId ->
        val id = rawId.trim()
        if (id.isNotEmpty()) {
            if (account.isBlank()) {
                storyState = storyState.fail(tr("连接微信账号后可查看封面故事。"))
            } else {
                storyState = storyState.startLoading()
                when (val result = ServicesGateway.redPacketStory(call, id)) {
                    is ServicesResult.Ok -> storyState = storyState.finishLoading(result.value)
                    is ServicesResult.Error -> storyState = storyState.fail(servicesErrorMessage(result.message))
                }
            }
        }
    }
    LaunchedEffect(target) {
        if (autoId != null) loadStory(autoId)
    }

    val openLink: (String) -> Unit = { rawUrl ->
        val url = RedPacketCoverRules.webUrl(rawUrl)
        if (url != null) {
            try {
                uriHandler.openUri(url)
                linkError = null
            } catch (_: Exception) {
                linkError = tr("无法打开链接，请稍后重试。")
            }
        }
    }

    PyDialog(
        onDismiss = onDismiss,
        title = tr("红包封面详情"),
        closeLabel = tr("关闭"),
        size = PyDialogSize.Lg,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            target.cover?.let { cover ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Brush.verticalGradient(listOf(CoverTopColor, CoverBottomColor)))
                        .border(1.5.dp, CoverGold, RoundedCornerShape(16.dp))
                        .padding(10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ServicesRemoteImage(
                        url = cover.thumbUrl,
                        contentDescription = cover.title.takeIf { it.isNotBlank() },
                        modifier = Modifier.fillMaxSize(),
                        corner = 10.dp,
                    )
                }
                if (cover.title.isNotBlank()) {
                    Text(cover.title, style = PyTheme.type.headline, color = colors.primaryText)
                }
                if (cover.remain > 0) {
                    Text(
                        text = tr("剩余 {0} 个可领取", cover.remain),
                        style = PyTheme.type.footnote,
                        color = colors.secondaryText,
                    )
                }
                RedPacketCoverRules.webUrl(cover.receiveUrl)?.let { url ->
                    PyPrimaryButton(
                        text = RedPacketCoverRules.claimButtonText(cover).ifEmpty { tr("领取封面") },
                        onClick = { openLink(url) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (autoId != null) {
                Text(autoId, style = PyTheme.type.caption, color = colors.secondaryText)
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showManualLookup = !showManualLookup }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = tr("按红包/封面 ID 查询"),
                        style = PyTheme.type.subheadline,
                        color = colors.accent,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.secondaryText, modifier = Modifier.size(16.dp))
                }
                if (showManualLookup) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ServicesTextField(
                            value = manualPacketId,
                            onValueChange = { manualPacketId = it },
                            modifier = Modifier.weight(1f),
                            placeholder = tr("输入封面/红包 ID"),
                            singleLine = true,
                            enabled = !storyState.loading,
                        )
                        Spacer(Modifier.width(4.dp))
                        ServicesTextAction(
                            text = tr("查询"),
                            onClick = { scope.launch { loadStory(manualPacketId) } },
                            enabled = manualPacketId.trim().isNotEmpty() && !storyState.loading,
                        )
                    }
                }
            }

            when {
                storyState.loading -> ServicesLoading(tr("正在加载封面故事…"))
                storyState.error != null -> Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = servicesErrorMessage(storyState.error),
                        style = PyTheme.type.footnote,
                        color = colors.destructive,
                    )
                    val retryId = autoId ?: manualPacketId.trim()
                    if (retryId.isNotEmpty()) {
                        PySecondaryButton(
                            text = tr("重试"),
                            onClick = { scope.launch { loadStory(retryId) } },
                        )
                    }
                }
                storyState.story != null -> RedPacketStoryContent(
                    story = storyState.story!!,
                    onOpenLink = openLink,
                )
                autoId != null -> ServicesHint(tr("该封面暂无故事"))
            }

            linkError?.let { message ->
                Text(message, style = PyTheme.type.footnote, color = colors.destructive)
            }
        }
    }
}

@Composable
private fun RedPacketStoryContent(
    story: RedPacketStory,
    onOpenLink: (String) -> Unit,
) {
    val colors = PyTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!story.logoUrl.isNullOrBlank()) {
                ServicesRemoteImage(
                    url = story.logoUrl,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                    corner = 22.dp,
                )
                Spacer(Modifier.width(10.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(story.title, style = PyTheme.type.headline, color = colors.primaryText)
                if (story.corpName.isNotBlank()) {
                    Text(story.corpName, style = PyTheme.type.caption, color = colors.secondaryText)
                }
            }
        }
        if (story.description.isNotBlank()) {
            Text(story.description, style = PyTheme.type.subheadline, color = colors.primaryText)
        }
        story.mediaUrls.forEach { url ->
            if (RedPacketCoverRules.webUrl(url) != null) {
                ServicesRemoteImage(
                    url = url,
                    contentDescription = null,
                    modifier = Modifier.fillMaxWidth().height(200.dp),
                    corner = 8.dp,
                )
            }
        }
        val link = RedPacketCoverRules.webUrl(story.sameReceiveLink)
            ?: RedPacketCoverRules.webUrl(story.actionUrl)
        if (link != null) {
            PyPrimaryButton(
                text = story.actionButtonText?.trim().takeIf { !it.isNullOrEmpty() } ?: tr("查看详情"),
                onClick = { onOpenLink(link) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

