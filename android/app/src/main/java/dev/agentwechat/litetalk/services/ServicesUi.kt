package dev.agentwechat.litetalk.services

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** Shared visual helpers for the services package. Only ui files import android.*. */
internal fun servicesErrorMessage(raw: String?): String {
    val code = raw?.trim().orEmpty()
    if (code.isEmpty()) return tr("操作失败，请稍后重试。")
    return when (code) {
        ServicesResponses.ERROR_REQUEST_FAILED -> tr("网络请求失败，请稍后重试。")
        ServicesResponses.ERROR_MALFORMED -> tr("服务返回的数据无法解析，请稍后重试。")
        ServicesResponses.ERROR_UNEXPECTED_KIND -> tr("服务返回了无法识别的结果，请稍后重试。")
        else -> code
    }
}

/** A compact inline text button that preserves the 44dp touch target. */
@Composable
internal fun ServicesTextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val colors = PyTheme.colors
    Box(
        modifier = modifier
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.SemiBold),
            color = when {
                !enabled -> colors.tertiaryText
                destructive -> colors.destructive
                else -> colors.accent
            },
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun ServicesBadge(text: String, tint: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(tint.copy(alpha = 0.14f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(text, style = PyTheme.type.caption2, color = tint)
    }
}

@Composable
internal fun ServicesTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    val colors = PyTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        enabled = enabled,
        placeholder = placeholder?.let { { Text(it, style = PyTheme.type.body, color = colors.tertiaryText) } },
        textStyle = PyTheme.type.body,
        singleLine = singleLine,
        minLines = minLines,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        shape = RoundedCornerShape(10.dp),
    )
}

@Composable
internal fun ServicesLoading(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 28.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PySpinner(size = PySpinnerSize.Sm)
        Spacer(Modifier.width(8.dp))
        Text(text, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
    }
}

@Composable
internal fun ServicesHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = PyTheme.type.caption,
        color = PyTheme.colors.secondaryText,
        modifier = modifier.padding(horizontal = 4.dp, vertical = 4.dp),
    )
}

/** Remote artwork for covers and story media: http(s) only, decoded off the main thread. */
@Composable
internal fun ServicesRemoteImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    corner: Dp = 0.dp,
) {
    val colors = PyTheme.colors
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url) {
        bitmap = null
        val safe = RedPacketCoverRules.webUrl(url) ?: return@LaunchedEffect
        bitmap = withContext(Dispatchers.IO) { loadServiceBitmap(safe) }
    }
    val shape = if (corner > 0.dp) RoundedCornerShape(corner) else RoundedCornerShape(0.dp)
    Box(modifier = modifier.clip(shape).background(colors.separator.copy(alpha = 0.2f))) {
        val image = bitmap
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = PyIcons.image,
                    contentDescription = null,
                    tint = colors.tertiaryText,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
    }
}

private fun loadServiceBitmap(url: String): ImageBitmap? {
    var connection: HttpURLConnection? = null
    return try {
        connection = URL(url).openConnection() as? HttpURLConnection ?: return null
        connection.connectTimeout = 5_000
        connection.readTimeout = 10_000
        connection.instanceFollowRedirects = true
        connection.requestMethod = "GET"
        if (connection.responseCode !in 200..299) return null
        connection.inputStream.use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
    } catch (_: Exception) {
        null
    } finally {
        connection?.disconnect()
    }
}

