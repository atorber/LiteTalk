package dev.agentwechat.litetalk.calls.video

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agentwechat.litetalk.calls.CallDisplay
import dev.agentwechat.litetalk.calls.formatElapsed
import dev.agentwechat.litetalk.chat.ContactCardChoice
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.delay

/**
 * V03/V05 视频通话界面入口。
 *
 * 三个可单独组合的部件：
 *  - [CallVideoDockedStage]：贴顶的停靠视频区（166dp 高，14dp 圆角），自带全屏/缩成小窗按钮；
 *  - [CallVideoFullscreen]：全屏视频通话页（含暂停接收、静音/免提/镜头/翻转/邀请/结束、系统画中画）；
 *  - [CallVideoFloatingOverlay]：应用内 176dp 可拖动小窗（覆盖在任意页面之上）。
 * 以及一次性接线用的 [CallVideoHost]（按 [VideoCallPresentation.mode] 在三种模式间切换）。
 *
 * 视频表面是 TextureView：远程画面由 MediaCodec 解码后直接渲染到 Surface，
 * 本机预览来自 Camera2 的重复请求。所有几何变换在 [CallVideoTransform] 的纯函数里。
 */

// ---------------------------------------------------------------------------
// 画面表面
// ---------------------------------------------------------------------------

@Composable
private fun rememberDisplayRotationDegrees(): Int {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(configuration) {
        val activity = context.findCallActivity()
        val rotation = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity?.display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                activity?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
            }
        } catch (_: Exception) {
            Surface.ROTATION_0
        }
        when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
}

/** 对方画面：解码器输出直接画到 TextureView 的 Surface 上。 */
@Composable
private fun RemoteVideoSurface(session: CallVideoSession, modifier: Modifier = Modifier) {
    val remote = session.state.remote
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    AndroidView(
        modifier = modifier.onSizeChanged { viewport = it },
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        session.setRemoteSurface(Surface(st))
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        session.setRemoteSurface(null)
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        update = { view ->
            if (viewport.width > 0 && viewport.height > 0) {
                val values = CallVideoTransform.cover(
                    viewWidth = viewport.width.toFloat(),
                    viewHeight = viewport.height.toFloat(),
                    videoWidth = remote.aspectRatio * 1000f,
                    videoHeight = 1000f,
                    rotationDegrees = remote.rotation,
                    mirror = false,
                )
                val matrix = Matrix()
                matrix.setValues(values)
                view.setTransform(matrix)
            }
        },
    )
}

/** 本机预览：Camera2 preview 的 Surface；镜像/旋转按当前镜头与屏幕方向计算。 */
@Composable
private fun LocalPreviewSurface(session: CallVideoSession, modifier: Modifier = Modifier) {
    val state = session.state
    val displayRotation = rememberDisplayRotationDegrees()
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    AndroidView(
        modifier = modifier.onSizeChanged { viewport = it },
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        session.setLocalPreviewSurface(Surface(st))
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        session.setLocalPreviewSurface(null)
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        update = { view ->
            if (viewport.width > 0 && viewport.height > 0) {
                val rotation = session.previewRotationDegrees(displayRotation)
                val values = CallVideoTransform.cover(
                    viewWidth = viewport.width.toFloat(),
                    viewHeight = viewport.height.toFloat(),
                    // 编码器固定请求 640×480 的相机输出（4:3）。
                    videoWidth = 4000f,
                    videoHeight = 3000f,
                    rotationDegrees = rotation,
                    mirror = state.frontCamera,
                )
                val matrix = Matrix()
                matrix.setValues(values)
                view.setTransform(matrix)
            }
        },
    )
}

/** 黑底 + 对方画面 +「等待对方视频…」等占位文案。 */
@Composable
private fun VideoBackdrop(session: CallVideoSession, modifier: Modifier = Modifier) {
    val state = session.state
    val placeholder = callVideoStagePlaceholder(
        conference = session.conference,
        remotePaused = state.remotePaused,
        hasVideo = state.remote.hasVideo,
    )
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        RemoteVideoSurface(session, Modifier.fillMaxSize())
        if (placeholder != null) {
            Text(
                text = placeholder,
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(12.dp),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 小控件
// ---------------------------------------------------------------------------

@Composable
private fun RoundIconButton(
    onClick: () -> Unit,
    contentDescription: String,
    icon: ImageVector,
    enabled: Boolean = true,
    tint: Color = Color.White,
    size: androidx.compose.ui.unit.Dp = 36.dp,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0x66000000))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else tint.copy(alpha = 0.35f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun VideoControl(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color = Color.White,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .widthIn(min = 56.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (enabled) tint else tint.copy(alpha = 0.35f),
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            color = if (enabled) tint else tint.copy(alpha = 0.35f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 停靠/全屏里共用的镜头开关胶囊：文案直接来自 [CallCameraStatus.title]。 */
@Composable
private fun CameraToggleCapsule(session: CallVideoSession) {
    val status = session.state.camera
    val label = status.title
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0x88000000))
            .clickable(enabled = status.canToggle) { session.toggleCamera() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (status.wantsOn) Icons.Filled.VideocamOff else Icons.Filled.Videocam,
            contentDescription = label,
            tint = if (status.canToggle) Color.White else Color.White.copy(alpha = 0.45f),
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            color = if (status.canToggle) Color.White else Color.White.copy(alpha = 0.45f),
            fontSize = 12.sp,
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------------------
// 停靠视频区（通话页顶部）
// ---------------------------------------------------------------------------

@Composable
internal fun CallVideoDockedStage(
    session: CallVideoSession,
    display: CallDisplay,
    presentation: VideoCallPresentation,
    onPresentationChange: (VideoCallPresentation) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = session.state
    val callId = display.id
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .height(166.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black),
    ) {
        VideoBackdrop(session, Modifier.fillMaxSize())
        Row(Modifier.align(Alignment.TopStart).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            RoundIconButton(
                onClick = { onPresentationChange(presentation.select(VideoCallMode.FULLSCREEN, callId, callId)) },
                contentDescription = tr("全屏"),
                icon = Icons.Filled.Fullscreen,
            )
            RoundIconButton(
                onClick = { onPresentationChange(presentation.select(VideoCallMode.FLOATING, callId, callId)) },
                contentDescription = tr("缩到应用内小窗"),
                icon = Icons.Filled.PictureInPictureAlt,
            )
        }
        if (state.camera == CallCameraStatus.ON) {
            LocalPreviewSurface(
                session,
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .width(62.dp)
                    .height(81.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .semantics { contentDescription = tr("本机镜头预览") },
            )
        }
        Row(
            modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.camera == CallCameraStatus.ON) {
                RoundIconButton(
                    onClick = { session.switchCamera() },
                    contentDescription = tr("翻转镜头"),
                    icon = Icons.Filled.FlipCameraAndroid,
                )
            }
            CameraToggleCapsule(session)
        }
    }
}

// ---------------------------------------------------------------------------
// 全屏视频通话
// ---------------------------------------------------------------------------

@Composable
internal fun CallVideoFullscreen(
    session: CallVideoSession,
    display: CallDisplay,
    presentation: VideoCallPresentation,
    onPresentationChange: (VideoCallPresentation) -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onInvite: (List<String>) -> Unit,
    onReturnToChat: () -> Unit,
    candidates: List<ContactCardChoice> = emptyList(),
    notice: String? = null,
    modifier: Modifier = Modifier,
) {
    val state = session.state
    val colors = PyTheme.colors
    val type = PyTheme.type
    val context = LocalContext.current
    val activity = remember(context) { context.findCallActivity() }
    val callId = display.id
    var inviteOpen by remember(callId) { mutableStateOf(false) }
    var elapsed by remember(callId) { mutableIntStateOf(0) }

    LaunchedEffect(callId) {
        while (true) {
            delay(1000)
            elapsed++
        }
    }

    val pauseLabel = if (state.remotePaused) {
        if (display.conference) tr("恢复接收群视频") else tr("恢复接收对方视频")
    } else {
        if (display.conference) tr("暂停接收群视频") else tr("暂停接收对方视频")
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = {
                    onPresentationChange(presentation.select(VideoCallMode.FLOATING, callId, callId))
                    onReturnToChat()
                }) {
                    Icon(PyIcons.back, contentDescription = tr("返回聊天并保留小窗"), tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = display.name.ifBlank { tr("视频通话") },
                        color = Color.White,
                        style = type.headline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = (if (display.conference) tr("群视频通话") else tr("视频通话")) +
                            " · " + formatElapsed(elapsed),
                        color = Color.White.copy(alpha = 0.7f),
                        style = type.footnote,
                    )
                }
                IconButton(
                    onClick = { if (activity != null) CallVideoPip.enter(activity) },
                    enabled = state.remote.hasVideo,
                ) {
                    Icon(
                        imageVector = Icons.Filled.PictureInPictureAlt,
                        contentDescription = tr("系统画中画"),
                        tint = if (state.remote.hasVideo) Color.White else Color.White.copy(alpha = 0.3f),
                    )
                }
                IconButton(onClick = {
                    onPresentationChange(presentation.select(VideoCallMode.DOCKED, callId, callId))
                }) {
                    Icon(
                        imageVector = Icons.Filled.FullscreenExit,
                        contentDescription = tr("退出全屏，恢复顶部视频"),
                        tint = Color.White,
                    )
                }
            }

            Box(Modifier.fillMaxWidth().weight(1f)) {
                VideoBackdrop(session, Modifier.fillMaxSize())
                Box(Modifier.align(Alignment.TopEnd).padding(10.dp)) {
                    Text(
                        text = pauseLabel,
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0x88000000))
                            .clickable { session.setRemotePaused(!state.remotePaused) }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                if (state.camera == CallCameraStatus.ON) {
                    LocalPreviewSurface(
                        session,
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp)
                            .width(88.dp)
                            .height(115.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .semantics { contentDescription = tr("本机镜头预览") },
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                VideoControl(
                    label = if (display.speakerEnabled) tr("关闭免提") else tr("打开免提"),
                    icon = if (display.speakerEnabled) Icons.Filled.VolumeUp else Icons.Filled.VolumeOff,
                    onClick = onToggleSpeaker,
                )
                VideoControl(
                    label = if (display.muted) tr("取消静音") else tr("静音"),
                    icon = if (display.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
                    onClick = onToggleMute,
                )
                VideoControl(
                    label = state.camera.title,
                    icon = if (state.camera.wantsOn) Icons.Filled.VideocamOff else Icons.Filled.Videocam,
                    onClick = { session.toggleCamera() },
                    enabled = state.camera.canToggle,
                )
                if (state.camera == CallCameraStatus.ON) {
                    VideoControl(
                        label = tr("翻转镜头"),
                        icon = Icons.Filled.FlipCameraAndroid,
                        onClick = { session.switchCamera() },
                    )
                }
                if (display.conference) {
                    VideoControl(
                        label = tr("邀请群成员"),
                        icon = Icons.Filled.GroupAdd,
                        onClick = { inviteOpen = true },
                    )
                }
                VideoControl(
                    label = if (display.conference) tr("离开群通话") else tr("结束通话"),
                    icon = Icons.Filled.CallEnd,
                    onClick = onHangup,
                    tint = colors.destructive,
                )
            }
        }

        if (notice != null) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 60.dp, start = 20.dp, end = 20.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xCC333333))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(text = notice, color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center)
            }
        }
    }

    if (inviteOpen) {
        CallVideoInviteDialog(
            candidates = candidates.filter { it.username !in display.invitedMembers },
            onPick = {
                inviteOpen = false
                onInvite(it)
            },
            onClose = { inviteOpen = false },
        )
    }
}

/** 「邀请群成员」：与 CallUi 的邀请弹窗相同的数据与文案（那个是 private，不能直接复用）。 */
@Composable
private fun CallVideoInviteDialog(
    candidates: List<ContactCardChoice>,
    onPick: (List<String>) -> Unit,
    onClose: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var selected by remember { mutableStateOf(setOf<String>()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(tr("邀请成员"), style = type.headline) },
        text = {
            if (candidates.isEmpty()) {
                Text(tr("本机通讯录缓存里没有可邀请的联系人。"), style = type.footnote, color = colors.secondaryText)
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(candidates, key = { it.username }) { choice ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = PyDim.minTouch)
                                .clickable {
                                    selected = if (choice.username in selected) {
                                        selected - choice.username
                                    } else {
                                        selected + choice.username
                                    }
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = choice.username in selected,
                                onCheckedChange = { checked ->
                                    selected = if (checked) selected + choice.username else selected - choice.username
                                },
                            )
                            Text(
                                text = choice.name.ifBlank { choice.username },
                                style = type.body,
                                color = colors.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPick(selected.toList()) }, enabled = selected.isNotEmpty()) {
                Text(tr("邀请 "), color = colors.accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(tr("取消"), color = colors.secondaryText) }
        },
    )
}

// ---------------------------------------------------------------------------
// 应用内悬浮小窗
// ---------------------------------------------------------------------------

@Composable
internal fun CallVideoFloatingOverlay(
    session: CallVideoSession,
    display: CallDisplay,
    presentation: VideoCallPresentation,
    onPresentationChange: (VideoCallPresentation) -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = session.state
    val colors = PyTheme.colors
    val callId = display.id
    val density = LocalDensity.current.density
    BoxWithConstraints(modifier.fillMaxSize()) {
        val layout = remember(maxWidth, maxHeight) { FloatingCallLayout(maxWidth.value, maxHeight.value) }
        if (layout.isUsable) {
            val anchor = presentation.anchor(callId)
            var drag by remember(callId) { mutableStateOf(FloatingPoint(0f, 0f)) }
            val center = layout.center(anchor, drag)
            val name = display.name.ifBlank { tr("通话") }
            val dragModifier = Modifier.pointerInput(callId, layout, anchor) {
                detectDragGestures(
                    onDragStart = { drag = FloatingPoint(0f, 0f) },
                    onDrag = { change, amount ->
                        change.consume()
                        drag = FloatingPoint(drag.x + amount.x / density, drag.y + amount.y / density)
                    },
                    onDragEnd = {
                        val at = layout.center(anchor, drag)
                        val snapped = layout.snapped(at, anchor)
                        drag = FloatingPoint(0f, 0f)
                        onPresentationChange(presentation.move(snapped, callId, callId))
                    },
                    onDragCancel = { drag = FloatingPoint(0f, 0f) },
                )
            }
            Box(
                Modifier
                    .offset(
                        x = (center.x - layout.cardWidth / 2f).dp,
                        y = (center.y - layout.cardHeight / 2f).dp,
                    )
                    .width(layout.cardWidth.dp)
                    .height(layout.cardHeight.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .background(Color(0xF0111111)),
            ) {
                Column(Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .then(dragModifier)
                            .semantics { contentDescription = tr("移动视频小窗，{0}", name) }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DragIndicator,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.5f),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = name,
                            color = Color.White,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (state.camera == CallCameraStatus.ON) {
                            Icon(
                                imageVector = Icons.Filled.Videocam,
                                contentDescription = tr("本机镜头已开启"),
                                tint = Color(0xFF4FD1C5),
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        if (!layout.showsVideo) {
                            RoundIconButton(
                                onClick = { onPresentationChange(presentation.select(VideoCallMode.FULLSCREEN, callId, callId)) },
                                contentDescription = tr("全屏观看"),
                                icon = Icons.Filled.Fullscreen,
                                size = 32.dp,
                            )
                            RoundIconButton(
                                onClick = { onPresentationChange(presentation.select(VideoCallMode.DOCKED, callId, callId)) },
                                contentDescription = tr("还原顶部视频"),
                                icon = Icons.Filled.PictureInPictureAlt,
                                size = 32.dp,
                            )
                        }
                    }
                    if (layout.showsVideo) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .semantics { contentDescription = tr("全屏观看{0}的视频", name) }
                                    .clickable {
                                        onPresentationChange(presentation.select(VideoCallMode.FULLSCREEN, callId, callId))
                                    },
                            ) {
                                VideoBackdrop(session, Modifier.fillMaxSize())
                            }
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                RoundIconButton(
                                    onClick = onToggleMute,
                                    contentDescription = if (display.muted) tr("打开麦克风") else tr("静音麦克风"),
                                    icon = if (display.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
                                    size = 32.dp,
                                )
                                RoundIconButton(
                                    onClick = {
                                        onPresentationChange(presentation.select(VideoCallMode.DOCKED, callId, callId))
                                    },
                                    contentDescription = tr("还原顶部视频"),
                                    icon = Icons.Filled.FullscreenExit,
                                    size = 32.dp,
                                )
                                RoundIconButton(
                                    onClick = onHangup,
                                    contentDescription = if (display.conference) tr("离开群通话") else tr("结束通话"),
                                    icon = Icons.Filled.CallEnd,
                                    tint = colors.destructive,
                                    size = 32.dp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 一次接好的宿主：按 presentation.mode 分发 + 生命周期 + Android 画中画
// ---------------------------------------------------------------------------

@Composable
internal fun CallVideoHost(
    session: CallVideoSession,
    display: CallDisplay,
    presentation: VideoCallPresentation,
    onPresentationChange: (VideoCallPresentation) -> Unit,
    candidates: List<ContactCardChoice>,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onInvite: (List<String>) -> Unit,
    onReturnToChat: () -> Unit,
    notice: String? = null,
    modifier: Modifier = Modifier,
    voiceContent: @Composable () -> Unit,
) {
    val callId = display.id
    val mode = presentation.layout(callId)
    val context = LocalContext.current
    val activity = remember(context) { context.findCallActivity() }
    val inPip = rememberInPictureInPictureMode()
    val state = session.state

    CallVideoLifecycleEffect(session)

    val canPip = state.remote.hasVideo && state.foreground
    DisposableEffect(activity, canPip) {
        CallVideoPip.setAutoEnter(activity, canPip)
        onDispose { CallVideoPip.setAutoEnter(activity, false) }
    }

    if (inPip) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            VideoBackdrop(session, Modifier.fillMaxSize())
        }
        return
    }

    when (mode) {
        VideoCallMode.FULLSCREEN -> CallVideoFullscreen(
            session = session,
            display = display,
            presentation = presentation,
            onPresentationChange = onPresentationChange,
            onHangup = onHangup,
            onToggleMute = onToggleMute,
            onToggleSpeaker = onToggleSpeaker,
            onInvite = onInvite,
            onReturnToChat = onReturnToChat,
            candidates = candidates,
            notice = notice,
            modifier = modifier,
        )

        VideoCallMode.DOCKED -> Column(modifier.fillMaxSize()) {
            CallVideoDockedStage(session, display, presentation, onPresentationChange)
            Box(Modifier.fillMaxWidth().weight(1f)) { voiceContent() }
        }

        VideoCallMode.FLOATING -> Box(modifier.fillMaxSize()) {
            voiceContent()
            CallVideoFloatingOverlay(
                session = session,
                display = display,
                presentation = presentation,
                onPresentationChange = onPresentationChange,
                onHangup = onHangup,
                onToggleMute = onToggleMute,
            )
        }
    }
}

/** 布局状态的小助手：换通话时自动回到 DOCKED + 初始锚点。 */
@Composable
internal fun rememberCallVideoPresentation(callID: String?): MutableState<VideoCallPresentation> {
    val holder = remember { mutableStateOf(VideoCallPresentation()) }
    holder.value = holder.value.observe(callID)
    return holder
}

/**
 * 便捷创建：在组合内持有一个 [CallVideoSession]，首次组合时 start()，离开组合时 close()。
 * 如果需要 session 跨页面存活（悬浮小窗/通话中聊天），请把 session 放到 CallController 之类的
 * 长生命周期宿主里，不要用这个。
 */
@Composable
internal fun rememberCallVideoSession(
    port: Long,
    conference: Boolean,
    callTitle: String,
    onNotice: (String?) -> Unit,
): CallVideoSession {
    val context = LocalContext.current
    val notice = rememberUpdatedState(onNotice)
    val session = remember(port) {
        CallVideoSession(context, port, conference, callTitle) { message -> notice.value(message) }
    }
    DisposableEffect(session) {
        session.start()
        onDispose { session.close() }
    }
    return session
}
