package dev.agentwechat.litetalk.call

import android.Manifest
import android.content.pm.PackageManager
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * Full-screen VoIP overlay, Picture-in-Picture compact view, and floating mini
 * pill hosted above the workspace shell whenever a 1:1 call is active.
 */
@Composable
internal fun CallOverlayHost(
    controller: CallController,
    onRequestEnterPip: () -> Unit,
) {
    val active = controller.session ?: return
    val context = LocalContext.current

    var permissionsChecked by remember(active.id) { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permissionsChecked = true
    }

    LaunchedEffect(active.id, active.isVideo) {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (active.isVideo &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.CAMERA)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            permissionsChecked = true
        }
    }

    if (controller.inPipMode) {
        PipCompactCallView(active = active, controller = controller)
        return
    }

    if (active.isMinimized) {
        MinimizedCallFloatingPill(
            active = active,
            onExpand = { controller.setMinimized(false) },
            onHangUp = { controller.hangUp() },
        )
        return
    }

    FullScreenCallView(
        active = active,
        controller = controller,
        onRequestEnterPip = onRequestEnterPip,
    )
}

@Composable
private fun FullScreenCallView(
    active: ActiveCallSession,
    controller: CallController,
    onRequestEnterPip: () -> Unit,
) {
    val bgBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF14191F), Color(0xFF1D2733), Color(0xFF0E1318)),
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgBrush),
    ) {
        if (active.isVideo && (active.phase == CallPhase.Active || active.phase == CallPhase.Connecting)) {
            CallSurfacePreview(
                modifier = Modifier.fillMaxSize(),
                zOrderMediaOverlay = false,
                onSurfaceChanged = { controller.attachRemoteSurface(it) },
            )
        }

        // Top controls bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallGlassAction(
                    icon = PyIcons.arrowDown,
                    contentDescription = "最小化",
                    onClick = { controller.setMinimized(true) },
                )
                if (active.isVideo && active.phase == CallPhase.Active) {
                    SmallGlassAction(
                        icon = PyIcons.pip,
                        contentDescription = "画中画",
                        onClick = onRequestEnterPip,
                    )
                }
            }
            Text(
                text = when {
                    active.isConference && active.isVideo -> "群视频会议"
                    active.isConference -> "群语音会议"
                    active.isVideo -> "视频通话"
                    else -> "语音通话"
                },
                style = PyTheme.type.footnote,
                color = Color.White.copy(alpha = 0.85f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallGlassAction(
                    icon = PyIcons.info,
                    contentDescription = "通话诊断",
                    onClick = { controller.queryCallDiagnostics() },
                )
                if (active.isVideo && active.isCameraEnabled) {
                    SmallGlassAction(
                        icon = PyIcons.cameraSwitch,
                        contentDescription = "切换摄像头",
                        onClick = { controller.switchCamera() },
                    )
                }
            }
        }

        // Local self-preview PiP window for active video calls
        if (active.isVideo && active.isCameraEnabled && active.phase != CallPhase.Ended) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 64.dp, end = 16.dp)
                    .size(width = 104.dp, height = 148.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF232C37)),
            ) {
                CallSurfacePreview(
                    modifier = Modifier.fillMaxSize(),
                    zOrderMediaOverlay = true,
                    onSurfaceChanged = { controller.attachLocalPreviewSurface(it) },
                )
            }
        }

        // Center peer identity & timer (hidden during active video except subtle top info)
        if (!active.isVideo || active.phase != CallPhase.Active) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(92.dp)
                        .clip(CircleShape)
                        .background(PyTheme.colors.accent.copy(alpha = 0.28f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = active.peerName.take(1).uppercase(),
                        color = Color.White,
                        fontSize = 36.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(modifier = Modifier.height(18.dp))
                Text(
                    text = active.peerName,
                    style = PyTheme.type.largeTitle,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (active.phase == CallPhase.Active) {
                        formatCallDuration(active.elapsedSeconds)
                    } else {
                        active.statusText
                    },
                    style = PyTheme.type.subheadline,
                    color = Color.White.copy(alpha = 0.78f),
                )
                if (!active.diagnostic.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = active.diagnostic,
                        style = PyTheme.type.caption,
                        color = Color(0xFFFFB74D),
                    )
                }
                if (!active.diagnosticsSummary.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = active.diagnosticsSummary,
                        style = PyTheme.type.caption,
                        color = Color(0xFF90CAF9),
                    )
                }
            }
        } else {
            // Subtle floating name + duration over active video
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(top = 68.dp, start = 18.dp),
            ) {
                Text(
                    text = active.peerName,
                    style = PyTheme.type.headline,
                    color = Color.White,
                )
                Text(
                    text = formatCallDuration(active.elapsedSeconds),
                    style = PyTheme.type.footnote,
                    color = Color.White.copy(alpha = 0.85f),
                )
                if (!active.diagnosticsSummary.isNullOrBlank()) {
                    Text(
                        text = active.diagnosticsSummary,
                        style = PyTheme.type.caption,
                        color = Color(0xFF90CAF9),
                    )
                }
            }
        }

        // Bottom control cluster
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (active.isConference && active.participants.isNotEmpty() && active.phase != CallPhase.Ended) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(active.participants, key = { "${it.ticket}:${it.identity}" }) { participant ->
                        val watching = participant.ticket > 0 && active.watchingTicket == participant.ticket
                        Column(
                            modifier = Modifier
                                .width(72.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (watching) Color(0xFF07C160).copy(alpha = 0.35f)
                                    else Color.White.copy(alpha = 0.14f),
                                )
                                .border(
                                    width = if (watching) 1.5.dp else 0.5.dp,
                                    color = if (watching) Color(0xFF07C160) else Color.White.copy(alpha = 0.2f),
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .clickable(enabled = participant.ticket > 0) {
                                    controller.selectConferenceWatchTarget(participant.ticket)
                                }
                                .padding(vertical = 8.dp, horizontal = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.22f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = participant.displayName.take(1).uppercase(),
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = participant.displayName,
                                color = Color.White,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            when (active.phase) {
                CallPhase.Incoming -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CallRoundControl(
                            icon = PyIcons.callEnd,
                            label = "拒接",
                            containerColor = Color(0xFFE53935),
                            contentColor = Color.White,
                            sizeDp = 68,
                            onClick = { controller.declineIncomingCall() },
                        )
                        CallRoundControl(
                            icon = if (active.isVideo) PyIcons.video else PyIcons.call,
                            label = "接听",
                            containerColor = Color(0xFF07C160),
                            contentColor = Color.White,
                            sizeDp = 68,
                            onClick = { controller.answerIncomingCall() },
                        )
                    }
                }
                CallPhase.Ended -> {
                    CallRoundControl(
                        icon = PyIcons.close,
                        label = "关闭",
                        containerColor = Color.White.copy(alpha = 0.18f),
                        contentColor = Color.White,
                        sizeDp = 62,
                        onClick = { controller.dismissEnded() },
                    )
                }
                else -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        CallRoundControl(
                            icon = if (active.isMuted) PyIcons.micOff else PyIcons.voice,
                            label = if (active.isMuted) "已静音" else "静音",
                            containerColor = if (active.isMuted) Color.White else Color.White.copy(alpha = 0.16f),
                            contentColor = if (active.isMuted) Color(0xFF14191F) else Color.White,
                            onClick = { controller.toggleMute() },
                        )
                        CallRoundControl(
                            icon = PyIcons.speaker,
                            label = if (active.isSpeakerOn) "免提开" else "免提",
                            containerColor = if (active.isSpeakerOn) Color.White else Color.White.copy(alpha = 0.16f),
                            contentColor = if (active.isSpeakerOn) Color(0xFF14191F) else Color.White,
                            onClick = { controller.toggleSpeaker() },
                        )
                        if (active.isVideo) {
                            CallRoundControl(
                                icon = if (active.isCameraEnabled) PyIcons.video else PyIcons.videoOff,
                                label = if (active.isCameraEnabled) "摄像头开" else "摄像头关",
                                containerColor = if (active.isCameraEnabled) {
                                    Color.White.copy(alpha = 0.16f)
                                } else {
                                    Color.White
                                },
                                contentColor = if (active.isCameraEnabled) Color.White else Color(0xFF14191F),
                                onClick = { controller.toggleCamera() },
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(28.dp))
                    CallRoundControl(
                        icon = PyIcons.callEnd,
                        label = "挂断",
                        containerColor = Color(0xFFE53935),
                        contentColor = Color.White,
                        sizeDp = 68,
                        onClick = { controller.hangUp() },
                    )
                }
            }
        }
    }
}

@Composable
private fun PipCompactCallView(
    active: ActiveCallSession,
    controller: CallController,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF10151C)),
    ) {
        if (active.isVideo) {
            CallSurfacePreview(
                modifier = Modifier.fillMaxSize(),
                zOrderMediaOverlay = false,
                onSurfaceChanged = { controller.attachRemoteSurface(it) },
            )
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            Text(
                text = active.peerName,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = formatCallDuration(active.elapsedSeconds),
                color = Color.White.copy(alpha = 0.8f),
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun MinimizedCallFloatingPill(
    active: ActiveCallSession,
    onExpand: () -> Unit,
    onHangUp: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(top = 60.dp, end = 14.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        ComposeSurface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF07C160),
            shadowElevation = 6.dp,
            modifier = Modifier.clickable(onClick = onExpand),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (active.isVideo) PyIcons.video else PyIcons.call,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
                Column {
                    Text(
                        text = active.peerName,
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (active.phase == CallPhase.Active) {
                            formatCallDuration(active.elapsedSeconds)
                        } else {
                            active.statusText
                        },
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                    )
                }
                Spacer(modifier = Modifier.width(2.dp))
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFE53935))
                        .clickable(onClick = onHangUp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PyIcons.callEnd,
                        contentDescription = "挂断",
                        tint = Color.White,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SmallGlassAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.16f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun CallRoundControl(
    icon: ImageVector,
    label: String,
    containerColor: Color,
    contentColor: Color,
    sizeDp: Int = 58,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(CircleShape)
                .background(containerColor)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            style = PyTheme.type.caption,
            color = Color.White.copy(alpha = 0.88f),
        )
    }
}

@Composable
private fun CallSurfacePreview(
    modifier: Modifier,
    zOrderMediaOverlay: Boolean,
    onSurfaceChanged: (Surface?) -> Unit,
) {
    DisposableEffect(Unit) {
        onDispose { onSurfaceChanged(null) }
    }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                if (zOrderMediaOverlay) {
                    setZOrderMediaOverlay(true)
                }
                holder.addCallback(
                    object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            onSurfaceChanged(holder.surface)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) {
                            onSurfaceChanged(holder.surface)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            onSurfaceChanged(null)
                        }
                    },
                )
            }
        },
    )
}

internal fun formatCallDuration(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    val hrs = safe / 3600
    val mins = (safe % 3600) / 60
    val secs = safe % 60
    return if (hrs > 0) {
        String.format("%02d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format("%02d:%02d", mins, secs)
    }
}
