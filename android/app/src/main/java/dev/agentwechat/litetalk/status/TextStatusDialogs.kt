package dev.agentwechat.litetalk.status

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.SentimentSatisfiedAlt
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PySpinnerTone
import dev.agentwechat.litetalk.pyui.PyTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val StatusPink = Color(0xFFE91E63)

internal fun TextStatusGlyphStyle.toComposeColor(): Color = Color(red, green, blue)

internal fun TextStatusBackgroundPreset.toComposeColor(): Color = Color(red, green, blue)

internal fun statusGlyphVector(glyph: TextStatusGlyph): ImageVector = when (glyph) {
    TextStatusGlyph.HEADPHONES -> Icons.Filled.Headphones
    TextStatusGlyph.MUSIC_NOTE -> Icons.Filled.MusicNote
    TextStatusGlyph.MOON -> Icons.Filled.Bedtime
    TextStatusGlyph.CUP -> Icons.Filled.LocalCafe
    TextStatusGlyph.BRIEFCASE -> Icons.Filled.Work
    TextStatusGlyph.GAME_CONTROLLER -> Icons.Filled.SportsEsports
    TextStatusGlyph.BOOK -> Icons.AutoMirrored.Filled.MenuBook
    TextStatusGlyph.SMILE -> Icons.Filled.SentimentSatisfiedAlt
    TextStatusGlyph.SPARKLES -> Icons.Filled.AutoAwesome
}

/** Round/rounded status glyph badge shared by cards, grid tiles and dialogs. */
@Composable
internal fun StatusGlyphBadge(
    style: TextStatusGlyphStyle,
    boxSize: Dp,
    glyphSize: Dp,
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = CircleShape,
    background: Color = style.toComposeColor(),
) {
    Box(
        modifier = modifier
            .size(boxSize)
            .clip(shape)
            .background(background),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = statusGlyphVector(style.glyph),
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(glyphSize),
        )
    }
}

/** iOS 的 dateTime year/month/day/hour/minute（详情）或 month/day/hour/minute（当前状态卡）。 */
internal fun formatStatusDateTime(seconds: Long, includeYear: Boolean): String {
    if (seconds <= 0L) return ""
    val locale = Locale.getDefault()
    val skeleton = if (includeYear) "yMMMd HH:mm" else "MMMd HH:mm"
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
    return SimpleDateFormat(pattern, locale).format(Date(seconds * 1000L))
}

/** 状态图标网格：iOS topicGridCard（主面板里带卡片底，选择器里复用同一内容）。 */
@Composable
internal fun TextStatusTopicGrid(
    icons: List<TextStatusIcon>,
    onSelect: (TextStatusIcon) -> Unit,
    modifier: Modifier = Modifier,
    showCard: Boolean = true,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val sections = statusTopicSections(icons.ifEmpty { fallbackTextStatusIcons() })
    val outer = if (showCard) {
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.cardBackground)
            .padding(16.dp)
    } else {
        modifier.fillMaxWidth()
    }
    Column(modifier = outer, verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = tr("设个状态"),
                style = type.headline.copy(fontWeight = FontWeight.Bold),
                color = colors.primaryText,
            )
            Text(
                text = tr("选一个此刻的状态，24 小时内对朋友可见"),
                style = type.caption,
                color = colors.secondaryText,
            )
        }
        sections.forEach { section ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = section.label,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    color = colors.secondaryText,
                )
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    section.items.chunked(4).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            for (index in 0 until 4) {
                                val icon = rowItems.getOrNull(index)
                                if (icon == null) {
                                    Spacer(modifier = Modifier.weight(1f))
                                } else {
                                    val style = statusGlyphStyle(icon.label, icon.iconId)
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable(role = Role.Button) { onSelect(icon) }
                                            .padding(vertical = 2.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(7.dp),
                                    ) {
                                        StatusGlyphBadge(
                                            style = style,
                                            boxSize = 46.dp,
                                            glyphSize = 18.dp,
                                            shape = RoundedCornerShape(14.dp),
                                        )
                                        Text(
                                            text = icon.label,
                                            style = type.caption,
                                            color = colors.primaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** iOS TextStatePublishComposerView：文字、背景颜色与位置。 */
@Composable
internal fun TextStatusComposerDialog(
    icon: TextStatusIcon,
    initialBackgroundId: String,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onPublish: (description: String, backgroundId: String, poiName: String) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var text by remember(icon.iconId) { mutableStateOf("") }
    var backgroundId by remember(icon.iconId) { mutableStateOf(initialBackgroundId) }
    var poiName by remember(icon.iconId) { mutableStateOf("") }
    val preset = statusBackgroundPreset(backgroundId) ?: defaultStatusBackground()
    val activeColor = preset.toComposeColor()
    val style = statusGlyphStyle(icon.label, icon.iconId)
    val white92 = Color.White.copy(alpha = 0.92f)
    val white16 = Color.White.copy(alpha = 0.16f)

    PyDialog(
        onDismiss = onDismiss,
        title = icon.label,
        showClose = false,
        busy = busy,
        closeDisabled = busy,
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(tr("取消"))
            }
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Brush.linearGradient(listOf(activeColor, activeColor.copy(alpha = 0.75f))))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    StatusGlyphBadge(
                        style = style,
                        boxSize = 54.dp,
                        glyphSize = 26.dp,
                        background = Color.White.copy(alpha = 0.22f),
                    )
                    Text(
                        text = icon.label,
                        style = type.headline.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(white16)
                        .padding(12.dp),
                ) {
                    if (text.isEmpty()) {
                        Text(
                            text = tr("写下此刻的想法…（可选，最多 140 字）"),
                            style = type.body,
                            color = Color.White.copy(alpha = 0.65f),
                        )
                    }
                    BasicTextField(
                        value = text,
                        onValueChange = { text = truncateStatusDescription(it, STATUS_TEXT_MAX_LENGTH) },
                        textStyle = type.body.copy(color = Color.White),
                        cursorBrush = SolidColor(Color.White),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 66.dp),
                        maxLines = 6,
                    )
                }
                if (poiName.trim().isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(white16)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = PyIcons.location,
                            contentDescription = null,
                            tint = white92,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = poiName.trim(),
                            style = type.caption,
                            color = white92,
                        )
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = tr("背景颜色"),
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    color = colors.secondaryText,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    statusBackgroundPresets().forEach { option ->
                        val selected = option.id == backgroundId
                        val optionColor = option.toComposeColor()
                        val chipShape = CircleShape
                        Row(
                            modifier = Modifier
                                .clip(chipShape)
                                .background(if (selected) optionColor.copy(alpha = 0.18f) else colors.cardBackground)
                                .then(if (selected) Modifier.border(1.2.dp, optionColor, chipShape) else Modifier)
                                .clickable(role = Role.Button) { backgroundId = option.id }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(optionColor),
                            )
                            Text(
                                text = option.name,
                                style = type.caption,
                                color = if (selected) optionColor else colors.primaryText,
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = poiName,
                onValueChange = { poiName = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(tr("所在位置（可选，如：咖啡馆 / 外滩）"), style = type.footnote) },
                leadingIcon = {
                    Icon(
                        imageVector = PyIcons.location,
                        contentDescription = null,
                        tint = colors.secondaryText,
                    )
                },
                singleLine = true,
                textStyle = type.body,
                shape = RoundedCornerShape(12.dp),
            )
            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    style = type.footnote,
                    color = colors.destructive,
                )
            }
            val submitShape = RoundedCornerShape(12.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (busy) 0.72f else 1f)
                    .clip(submitShape)
                    .background(Color(0.03f, 0.76f, 0.38f))
                    .clickable(enabled = !busy, role = Role.Button) {
                        onPublish(text, backgroundId, poiName)
                    }
                    .padding(vertical = 13.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (busy) {
                        PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Light)
                    }
                    Text(
                        text = tr("就这样"),
                        style = type.body.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                }
            }
        }
    }
}

/** 我的状态历史条目详情：iOS historyDetailSheet。 */
@Composable
internal fun TextStatusHistoryDetailDialog(
    record: TextStatusRecord,
    icons: List<TextStatusIcon>,
    likedUsers: List<TextStatusLikedUser>,
    loadingLikes: Boolean,
    likeBusy: Boolean,
    message: String?,
    onDismiss: () -> Unit,
    onLike: () -> Unit,
    onLoadLikes: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val label = resolvedIconLabel(record, icons)
    val style = statusGlyphStyle(label, record.iconId)
    PyDialog(
        onDismiss = onDismiss,
        title = tr("状态详情"),
        showClose = false,
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text(tr("关闭")) }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusGlyphBadge(style = style, boxSize = 72.dp, glyphSize = 32.dp)
            Text(
                text = label,
                style = type.headline.copy(fontWeight = FontWeight.Bold),
                color = colors.primaryText,
                textAlign = TextAlign.Center,
            )
            if (record.description.isNotEmpty() && !looksLikeBase64StatusDescription(record.description)) {
                Text(
                    text = record.description,
                    style = type.body,
                    color = colors.primaryText,
                    textAlign = TextAlign.Center,
                )
            }
            if (record.createTime > 0) {
                Text(
                    text = formatStatusDateTime(record.createTime, includeYear = true),
                    style = type.caption,
                    color = colors.secondaryText,
                )
            }
            if (record.likedCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Favorite,
                        contentDescription = null,
                        tint = StatusPink,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = tr("{0} 次点赞", record.likedCount),
                        style = type.subheadline,
                        color = StatusPink,
                    )
                }
            }
            if (record.statusId.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    StatusOutlinedAction(
                        label = tr("点赞"),
                        icon = Icons.Filled.FavoriteBorder,
                        onClick = onLike,
                        enabled = !likeBusy,
                    )
                    StatusOutlinedAction(
                        label = tr("谁赞了我"),
                        icon = Icons.Filled.People,
                        onClick = onLoadLikes,
                        enabled = !loadingLikes,
                    )
                }
                if (loadingLikes) {
                    PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Accent)
                } else if (likedUsers.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        likedUsers.forEach { user ->
                            Text(
                                text = tr("♥ {0}", user.nickname),
                                style = type.caption,
                                color = colors.secondaryText,
                            )
                        }
                    }
                }
            }
            if (!message.isNullOrBlank()) {
                Text(
                    text = message,
                    style = type.footnote,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** 朋友状态详情 + 点赞/取消点赞：iOS friendStatusDetail。 */
@Composable
internal fun TextStatusFriendDetailDialog(
    friend: FriendTextStatus,
    displayName: String,
    liked: Boolean,
    notice: String?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onToggleLike: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val label = friendStatusLabel(friend)
    val style = statusGlyphStyle(label, friend.iconId)
    PyDialog(
        onDismiss = onDismiss,
        title = tr("朋友的状态"),
        showClose = false,
        busy = busy,
        closeDisabled = busy,
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("关闭")) }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusGlyphBadge(style = style, boxSize = 72.dp, glyphSize = 32.dp)
            Text(
                text = displayName,
                style = type.headline,
                color = colors.primaryText,
                textAlign = TextAlign.Center,
            )
            Text(
                text = label,
                style = type.headline.copy(fontWeight = FontWeight.Bold),
                color = colors.primaryText,
                textAlign = TextAlign.Center,
            )
            if (friend.description.isNotEmpty() && friend.description != label) {
                Text(
                    text = friend.description,
                    style = type.body,
                    color = colors.primaryText,
                    textAlign = TextAlign.Center,
                )
            }
            if (friend.createTime > 0) {
                Text(
                    text = formatStatusDateTime(friend.createTime, includeYear = true),
                    style = type.caption,
                    color = colors.secondaryText,
                )
            }
            if (friend.statusId.isNotEmpty()) {
                StatusOutlinedAction(
                    label = if (liked) tr("取消点赞") else tr("点赞"),
                    icon = if (liked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    onClick = onToggleLike,
                    enabled = !busy,
                    color = if (liked) StatusPink else colors.accent,
                )
            }
            if (!notice.isNullOrBlank()) {
                Text(
                    text = notice,
                    style = type.footnote,
                    color = colors.destructive,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun StatusOutlinedAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    color: Color? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val tone = color ?: colors.accent
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        border = BorderStroke(1.dp, tone.copy(alpha = 0.72f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = tone,
            disabledContentColor = tone.copy(alpha = 0.40f),
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            style = type.subheadline.copy(fontWeight = FontWeight.Medium),
        )
    }
}
