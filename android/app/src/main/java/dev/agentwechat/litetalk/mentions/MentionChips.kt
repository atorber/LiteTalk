package dev.agentwechat.litetalk.mentions

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * Composer chips above the input, mirroring iOS ChatConversationUI: an orange "@所有人" chip
 * (when everyone is on) or a horizontal row of teal "@name" chips in chosen order. Tapping a
 * chip removes that mention. Returns no UI when there are no active mentions.
 */
@Composable
internal fun MentionChips(
    chosen: List<String>,
    everyone: Boolean,
    members: List<MentionMember> = emptyList(),
    onRemove: (String) -> Unit,
    onRemoveEveryone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!everyone && chosen.isEmpty()) return
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (everyone) {
            MentionChip(
                text = "@" + tr("所有人"),
                background = colors.tintOrange.copy(alpha = 0.15f),
                label = tr("移除全体提醒"),
                onClick = onRemoveEveryone,
            )
        } else {
            chosen.forEach { id ->
                val name = members.firstOrNull { it.id == id }?.let { MentionRules.displayName(it) } ?: id
                MentionChip(
                    text = "@" + name,
                    background = colors.tintTeal.copy(alpha = 0.12f),
                    label = tr("移除此提及"),
                    onClick = { onRemove(id) },
                )
            }
        }
    }
}

@Composable
private fun MentionChip(
    text: String,
    background: androidx.compose.ui.graphics.Color,
    label: String,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(background)
            .clickable(onClickLabel = label, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = type.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = colors.primaryText,
            maxLines = 1,
        )
        Icon(
            imageVector = PyIcons.close,
            contentDescription = null,
            tint = colors.primaryText.copy(alpha = 0.70f),
            modifier = Modifier.size(14.dp),
        )
    }
}

