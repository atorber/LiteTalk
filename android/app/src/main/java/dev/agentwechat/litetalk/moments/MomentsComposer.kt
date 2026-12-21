package dev.agentwechat.litetalk.moments

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 发表通道：由 InboxController 注入（内部换前台租约、写 generation、走 publishMoment ABI）。 */
internal interface MomentsPublishTransport {
    /** 返回 null 表示根本没有提交（会话/租约不可用）；非 null 一律按回执解析。 */
    suspend fun publish(intent: JSONObject, media: List<ByteArray>): JSONObject?
}

/** 已整备好的视频：movie 为 MP4、poster 为 JPEG 封面、seconds 为向上取整的时长。 */
internal class MomentsVideoDraft(
    val movie: ByteArray,
    val poster: ByteArray,
    val seconds: Int,
)

/**
 * 发表状态机：预约 createdAt/operation → 台账落盘 → 只调一次 FFI → 解析回执。
 *
 * 只有 accepted 才清台账并交给页面关闭；rejected/not_submitted/needs_review/异常一律保留台账
 * 并锁住入口，等用户在官方微信核对后手动解锁，绝不自动重发。
 */
internal class MomentsPublisher(
    private val account: String,
    private val ledger: MomentsPublishLedger,
    private val transport: MomentsPublishTransport,
    private val platformContext: () -> JSONObject,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set

    /** 收到明确 accepted：页面观察后关闭并刷新列表。 */
    var accepted by mutableStateOf(false)
        private set

    private var job: Job? = null

    /** 入口是否锁定：有任何未决记录或台账不可用都不能再发表。 */
    val locked: Boolean get() = ledger.hasPending || !ledger.usable

    fun dismissError() {
        error = null
    }

    fun cancel() {
        val running = job
        job = null
        running?.cancel()
        if (busy) {
            busy = false
            ledger.finish("needs_review", null)
            error = tr("发布等待已中断；结果未知，请在官方微信核对后再解除锁定。")
        }
    }

    /** 用户已在官方微信核对过结果：显式解除锁定（不改动任何远端状态）。 */
    fun unlockConfirmed() {
        if (busy) return
        if (ledger.unlockConfirmed()) {
            error = null
            notice = tr("已解除发表锁定。")
        } else {
            error = ledger.error ?: tr("无法更新发表记录。")
        }
    }

    fun submit(
        scope: CoroutineScope,
        text: String,
        images: List<ByteArray>,
        video: MomentsVideoDraft?,
        visibility: String,
        visibleUsers: List<String> = emptyList(),
        hiddenUsers: List<String> = emptyList(),
        remindUsers: List<String> = emptyList(),
    ) {
        if (busy) return
        error = null
        notice = null
        val mediaKind = MomentsPublish.mediaKindOf(images.size, video != null)
        if (mediaKind == null) {
            error = if (video != null) tr("不支持同一条动态同时带图片和视频。") else tr("一条动态最多 9 张图片。")
            return
        }
        if (!ledger.usable) {
            error = ledger.error ?: tr("发表入口不可用。")
            return
        }
        if (ledger.hasPending) {
            error = tr("当前账号有一条发表结果尚待核对，已暂停新的发表。")
            return
        }
        val contentProblem = MomentsPublish.contentProblem(text)
        if (contentProblem != null) {
            error = contentProblem
            return
        }
        if (mediaKind == "none" && text.isBlank()) {
            error = tr("请输入正文，或选择图片/视频后再发表。")
            return
        }
        if (mediaKind == "images") {
            val imageProblem = images.firstNotNullOfOrNull { MomentsPublish.imageProblem(it) }
            if (imageProblem != null) {
                error = imageProblem
                return
            }
        }
        if (video != null) {
            val videoProblem = MomentsPublish.videoProblem(video.movie, video.poster, video.seconds.toLong())
            if (videoProblem != null) {
                error = videoProblem
                return
            }
        }
        val audienceProblem = MomentsPublish.visibilityProblem(visibility, visibleUsers, hiddenUsers, remindUsers)
        if (audienceProblem != null) {
            error = audienceProblem
            return
        }
        val createdAt = ledger.reserveTime(now())
        if (createdAt == null) {
            error = ledger.error ?: tr("无法预约发表时间，未提交。")
            return
        }
        val operation = UUID.randomUUID().toString()
        val intent = try {
            MomentsPublish.intent(
                account = account,
                operation = operation,
                createdAt = createdAt,
                visibility = visibility,
                content = text,
                mediaKind = mediaKind,
                imageCount = images.size,
                videoSeconds = video?.seconds?.toLong() ?: 0L,
                visibleUsers = visibleUsers,
                hiddenUsers = hiddenUsers,
                remindUsers = remindUsers,
                platformContext = platformContext(),
            )
        } catch (failure: Exception) {
            error = tr("发表参数不合法：") + (failure.message ?: "")
            return
        }
        val media = when (mediaKind) {
            "images" -> images
            "video" -> listOfNotNull(video?.movie, video?.poster)
            else -> emptyList()
        }
        if (!ledger.reserve(operation, intent, media.size)) {
            error = ledger.error ?: tr("无法保存发表记录，未提交。")
            return
        }
        busy = true
        var bodyRan = false
        val pendingJob = scope.launch(start = CoroutineStart.LAZY) {
            bodyRan = true
            val ticket = job
            try {
                if (!ledger.markSubmitting()) {
                    ledger.clear()
                    error = tr("无法保存发表记录，未提交。")
                    return@launch
                }
                val reply = transport.publish(intent, media)
                val outcome = if (reply == null) {
                    MomentsPublishOutcome(operation, "not_submitted", null, null, null, null, null, false)
                } else {
                    MomentsPublish.outcome(reply, account, operation)
                }
                if (!ledger.finish(outcome.status, outcome.postID)) {
                    throw IllegalStateException(tr("发表记录无法写入"))
                }
                if (outcome.clearsDraft) {
                    ledger.clear()
                    accepted = true
                    notice = MomentsPublish.outcomeLabel(outcome)
                } else {
                    error = MomentsPublish.outcomeLabel(outcome)
                }
            } catch (cancelled: CancellationException) {
                if (ticket === job) {
                    ledger.finish("needs_review", null)
                    error = tr("发布等待已中断；结果未知，请在官方微信核对后再解除锁定。")
                }
                throw cancelled
            } catch (failure: Exception) {
                ledger.finish("needs_review", null)
                error = tr("连接或结果读取失败，暂未能联系微信核对；已锁定发表入口，不会自动重发。")
            } finally {
                if (ticket === job) {
                    busy = false
                    job = null
                }
            }
        }
        job = pendingJob
        pendingJob.invokeOnCompletion { cause ->
            if (!bodyRan && cause != null) {
                // scope 已取消时协程体一行都不会执行：尚未 markSubmitting，没有发生网络提交，直接丢弃预约。
                ledger.clear()
                busy = false
                job = null
                error = tr("发表页面已关闭，本次尚未提交。")
            }
        }
        pendingJob.start()
    }
}

/**
 * 发表朋友圈页面（P06）：正文（≤16384 字节）+ 1–9 张图片或 1 个视频 + 可见范围。
 *
 * 与 iOS 一致的边界：图片与视频不能混发；视频只收 MP4 且不转码（1–120 秒）。
 * 分享卡片、所在位置、标签部分可见、提醒谁看需要额外选择器，本轮尚未接入。
 */
@Composable
internal fun MomentsComposerScreen(
    ledger: MomentsPublishLedger,
    publisher: MomentsPublisher,
    onPublished: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    var text by remember { mutableStateOf("") }
    var images by remember { mutableStateOf<List<ByteArray>>(emptyList()) }
    var video by remember { mutableStateOf<MomentsVideoDraft?>(null) }
    var visibility by remember { mutableStateOf("friends") }
    var confirming by remember { mutableStateOf(false) }
    var visibilityOpen by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var importMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(publisher.accepted) { if (publisher.accepted) onPublished() }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MomentsPublish.MAX_IMAGES),
    ) { uris ->
        if (uris.isNotEmpty()) {
            if (video != null) {
                importMessage = tr("请先移除视频，一条动态不能同时带图片和视频。")
            } else {
                val remaining = MomentsPublish.MAX_IMAGES - images.size
                if (remaining <= 0) {
                    importMessage = tr("最多只能选择 9 张图片。")
                } else {
                    importing = true
                    importMessage = null
                    scope.launch {
                        val added = ArrayList<ByteArray>()
                        var failure: String? = null
                        for (uri in uris.take(remaining)) {
                            when (val ready = MomentsOutgoingMedia.picture(context, uri)) {
                                is MomentsMediaReady.Picture -> added.add(ready.jpeg)
                                is MomentsMediaReady.Rejected -> if (failure == null) failure = ready.reason
                                else -> Unit
                            }
                        }
                        images = images + added
                        importing = false
                        importMessage = if (failure == null) null else tr("部分图片未能加入：") + failure
                    }
                }
            }
        }
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            if (images.isNotEmpty()) {
                importMessage = tr("请先移除图片，一条动态不能同时带图片和视频。")
            } else {
                importing = true
                importMessage = null
                scope.launch {
                    when (val ready = MomentsOutgoingMedia.video(context, uri)) {
                        is MomentsMediaReady.Video -> video = ready.draft
                        is MomentsMediaReady.Rejected -> importMessage = ready.reason
                        else -> importMessage = tr("视频不可用。")
                    }
                    importing = false
                }
            }
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = tr("发表朋友圈"),
            onBack = { if (!publisher.busy) onClose() },
            actions = {
                TextButton(
                    onClick = { confirming = true },
                    enabled = !publisher.busy && !importing && !publisher.locked,
                ) {
                    Text(tr("发表"), style = type.headline, color = if (publisher.locked) colors.tertiaryText else colors.accent)
                }
            },
        )
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!ledger.usable) {
                PyWarningCard(ledger.error ?: tr("发表操作记录不可用，已停用发表。"))
            } else if (ledger.hasPending) {
                PyWarningCard(tr("当前账号有一条发表结果尚待核对，已暂停新的发表。请先在官方微信确认结果。"))
                PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                    MomentActionRow(
                        title = tr("已核对，解除发表锁定"),
                        onClick = publisher::unlockConfirmed,
                        enabled = !publisher.busy,
                        icon = PyIcons.check,
                        chevron = false,
                    )
                }
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                label = { Text(tr("这一刻的想法……")) },
                minLines = 5,
                enabled = !publisher.busy,
                isError = MomentsPublish.contentProblem(text) != null,
                supportingText = {
                    Text(
                        text.toByteArray().size.toString() + " / " + MomentsPublish.MAX_CONTENT_BYTES + tr(" 字节"),
                        style = type.footnote,
                    )
                },
            )
            if (images.isNotEmpty() || video != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    images.take(3).forEach { jpeg ->
                        MediaThumb(jpeg, enabled = !publisher.busy) { images = images - jpeg }
                    }
                    video?.let { draft ->
                        MediaThumb(draft.poster, enabled = !publisher.busy) { video = null }
                    }
                }
                if (images.size > 3) {
                    Text(
                        tr("已选 ") + images.size + tr(" 张图片（") + MomentsPublish.MAX_IMAGES + tr(" 张以内）"),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                }
                video?.let {
                    Text(
                        tr("视频 ") + it.seconds + tr(" 秒（MP4，不转码）"),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                }
            }
            PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                if (video == null && images.size < MomentsPublish.MAX_IMAGES) {
                    MomentActionRow(
                        title = if (images.isEmpty()) tr("添加图片") else tr("继续添加图片"),
                        onClick = {
                            importMessage = null
                            imagePicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                        enabled = !publisher.busy && !importing,
                        icon = PyIcons.image,
                    )
                    PyRowDivider()
                }
                if (images.isEmpty()) {
                    MomentActionRow(
                        title = if (video == null) tr("添加视频") else tr("替换视频"),
                        onClick = {
                            importMessage = null
                            videoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly),
                            )
                        },
                        enabled = !publisher.busy && !importing,
                        icon = PyIcons.video,
                    )
                    PyRowDivider()
                }
                MomentActionRow(
                    title = tr("谁可以看：") + visibilityLabel(visibility),
                    onClick = { visibilityOpen = true },
                    enabled = !publisher.busy,
                    icon = PyIcons.contacts,
                )
            }
            importMessage?.let {
                Text(
                    it,
                    style = type.footnote,
                    color = colors.destructive,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                )
            }
            if (importing) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp))
                    Text(tr("正在整备媒体（本机压缩，不上传）……"), style = type.footnote, color = colors.secondaryText)
                }
            }
            publisher.error?.let {
                Text(
                    it,
                    style = type.footnote,
                    color = colors.destructive,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                )
            }
            publisher.notice?.let {
                Text(
                    it,
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                )
            }
            if (publisher.busy) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp))
                    Text(tr("正在发表……结果确认前请勿重发。"), style = type.footnote, color = colors.secondaryText)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (visibilityOpen) {
        AlertDialog(
            onDismissRequest = { visibilityOpen = false },
            title = { Text(tr("谁可以看")) },
            text = {
                Column {
                    VisibilityChoice(tr("所有朋友可见"), visibility == "friends") {
                        visibility = "friends"
                        visibilityOpen = false
                    }
                    VisibilityChoice(tr("仅自己可见"), visibility == "only_me") {
                        visibility = "only_me"
                        visibilityOpen = false
                    }
                }
            },
            confirmButton = { TextButton(onClick = { visibilityOpen = false }) { Text(tr("关闭")) } },
        )
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(tr("只发表一次这条朋友圈？")) },
            text = { Text(tr("发表不会自动重发；若结果未知，入口会被锁定，需要你在官方微信核对后手动解锁。")) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirming = false
                        publisher.submit(scope, text, images, video, visibility)
                    },
                ) { Text(tr("确认发表")) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(tr("取消")) } },
        )
    }
}

internal fun visibilityLabel(value: String): String = when (value) {
    "only_me" -> tr("仅自己")
    "visible_to" -> tr("部分可见")
    "hidden_from" -> tr("不给谁看")
    else -> tr("所有朋友")
}

@Composable
internal fun PyWarningCard(message: String) {
    val colors = PyTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.warning.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(message, style = PyTheme.type.footnote, color = colors.warning)
    }
}

@Composable
private fun VisibilityChoice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(if (selected) "●" else "○", color = PyTheme.colors.accent)
        Text(label, style = PyTheme.type.body)
    }
}

@Composable
private fun MediaThumb(jpeg: ByteArray, enabled: Boolean = true, onRemove: () -> Unit) {
    val colors = PyTheme.colors
    val bitmap by produceState<ImageBitmap?>(null, jpeg) {
        value = withContext(Dispatchers.IO) {
            runCatching { android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap() }
                .getOrNull()
        }
    }
    Box(Modifier.size(88.dp).clip(RoundedCornerShape(10.dp)).background(colors.groupedBackground)) {
        bitmap?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        Text(
            "×",
            style = PyTheme.type.headline,
            color = colors.primaryText,
            modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                .clip(RoundedCornerShape(50))
                .background(colors.cardBackground.copy(alpha = 0.85f))
                .clickable(enabled = enabled, onClick = onRemove)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
