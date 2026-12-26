package dev.agentwechat.litetalk.moments

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.ChatMediaPreparer
import dev.agentwechat.litetalk.chat.LocationPickerDialog
import dev.agentwechat.litetalk.chat.PickedLocation
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 朋友圈发布可见性。wire 值必须落在 Rust `moments::accepts_publish` 接受的集合
 * `friends | only_me | visible_to | hidden_from` 内（与 iOS MomentsComposer 一致）。
 */
internal enum class MomentVisibility(val wire: String, val label: String) {
    PUBLIC("friends", "公开"),
    PRIVATE("only_me", "仅自己可见"),
    INCLUDE("visible_to", "部分可见"),
    EXCLUDE("hidden_from", "不给谁看"),
}

/** 朋友圈发布内容模式（对齐 Rust `MomentPostShareCard` 富内容发表）。 */
internal enum class MomentComposeMode(val label: String) {
    MEDIA("图文/视频"),
    LINK("网页链接"),
    ARTICLE("公众号文章"),
    MUSIC("音乐"),
    TING("听一听"),
    MINI_PROGRAM("小程序"),
    CHANNELS("视频号"),
}

/** 朋友圈交互请求构造（严格对齐 `rust/crates/protocol-bridge/src/moments.rs` `Intent`）。 */
internal object MomentsWriteRequests {
    fun submitIntent(
        account: String,
        postId: String,
        version: String,
        kind: String,
        content: String = "",
        commentId: Int? = null,
        replyCommentId: Int? = null,
        replyUsername: String? = null,
    ): JSONObject {
        val intent = JSONObject()
            .put("account", account)
            .put("operation", UUID.randomUUID().toString())
            .put("post", postId)
            .put("version", version)
            .put("kind", kind)
            .put("content", content)
        if (commentId != null) intent.put("comment", commentId)
        if (replyCommentId != null) intent.put("reply_comment_id", replyCommentId)
        if (!replyUsername.isNullOrBlank()) intent.put("reply_username", replyUsername)
        return JSONObject()
            .put("action", "moments_submit")
            .put("intent", intent)
    }

    fun forgetPost(postId: String): JSONObject = JSONObject()
        .put("action", "moments_forget")
        .put("id", postId)

    fun detail(postId: String): JSONObject = JSONObject()
        .put("action", "moments_detail")
        .put("post", postId)

    fun markNoticesRead(upToTime: Long): JSONObject = JSONObject()
        .put("action", "moment_notices_read")
        .put("through", upToTime)

    fun syncNotifications(): JSONObject = JSONObject()
        .put("action", "moments_sync")
}

/**
 * 朋友圈发布页：支持纯文本、1–9 张图片或单段视频 + 可见范围 + 位置名称，
 * 调用 `RustSession.publishMoment`（C ABI `xm_session_publish_moment`）。
 */
@Composable
internal fun MomentsComposerScreen(
    ownAccount: String,
    publishMoment: suspend (intent: JSONObject, mediaBlobs: List<ByteArray>) -> JSONObject,
    onPublished: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var mode by remember { mutableStateOf(MomentComposeMode.MEDIA) }
    var content by remember { mutableStateOf("") }
    var visibility by remember { mutableStateOf(MomentVisibility.PUBLIC) }
    var audienceUsersText by remember { mutableStateOf("") }
    var locationName by remember { mutableStateOf("") }
    var pickedLocation by remember { mutableStateOf<PickedLocation?>(null) }
    var showLocationPicker by remember { mutableStateOf(false) }
    val imageUris = remember { mutableStateListOf<Uri>() }
    var videoUri by remember { mutableStateOf<Uri?>(null) }
    // Rich share-card fields
    var cardTitle by remember { mutableStateOf("") }
    var cardUrl by remember { mutableStateOf("https://") }
    var cardSubtitle by remember { mutableStateOf("") }
    var cardSource by remember { mutableStateOf("") }
    var cardExtraId by remember { mutableStateOf("") }
    var cardExtraPath by remember { mutableStateOf("") }
    var publishing by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val multiImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) {
            videoUri = null
            imageUris.clear()
            imageUris.addAll(uris.take(9))
        }
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            imageUris.clear()
            videoUri = uri
        }
    }

    val canPublish = !publishing && when (mode) {
        MomentComposeMode.MEDIA -> content.trim().isNotEmpty() || imageUris.isNotEmpty() || videoUri != null
        MomentComposeMode.LINK, MomentComposeMode.ARTICLE ->
            cardTitle.trim().isNotEmpty() && (cardUrl.trim().startsWith("http://") || cardUrl.trim().startsWith("https://"))
        MomentComposeMode.MUSIC -> cardTitle.trim().isNotEmpty()
        MomentComposeMode.TING -> cardExtraId.trim().isNotEmpty()
        MomentComposeMode.MINI_PROGRAM -> cardTitle.trim().isNotEmpty() && cardExtraId.trim().isNotEmpty()
        MomentComposeMode.CHANNELS -> cardExtraId.trim().isNotEmpty() && cardExtraPath.trim().isNotEmpty()
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "发表朋友圈", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            notice?.let { msg -> item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) } }

            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(MomentComposeMode.entries) { m ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (mode == m) colors.accent else colors.cardBackground,
                            modifier = Modifier.clickable { mode = m },
                        ) {
                            Text(
                                text = m.label,
                                style = type.footnote,
                                color = if (mode == m) androidx.compose.ui.graphics.Color.White else colors.primaryText,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            item {
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = content,
                            onValueChange = { content = it.take(2000) },
                            label = { Text("这一刻的想法…") },
                            minLines = if (mode == MomentComposeMode.MEDIA) 4 else 2,
                            maxLines = 10,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (mode == MomentComposeMode.MEDIA) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PySecondaryButton(
                                    text = if (imageUris.isEmpty()) "选择图片（最多9张）" else "已选 ${imageUris.size} 张图片",
                                    enabled = !publishing,
                                    onClick = { multiImagePicker.launch("image/*") },
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = if (videoUri == null) "选择视频" else "已选 1 个视频",
                                    enabled = !publishing,
                                    onClick = { videoPicker.launch("video/*") },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (imageUris.isNotEmpty() || videoUri != null) {
                                TextButton(
                                    onClick = { imageUris.clear(); videoUri = null },
                                    enabled = !publishing,
                                ) { Text("清除已选媒体") }
                            }
                        } else {
                            when (mode) {
                                MomentComposeMode.LINK, MomentComposeMode.ARTICLE -> {
                                    OutlinedTextField(
                                        value = cardTitle,
                                        onValueChange = { cardTitle = it.take(160) },
                                        label = { Text(if (mode == MomentComposeMode.ARTICLE) "文章标题" else "链接标题") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardUrl,
                                        onValueChange = { cardUrl = it.take(512) },
                                        label = { Text("页面 URL（https://...）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardSubtitle,
                                        onValueChange = { cardSubtitle = it.take(240) },
                                        label = { Text(if (mode == MomentComposeMode.ARTICLE) "文章摘要（可选）" else "链接描述（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardSource,
                                        onValueChange = { cardSource = it.take(64) },
                                        label = { Text(if (mode == MomentComposeMode.ARTICLE) "公众号名称（可选）" else "来源名称（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                MomentComposeMode.MUSIC -> {
                                    OutlinedTextField(
                                        value = cardTitle,
                                        onValueChange = { cardTitle = it.take(120) },
                                        label = { Text("歌曲名称") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardSubtitle,
                                        onValueChange = { cardSubtitle = it.take(100) },
                                        label = { Text("歌手（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardUrl,
                                        onValueChange = { cardUrl = it.take(512) },
                                        label = { Text("歌曲详情页 URL（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardExtraPath,
                                        onValueChange = { cardExtraPath = it.take(512) },
                                        label = { Text("音频流 URL（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                MomentComposeMode.TING -> {
                                    OutlinedTextField(
                                        value = cardExtraId,
                                        onValueChange = { cardExtraId = it.take(160) },
                                        label = { Text("听一听 Listen ID") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardTitle,
                                        onValueChange = { cardTitle = it.take(120) },
                                        label = { Text("音频标题（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardUrl,
                                        onValueChange = { cardUrl = it.take(512) },
                                        label = { Text("分享链接（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                MomentComposeMode.MINI_PROGRAM -> {
                                    OutlinedTextField(
                                        value = cardTitle,
                                        onValueChange = { cardTitle = it.take(120) },
                                        label = { Text("小程序卡片标题") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardExtraId,
                                        onValueChange = { cardExtraId = it.take(120) },
                                        label = { Text("小程序原始 ID（gh_...@app）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardExtraPath,
                                        onValueChange = { cardExtraPath = it.take(256) },
                                        label = { Text("目标页面路径（可选，如 pages/index/index）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardSubtitle,
                                        onValueChange = { cardSubtitle = it.take(160) },
                                        label = { Text("卡片描述（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                MomentComposeMode.CHANNELS -> {
                                    OutlinedTextField(
                                        value = cardExtraId,
                                        onValueChange = { cardExtraId = it.take(128) },
                                        label = { Text("视频号 Object ID") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardExtraPath,
                                        onValueChange = { cardExtraPath = it.take(128) },
                                        label = { Text("视频号 Nonce ID") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardSource,
                                        onValueChange = { cardSource = it.take(80) },
                                        label = { Text("创作者昵称（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = cardSubtitle,
                                        onValueChange = { cardSubtitle = it.take(240) },
                                        label = { Text("视频描述（可选）") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                MomentComposeMode.MEDIA -> Unit
                            }
                        }
                    }
                }
            }

            item {
                PySectionHeader("可见范围与位置")
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(MomentVisibility.entries) { opt ->
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (visibility == opt) colors.accent.copy(alpha = 0.14f) else colors.groupedBackground,
                                    modifier = Modifier.clickable { visibility = opt },
                                ) {
                                    Text(
                                        text = opt.label,
                                        style = type.footnote,
                                        color = if (visibility == opt) colors.accent else colors.primaryText,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                        if (visibility == MomentVisibility.INCLUDE || visibility == MomentVisibility.EXCLUDE) {
                            OutlinedTextField(
                                value = audienceUsersText,
                                onValueChange = { audienceUsersText = it.take(512) },
                                label = {
                                    Text(
                                        if (visibility == MomentVisibility.INCLUDE) {
                                            "可见好友 wxid（逗号分隔）"
                                        } else {
                                            "屏蔽好友 wxid（逗号分隔）"
                                        },
                                    )
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        OutlinedTextField(
                            value = locationName,
                            onValueChange = {
                                locationName = it.take(64)
                                pickedLocation = pickedLocation?.copy(name = locationName)
                            },
                            label = { Text("所在位置（可选）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PySecondaryButton(
                                text = if (pickedLocation != null) "修改定位坐标" else "地图选点 / 获取定位",
                                enabled = !publishing,
                                onClick = { showLocationPicker = true },
                                modifier = Modifier.weight(1f),
                            )
                            pickedLocation?.let { loc ->
                                Text(
                                    text = "${String.format(java.util.Locale.US, "%.4f, %.4f", loc.latitude, loc.longitude)}",
                                    style = type.caption,
                                    color = colors.secondaryText,
                                )
                            }
                        }
                    }
                }
            }

            item {
                PyPrimaryButton(
                    text = if (publishing) "正在发表…" else "发表",
                    enabled = canPublish,
                    onClick = {
                        scope.launch {
                            publishing = true
                            notice = null
                            try {
                                val blobs = mutableListOf<ByteArray>()
                                var mediaKind = "none"
                                var videoDurationSeconds = 1
                                var shareCardJson: JSONObject? = null
                                if (mode == MomentComposeMode.MEDIA) {
                                    if (videoUri != null) {
                                        val prepared = ChatMediaPreparer.prepareVideo(context, videoUri!!)
                                        if (prepared == null) {
                                            notice = "视频无法读取或超过 24 MB 限制。"
                                            publishing = false
                                            return@launch
                                        }
                                        blobs.add(prepared.movieBytes)
                                        blobs.add(prepared.posterJpeg)
                                        videoDurationSeconds = prepared.durationSeconds.coerceAtLeast(1)
                                        mediaKind = "video"
                                    } else if (imageUris.isNotEmpty()) {
                                        for (u in imageUris) {
                                            val prep = ChatMediaPreparer.prepareImage(context, u, keepOriginal = false)
                                            if (prep != null) blobs.add(prep.jpeg)
                                        }
                                        if (blobs.isEmpty()) {
                                            notice = "未能读取任何图片。"
                                            publishing = false
                                            return@launch
                                        }
                                        mediaKind = "images"
                                    }
                                } else {
                                    mediaKind = "share_card"
                                    shareCardJson = when (mode) {
                                        MomentComposeMode.LINK -> JSONObject()
                                            .put("kind", "link")
                                            .put("title", cardTitle.trim())
                                            .put("url", cardUrl.trim())
                                            .put("description", cardSubtitle.trim())
                                            .put("sourceName", cardSource.trim())
                                        MomentComposeMode.ARTICLE -> JSONObject()
                                            .put("kind", "article")
                                            .put("title", cardTitle.trim())
                                            .put("url", cardUrl.trim())
                                            .put("digest", cardSubtitle.trim())
                                            .put("sourceName", cardSource.trim())
                                        MomentComposeMode.MUSIC -> JSONObject()
                                            .put("kind", "music")
                                            .put("title", cardTitle.trim())
                                            .put("singer", cardSubtitle.trim())
                                            .put("webUrl", cardUrl.trim().takeIf { it != "https://" }.orEmpty())
                                            .put("dataUrl", cardExtraPath.trim())
                                        MomentComposeMode.TING -> JSONObject()
                                            .put("kind", "ting_listen")
                                            .put("listenId", cardExtraId.trim())
                                            .put("title", cardTitle.trim())
                                            .put("url", cardUrl.trim().takeIf { it != "https://" }.orEmpty())
                                        MomentComposeMode.MINI_PROGRAM -> JSONObject()
                                            .put("kind", "mini_program")
                                            .put("title", cardTitle.trim())
                                            .put("description", cardSubtitle.trim())
                                            .put("appUsername", cardExtraId.trim())
                                            .put("pagePath", cardExtraPath.trim())
                                        MomentComposeMode.CHANNELS -> JSONObject()
                                            .put("kind", "channels_video")
                                            .put("objectId", cardExtraId.trim())
                                            .put("objectNonceId", cardExtraPath.trim())
                                            .put("nickname", cardSource.trim())
                                            .put("desc", cardSubtitle.trim())
                                        MomentComposeMode.MEDIA -> null
                                    }
                                }

                                val intent = JSONObject()
                                    .put("account", ownAccount)
                                    .put("operation", UUID.randomUUID().toString())
                                    .put("createdAt", System.currentTimeMillis() / 1000L)
                                    .put("visibility", visibility.wire)
                                    .put("content", content.trim())
                                    .put("mediaKind", mediaKind)
                                if (mediaKind == "video") intent.put("videoDurationSeconds", videoDurationSeconds)
                                if (shareCardJson != null) intent.put("shareCard", shareCardJson)
                                val users = audienceUsersText.split(",", "，", " ").map(String::trim).filter(String::isNotEmpty)
                                if (visibility == MomentVisibility.INCLUDE && users.isNotEmpty()) {
                                    intent.put("visibleUsers", JSONArray(users))
                                } else if (visibility == MomentVisibility.EXCLUDE && users.isNotEmpty()) {
                                    intent.put("hiddenUsers", JSONArray(users))
                                }
                                if (locationName.trim().isNotEmpty()) {
                                    intent.put(
                                        "location",
                                        JSONObject()
                                            .put("poiName", locationName.trim())
                                            .put("latitude", pickedLocation?.latitude ?: 0.0)
                                            .put("longitude", pickedLocation?.longitude ?: 0.0),
                                    )
                                }

                                val reply = publishMoment(intent, blobs)
                                val outcome = reply.optJSONObject("momentsPublishOutcome")
                                val status = outcome?.optString("status").orEmpty()
                                when (status) {
                                    "accepted", "published", "ok" -> onPublished()
                                    "needs_review" -> {
                                        notice = "朋友圈已提交，请下拉刷新确认是否发布成功，切勿重复发表。"
                                    }
                                    else -> {
                                        val reason = outcome?.optString("reason")
                                            ?.ifBlank { reply.optString("error") }
                                            .orEmpty()
                                        notice = if (reason.isNotBlank()) "发表未能完成（$reason）。" else "发表未能完成。"
                                    }
                                }
                            } catch (_: Throwable) {
                                notice = "发表失败，请检查网络连接。"
                            } finally {
                                publishing = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showLocationPicker) {
        LocationPickerDialog(
            initialLocation = pickedLocation,
            onDismiss = { showLocationPicker = false },
            onConfirm = { loc ->
                pickedLocation = loc
                locationName = loc.name
                showLocationPicker = false
            },
        )
    }
}

/** 朋友圈评论 / 回复输入弹窗。 */
@Composable
internal fun MomentCommentDialog(
    authorName: String,
    replyToName: String?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    PyDialog(
        onDismiss = onDismiss,
        title = if (replyToName != null) "回复 $replyToName" else "评论 $authorName 的动态",
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(
                enabled = text.trim().isNotEmpty(),
                onClick = { onSubmit(text.trim()) },
            ) { Text("发送") }
        },
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(500) },
            label = { Text("输入评论内容") },
            minLines = 2,
            maxLines = 5,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * 朋友圈互动通知收件箱 (`moments_sync` + `moment_notices_read`)。
 */
@Composable
internal fun MomentsInteractionsInboxScreen(
    callFeature: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val colors = PyTheme.colors
    val type = PyTheme.type
    var loading by remember { mutableStateOf(true) }
    var items by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        loading = true
        runCatching {
            val reply = callFeature(MomentsWriteRequests.syncNotifications())
            val arr = reply.optJSONArray("notices")
                ?: reply.optJSONArray("interactions")
                ?: reply.optJSONObject("momentsSync")?.optJSONArray("notices")
                ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { add(it) }
            }
        }.onSuccess { list ->
            items = list
            val maxTime = list.maxOfOrNull { it.optLong("createdAt", it.optLong("time", 0L)) } ?: 0L
            if (maxTime > 0L) {
                runCatching { callFeature(MomentsWriteRequests.markNoticesRead(maxTime)) }
            }
        }.onFailure {
            notice = "互动通知同步失败。"
        }
        loading = false
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "朋友圈消息", onBack = onBack)
        if (loading) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("正在同步互动通知…", style = type.footnote, color = colors.secondaryText)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                notice?.let { msg -> item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) } }
                if (items.isEmpty()) {
                    item {
                        PyEmptyState(
                            icon = PyIcons.notifications,
                            title = "暂无新的朋友圈互动",
                            description = "点赞、评论与回复通知会在此汇总展示。",
                        )
                    }
                } else {
                    items(items.indices.toList()) { idx ->
                        val item = items[idx]
                        val who = item.optString("nickname").ifBlank { item.optString("username", "好友") }
                        val kind = item.optString("kind")
                        val body = item.optString("content").ifBlank {
                            if (kind == "like") "赞了你的朋友圈" else "与你的朋友圈产生了互动"
                        }
                        PyGroupedCard {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (kind == "like") PyIcons.thumbUp else PyIcons.messages,
                                    contentDescription = null,
                                    tint = colors.accent,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(who, style = type.headline, color = colors.primaryText)
                                    Text(body, style = type.subheadline, color = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
