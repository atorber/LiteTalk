package dev.agentwechat.litetalk.wallet

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.profile.rememberRemoteImage
import dev.agentwechat.litetalk.pyui.PyTheme

/** 微信运动的品牌绿（iOS: Color(red: 0.03, green: 0.76, blue: 0.38)）。 */
internal val WeRunGreen = Color(0xFF0FC261)

/** 点赞后的桃红（iOS: .pink）。 */
internal val WeRunLikedPink = Color(0xFFFF375F)

/** 冠军封面兜底渐变（iOS: 0.10/0.24/0.22 → 0.05/0.14/0.16）。 */
internal val WeRunChampionTop = Color(0xFF1A3D38)
internal val WeRunChampionBottom = Color(0xFF0D2429)

/** 主页封面兜底渐变（iOS: 0.11/0.15/0.20 → 0.06/0.08/0.12）。 */
internal val WeRunCoverTop = Color(0xFF1C2633)
internal val WeRunCoverBottom = Color(0xFF0F141F)

/** "我" 的小胶囊徽标（teal）。 */
@Composable
internal fun WeRunMeBadge(modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .background(colors.tintTeal.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = tr("我"),
            style = PyTheme.type.caption2.copy(fontWeight = FontWeight.SemiBold),
            color = colors.tintTeal,
        )
    }
}

/** 排行榜行的竖向爱心控件：heart 在上，likeCount（>0 才显示）在下。 */
@Composable
internal fun WeRunLikeControl(
    liked: Boolean,
    likeCount: Int,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val tint = if (liked) WeRunLikedPink else colors.secondaryText
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled && !busy, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = if (liked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
            contentDescription = if (liked) tr("取消点赞") else tr("点赞"),
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        if (likeCount > 0) {
            Text(
                text = likeCount.toString(),
                style = PyTheme.type.caption2,
                color = tint,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** 主页 / 历史卡片的横向爱心控件：数量在左、心在右（iOS: HStack spacing 6）。 */
@Composable
internal fun WeRunLikeCountHeart(
    liked: Boolean,
    likeCount: Int,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selfMode: Boolean = false,
) {
    val colors = PyTheme.colors
    val active = liked || (selfMode && likeCount > 0)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled && !busy, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = likeCount.toString(),
            style = PyTheme.type.subheadline,
            color = if (active) WeRunLikedPink else colors.secondaryText,
        )
        Spacer(Modifier.width(6.dp))
        Icon(
            imageVector = if (active) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
            contentDescription = if (liked) tr("取消点赞") else tr("点赞"),
            tint = if (active) WeRunLikedPink else colors.tertiaryText,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * 封面图：远程地址加载成功则铺满，否则用兜底渐变；上面再叠一层底部暗渐变。
 * 高度由调用方通过 modifier 指定（冠军 205dp / 主页 245dp）。
 */
@Composable
internal fun WeRunCover(
    url: String?,
    topColor: Color,
    bottomColor: Color,
    modifier: Modifier = Modifier,
) {
    val bitmap = rememberRemoteImage(url?.trim()?.takeIf { it.isNotEmpty() })
    val fallback = Brush.verticalGradient(listOf(topColor, bottomColor))
    Box(modifier.background(fallback)) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.25f),
                        0.45f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.68f),
                    ),
                ),
        )
    }
}

/** 步数数字：绿色，等宽数字（iOS 的 monospacedDigit）。 */
@Composable
internal fun WeRunStepsNumber(
    steps: Int,
    modifier: Modifier = Modifier,
    size: Int = 20,
    color: Color = WeRunGreen,
    weight: FontWeight = FontWeight.SemiBold,
) {
    Text(
        text = steps.toString(),
        style = PyTheme.type.headline.copy(
            fontSize = size.sp,
            fontWeight = weight,
            fontFeatureSettings = "tnum",
        ),
        color = color,
        modifier = modifier,
    )
}

/** 步数排行中根据名次取色（iOS: 1 orange / 2 teal / 3 brown / 其它 secondary）。 */
@Composable
internal fun WeRunRankColor(rank: Int): Color {
    val colors = PyTheme.colors
    return when (rank) {
        1 -> colors.tintOrange
        2 -> colors.tintTeal
        3 -> colors.warning
        else -> colors.secondaryText
    }
}
