package dev.agentwechat.litetalk.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * profile 包内的通用小部件：分组卡片、可点击行、带标签的文本输入行。
 * 纯展示，不持有任何 Rust 会话。
 */

/** 分组卡片（标题 + 卡片 + 底部说明），与设置页的 SettingsSection 视觉一致。 */
@Composable
internal fun ProfileSection(
    title: String,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        PySectionHeader(title)
        PyGroupedCard(content = content)
        if (footer != null) {
            Text(
                footer,
                style = PyTheme.type.footnote,
                color = PyTheme.colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp),
            )
        }
    }
}

/** 可点击的导航行：标题 + 可选副标题 + 右侧箭头。 */
@Composable
internal fun ProfileNavRow(
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
        if (subtitle != null) {
            Text(subtitle, style = PyTheme.type.footnote, color = colors.secondaryText, modifier = Modifier.padding(end = 6.dp))
        }
        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
    }
}

/** 只读信息行：左侧标题，右侧取值。 */
@Composable
internal fun ProfileValueRow(title: String, value: String) {
    val colors = PyTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
        Text(value, style = PyTheme.type.body, color = colors.secondaryText)
    }
}

/**
 * 带标签的文本输入行。左侧标签固定宽度，右侧为输入框。
 * [placeholder] 为空时会话不显示占位文案。
 */
@Composable
internal fun ProfileFieldRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = PyTheme.type.body,
            color = PyTheme.colors.primaryText,
            modifier = Modifier.width(84.dp),
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = if (placeholder.isEmpty()) null else { { Text(placeholder, style = PyTheme.type.body) } },
            singleLine = true,
            enabled = enabled,
            textStyle = PyTheme.type.body,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier.weight(1f),
        )
    }
}

/** 把回执错误转换为用户可读文案：已知短码映射为中文，Rust 的中文 Detail 原样显示。 */
internal fun profileErrorMessage(raw: String): String = when (raw) {
    "busy" -> tr("微信正忙，请稍后重试。")
    "invalid_state" -> tr("微信连接当前不可用，请重新连接账号。")
    "transport_unavailable" -> tr("无法连接微信，请检查网络后重试。")
    "expired" -> tr("操作已过期，请返回后重新进入。")
    "cancelled" -> tr("操作已取消。")
    "invalid_page", "invalid_request", "malformed_reply", "unexpected_kind" ->
        tr("微信返回的数据无法识别，请稍后重试。")
    else -> raw
}