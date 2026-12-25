package dev.agentwechat.litetalk.discover

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL
import kotlin.math.sqrt
import dev.agentwechat.litetalk.miniprogram.MiniProgramDirectoryScreen
import dev.agentwechat.litetalk.miniprogram.MiniProgramLaunchParams
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.settings.OnlineDevicesScreen
import dev.agentwechat.litetalk.settings.OwnProfileEditDialog
import dev.agentwechat.litetalk.webview.OfficialAccountsScreen
import dev.agentwechat.litetalk.webview.WeChatWebScene
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private enum class DiscoverSubRoute {
    Hub,
    Moments,
    Finder,
    Ting,
    TopStory,
    GlobalSearch,
    MiniPrograms,
    OfficialAccounts,
}

private enum class MeSubRoute {
    Hub,
    TextStatus,
    WeRun,
    CardPack,
    OnlineDevices,
    ServicesHub,
    EmojiStore,
    LocalFavorites,
    Favorites,
    Settings,
}

private suspend fun callMobileFeature(
    featureCall: suspend (JSONObject) -> JSONObject,
    feature: String,
    params: JSONObject = JSONObject(),
): JSONObject = featureCall(
    JSONObject().apply {
        put("action", "mobile_feature")
        put("feature", feature)
        put("params", params)
    },
)

/**
 * iOS-aligned Discover tab ("发现"):
 * 朋友圈 / 视频号 / 听一听 / 看一看 / 搜一搜 / 小程序 / 公众号 / 聊天记录导入.
 */
@Composable
internal fun DiscoverTabScreen(
    ownAccount: String = "",
    featureCall: suspend (JSONObject) -> JSONObject,
    momentsContent: @Composable (onBack: () -> Unit) -> Unit,
    onOpenWebUrl: (url: String, title: String?, scene: WeChatWebScene) -> Unit,
    onLaunchMiniProgram: (MiniProgramLaunchParams) -> Unit,
    onOpenMigration: () -> Unit,
    onOpenScanner: () -> Unit = {},
) {
    val context = LocalContext.current
    LaunchedEffect(ownAccount) {
        dev.agentwechat.litetalk.moments.MomentsFeedReadState.loadForAccount(context, ownAccount)
    }
    var route by remember { mutableStateOf(DiscoverSubRoute.Hub) }
    var showNearbyDialog by remember { mutableStateOf(false) }
    var showShakeDialog by remember { mutableStateOf(false) }

    when (route) {
        DiscoverSubRoute.Hub -> {
            val colors = PyTheme.colors
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.groupedBackground),
            ) {
                PyLargeTitle(title = "发现")
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item {
                        PyGroupedCard {
                            HubEntryRow(
                                icon = PyIcons.momentsAperture,
                                tint = colors.accent,
                                title = "朋友圈",
                                subtitle = "动态、评论、点赞与发表",
                                showDot = dev.agentwechat.litetalk.moments.MomentsFeedReadState.hasUnreadFriendFeed,
                                onClick = {
                                    dev.agentwechat.litetalk.moments.MomentsFeedReadState.markFeedRead(
                                        context,
                                        ownAccount,
                                        System.currentTimeMillis() / 1000L,
                                    )
                                    route = DiscoverSubRoute.Moments
                                },
                            )
                        }
                    }
                    item {
                        PyGroupedCard {
                            HubEntryRow(
                                icon = PyIcons.qrScanner,
                                tint = colors.tintBlue,
                                title = "扫一扫",
                                subtitle = "实时相机扫码、相册识码与链接解析",
                                onClick = onOpenScanner,
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.finder,
                                tint = colors.tintOrange,
                                title = "视频号",
                                subtitle = "推荐视频、搜索与互动",
                                onClick = { route = DiscoverSubRoute.Finder },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.ting,
                                tint = colors.tintIndigo,
                                title = "听一听",
                                subtitle = "音乐与播客流播放",
                                onClick = { route = DiscoverSubRoute.Ting },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.topStory,
                                tint = colors.tintBlue,
                                title = "看一看",
                                subtitle = "热点资讯与精选内容",
                                onClick = { route = DiscoverSubRoute.TopStory },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.search,
                                tint = colors.tintTeal,
                                title = "搜一搜",
                                subtitle = "网页、公众号与小程序全局搜索",
                                onClick = { route = DiscoverSubRoute.GlobalSearch },
                            )
                        }
                    }
                    item {
                        PyGroupedCard {
                            HubEntryRow(
                                icon = PyIcons.miniProgram,
                                tint = colors.tintIndigo,
                                title = "小程序",
                                subtitle = "最近使用、搜索与内置演示",
                                onClick = { route = DiscoverSubRoute.MiniPrograms },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.officialAccount,
                                tint = colors.accent,
                                title = "公众号",
                                subtitle = "关注主页、自定义菜单与文章阅读",
                                onClick = { route = DiscoverSubRoute.OfficialAccounts },
                            )
                        }
                    }
                    item {
                        PyGroupedCard {
                            HubEntryRow(
                                icon = PyIcons.location,
                                tint = colors.tintBlue,
                                title = "附近的人",
                                subtitle = "基于定位查看附近动态与朋友",
                                onClick = { showNearbyDialog = true },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.radar,
                                tint = colors.tintTeal,
                                title = "摇一摇",
                                subtitle = "晃动手机匹配同刻在线用户",
                                onClick = { showShakeDialog = true },
                            )
                        }
                    }
                    item {
                        PyGroupedCard {
                            HubEntryRow(
                                icon = PyIcons.migration,
                                tint = colors.tintBlue,
                                title = "从手机导入聊天记录",
                                subtitle = "局域网扫描/粘贴迁移码接收历史消息",
                                onClick = onOpenMigration,
                            )
                        }
                    }
                }
            }
        }
        DiscoverSubRoute.Moments -> {
            Column(modifier = Modifier.fillMaxSize().background(PyTheme.colors.groupedBackground)) {
                PyInlineTopBar(title = "朋友圈", onBack = { route = DiscoverSubRoute.Hub })
                Box(modifier = Modifier.weight(1f)) {
                    momentsContent { route = DiscoverSubRoute.Hub }
                }
            }
        }
        DiscoverSubRoute.Finder -> FinderScreen(
            featureCall = featureCall,
            onBack = { route = DiscoverSubRoute.Hub },
        )
        DiscoverSubRoute.Ting -> TingScreen(
            featureCall = featureCall,
            onBack = { route = DiscoverSubRoute.Hub },
        )
        DiscoverSubRoute.TopStory -> dev.agentwechat.litetalk.topstory.TopStoryPanel(
            account = ownAccount,
            call = featureCall,
            onBack = { route = DiscoverSubRoute.Hub },
        )
        DiscoverSubRoute.GlobalSearch -> dev.agentwechat.litetalk.search.GlobalSearchPanel(
            account = ownAccount,
            call = featureCall,
            onBack = { route = DiscoverSubRoute.Hub },
            onOpenArticle = { url, title -> onOpenWebUrl(url, title, WeChatWebScene.UNKNOWN) },
            onOpenLink = { url -> onOpenWebUrl(url, null, WeChatWebScene.UNKNOWN) },
        )
        DiscoverSubRoute.MiniPrograms -> MiniProgramDirectoryScreen(
            featureCall = featureCall,
            onLaunch = onLaunchMiniProgram,
            onBack = { route = DiscoverSubRoute.Hub },
        )
        DiscoverSubRoute.OfficialAccounts -> OfficialAccountsScreen(
            call = featureCall,
            onOpenUrl = { url, title -> onOpenWebUrl(url, title, WeChatWebScene.UNKNOWN) },
            onBack = { route = DiscoverSubRoute.Hub },
        )
    }

    if (showNearbyDialog) {
        NearbyPeopleDialog(
            featureCall = featureCall,
            onDismiss = { showNearbyDialog = false },
        )
    }
    if (showShakeDialog) {
        ShakeDiscoverDialog(
            featureCall = featureCall,
            onDismiss = { showShakeDialog = false },
        )
    }
}

@Composable
private fun NearbyPeopleDialog(
    featureCall: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    var loading by remember { mutableStateOf(false) }
    var coordsLabel by remember { mutableStateOf("正在读取位置…") }
    var people by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }

    fun queryNearby() {
        scope.launch {
            loading = true
            status = null
            val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            var lat = 0.0
            var lon = 0.0
            if (hasPerm) {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                val loc = runCatching {
                    lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                        ?: lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                }.getOrNull()
                if (loc != null) {
                    lat = loc.latitude
                    lon = loc.longitude
                }
            }
            coordsLabel = if (lat != 0.0 || lon != 0.0) {
                String.format("当前位置：%.4f, %.4f", lat, lon)
            } else {
                "未授予定位权限或暂无最近坐标（使用默认区域查询）"
            }
            runCatching {
                callMobileFeature(
                    featureCall,
                    "lbs_find_nearby",
                    JSONObject().put("latitude", lat).put("longitude", lon),
                )
            }.onSuccess { reply ->
                val data = reply.optJSONObject("data") ?: reply
                val arr = data.optJSONArray("contacts") ?: data.optJSONArray("items") ?: JSONArray()
                people = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val name = obj.optString("nickname").ifBlank { obj.optString("username") }
                        val dist = obj.optString("distance").ifBlank { obj.optString("signature") }
                        if (name.isNotBlank()) add(name to dist)
                    }
                }
                if (people.isEmpty()) status = "附近暂无公开可见的联系人"
            }.onFailure {
                status = it.message ?: "附近的人暂不可用"
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) { queryNearby() }

    PyDialog(onDismiss = onDismiss, title = "附近的人", closeLabel = "关闭") {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(coordsLabel, style = type.caption, color = colors.secondaryText)
            if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
            status?.let { Text(it, style = type.footnote, color = colors.secondaryText) }
            people.take(8).forEachIndexed { idx, (name, detail) ->
                if (idx > 0) PyRowDivider()
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    Text(name, style = type.body, color = colors.primaryText)
                    if (detail.isNotBlank()) {
                        Text(detail, style = type.caption, color = colors.tertiaryText)
                    }
                }
            }
            PyPrimaryButton(text = "重新扫描附近", onClick = { queryNearby() }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ShakeDiscoverDialog(
    featureCall: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    var shaking by remember { mutableStateOf(false) }
    var shakeCount by remember { mutableIntStateOf(0) }
    var resultText by remember { mutableStateOf("晃动手机或点击下方按钮触发摇一摇") }

    fun triggerShake() {
        if (shaking) return
        shakeCount++
        shaking = true
        resultText = "正在匹配同一时刻摇动手机的人…"
        scope.launch {
            runCatching {
                callMobileFeature(featureCall, "shake_match", JSONObject().put("seq", shakeCount))
            }.onSuccess { reply ->
                val data = reply.optJSONObject("data") ?: reply
                val name = data.optString("nickname").ifBlank { data.optString("title") }
                resultText = if (name.isNotBlank()) {
                    "摇到：$name"
                } else {
                    "本次未匹配到同一时刻摇一摇的用户，再试一次"
                }
            }.onFailure {
                resultText = it.message ?: "摇一摇匹配失败"
            }
            shaking = false
        }
    }

    DisposableEffect(context) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            private var lastShakeMs = 0L
            override fun onSensorChanged(event: SensorEvent) {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val gForce = sqrt((x * x + y * y + z * z).toDouble()) / SensorManager.GRAVITY_EARTH
                val now = System.currentTimeMillis()
                if (gForce > 2.2 && now - lastShakeMs > 1500L) {
                    lastShakeMs = now
                    triggerShake()
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (accel != null) {
            sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
        }
        onDispose {
            sm?.unregisterListener(listener)
        }
    }

    PyDialog(onDismiss = onDismiss, title = "摇一摇", closeLabel = "关闭") {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = PyIcons.radar,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(48.dp),
            )
            Text(resultText, style = type.footnote, color = colors.secondaryText)
            if (shaking) CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(28.dp))
            PyPrimaryButton(
                text = if (shaking) "匹配中…" else "立即摇一摇",
                onClick = { triggerShake() },
                enabled = !shaking,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * iOS-aligned Me tab ("我"):
 * 个人资料头 + 我的二维码 + 微信状态 + 服务(微信运动/卡包/支付服务/聊天迁移) + 云收藏 + 设置.
 */
@Composable
internal fun MeTabScreen(
    accountId: String,
    accountDisplayName: String,
    featureCall: suspend (JSONObject) -> JSONObject,
    favoritesContent: @Composable (onBack: () -> Unit) -> Unit,
    settingsContent: @Composable (onBack: () -> Unit) -> Unit,
    onOpenPaymentServices: () -> Unit,
    onOpenMigration: () -> Unit,
    onStartCall: ((peerId: String, peerName: String, video: Boolean) -> Unit)? = null,
) {
    var route by remember { mutableStateOf(MeSubRoute.Hub) }
    val scope = rememberCoroutineScope()

    var profileNickname by remember(accountId) { mutableStateOf(accountDisplayName) }
    var profileAlias by remember(accountId) { mutableStateOf(accountId) }
    var profileSignature by remember(accountId) { mutableStateOf("") }
    var showEditProfileDialog by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }
    var qrImageBase64 by remember { mutableStateOf<String?>(null) }
    var qrLoading by remember { mutableStateOf(false) }
    var qrError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(accountId) {
        runCatching {
            val nickReply = featureCall(JSONObject().put("action", "own_account_nickname"))
            val exactNick = nickReply.optString("nickname")
                .ifBlank { nickReply.optJSONObject("account")?.optString("nickname").orEmpty() }
            if (exactNick.isNotBlank()) profileNickname = exactNick
        }
        val reply = runCatching { callMobileFeature(featureCall, "get_own_profile") }.getOrNull()
        val data = reply?.optJSONObject("ownProfile")
            ?: reply?.optJSONObject("data")?.optJSONObject("ownProfile")
            ?: reply?.optJSONObject("data")
            ?: reply?.optJSONObject("profile")
            ?: reply
        if (data != null) {
            val nick = data.optString("nickname").ifBlank { data.optString("nickName") }
            if (nick.isNotBlank()) profileNickname = nick
            val alias = data.optString("alias").ifBlank { data.optString("username") }
            if (alias.isNotBlank()) profileAlias = alias
            val sig = data.optString("signature")
            if (sig.isNotBlank()) profileSignature = sig
        }
    }

    fun loadQrCode() {
        showQrDialog = true
        qrLoading = true
        qrError = null
        scope.launch {
            runCatching { callMobileFeature(featureCall, "personal_qrcode") }
                .onSuccess { reply ->
                    val data = reply.optJSONObject("data") ?: reply
                    val b64 = data.optString("qrBase64")
                        .ifBlank { data.optString("imageBase64") }
                        .ifBlank { data.optString("qrcode") }
                    if (b64.isNotBlank()) {
                        qrImageBase64 = b64
                    } else {
                        qrError = reply.optString("message").ifBlank { "未返回二维码图像" }
                    }
                }
                .onFailure {
                    qrError = it.message ?: "获取个人二维码失败"
                }
            qrLoading = false
        }
    }

    when (route) {
        MeSubRoute.Hub -> {
            val colors = PyTheme.colors
            val type = PyTheme.type
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.groupedBackground),
            ) {
                PyLargeTitle(title = "我")
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item {
                        PyGroupedCard {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { loadQrCode() }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                PyAvatar(
                                    id = accountId,
                                    label = profileNickname,
                                    size = 60.dp,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = profileNickname.ifBlank { accountId },
                                        style = type.headline,
                                        color = colors.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(modifier = Modifier.height(3.dp))
                                    Text(
                                        text = "微信号：$profileAlias",
                                        style = type.footnote,
                                        color = colors.secondaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (profileSignature.isNotBlank()) {
                                        Text(
                                            text = profileSignature,
                                            style = type.caption,
                                            color = colors.tertiaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = PyIcons.edit,
                                    contentDescription = "编辑资料",
                                    tint = colors.accent,
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clickable { showEditProfileDialog = true },
                                )
                                Icon(
                                    imageVector = PyIcons.qrCode,
                                    contentDescription = "我的二维码",
                                    tint = colors.secondaryText,
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clickable { loadQrCode() },
                                )
                            }
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.add,
                                tint = colors.accent,
                                title = "微信状态",
                                subtitle = "发布当前状态与历史记录",
                                onClick = { route = MeSubRoute.TextStatus },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.devices,
                                tint = colors.tintBlue,
                                title = "多端在线设备",
                                subtitle = "查看已登录桌面端/平板、锁定或远程下线",
                                onClick = { route = MeSubRoute.OnlineDevices },
                            )
                        }
                    }

                    item {
                        PySectionHeader("服务")
                        PyGroupedCard {
                            HubEntryRow(
                                icon = PyIcons.payment,
                                tint = colors.accent,
                                title = "支付与服务信息",
                                subtitle = "发票抬头、收货地址管理",
                                onClick = onOpenPaymentServices,
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.miniProgram,
                                tint = colors.tintIndigo,
                                title = "更多微信服务",
                                subtitle = "红包封面、发票抬头、服务通知管理、关怀快捷通话",
                                onClick = { route = MeSubRoute.ServicesHub },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.emoji,
                                tint = colors.tintOrange,
                                title = "表情商店",
                                subtitle = "精选表情专辑、联想搜表情与本机表情包管理",
                                onClick = { route = MeSubRoute.EmojiStore },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.thumbUp,
                                tint = colors.tintOrange,
                                title = "微信运动",
                                subtitle = "步数排行榜与好友点赞",
                                onClick = { route = MeSubRoute.WeRun },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.tag,
                                tint = colors.tintBlue,
                                title = "卡包",
                                subtitle = "会员卡与优惠券列表",
                                onClick = { route = MeSubRoute.CardPack },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.migration,
                                tint = colors.tintTeal,
                                title = "聊天记录迁移",
                                subtitle = "从手机微信导入局域网备份",
                                onClick = onOpenMigration,
                            )
                        }
                    }

                    item {
                        PyGroupedCard {
                            HubEntryRow(
                                icon = PyIcons.favorites,
                                tint = colors.tintOrange,
                                title = "收藏",
                                subtitle = "云端笔记、链接与多媒体收藏",
                                onClick = { route = MeSubRoute.Favorites },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.note,
                                tint = colors.tintTeal,
                                title = "本机收藏与草稿",
                                subtitle = "仅保存在本机的收藏、聊天记录归档与云笔记草稿发布",
                                onClick = { route = MeSubRoute.LocalFavorites },
                            )
                            PyRowDivider()
                            HubEntryRow(
                                icon = PyIcons.settings,
                                tint = colors.tintIndigo,
                                title = "设置",
                                subtitle = "账号、主题外观、自动下载与隐私",
                                onClick = { route = MeSubRoute.Settings },
                            )
                        }
                    }
                }
            }
        }
        MeSubRoute.TextStatus -> TextStatusScreen(
            featureCall = featureCall,
            onBack = { route = MeSubRoute.Hub },
        )
        MeSubRoute.WeRun -> WeRunScreen(
            featureCall = featureCall,
            onBack = { route = MeSubRoute.Hub },
        )
        MeSubRoute.CardPack -> CardPackScreen(
            featureCall = featureCall,
            onBack = { route = MeSubRoute.Hub },
        )
        MeSubRoute.OnlineDevices -> OnlineDevicesScreen(
            featureCall = featureCall,
            onBack = { route = MeSubRoute.Hub },
        )
        MeSubRoute.ServicesHub -> dev.agentwechat.litetalk.services.MeServicesPanel(
            account = accountId,
            call = featureCall,
            onBack = { route = MeSubRoute.Hub },
            onStartCall = onStartCall,
        )
        MeSubRoute.EmojiStore -> dev.agentwechat.litetalk.emojistore.EmojiStorePanel(
            account = accountId,
            call = featureCall,
            onBack = { route = MeSubRoute.Hub },
        )
        MeSubRoute.LocalFavorites -> dev.agentwechat.litetalk.favorites.local.LocalFavoritesScreen(
            account = accountId,
            call = featureCall,
            onBack = { route = MeSubRoute.Hub },
        )
        MeSubRoute.Favorites -> {
            Column(modifier = Modifier.fillMaxSize().background(PyTheme.colors.groupedBackground)) {
                PyInlineTopBar(title = "收藏", onBack = { route = MeSubRoute.Hub })
                Box(modifier = Modifier.weight(1f)) {
                    favoritesContent { route = MeSubRoute.Hub }
                }
            }
        }
        MeSubRoute.Settings -> {
            Column(modifier = Modifier.fillMaxSize().background(PyTheme.colors.groupedBackground)) {
                PyInlineTopBar(title = "设置", onBack = { route = MeSubRoute.Hub })
                Box(modifier = Modifier.weight(1f)) {
                    settingsContent { route = MeSubRoute.Hub }
                }
            }
        }
    }

    if (showEditProfileDialog) {
        OwnProfileEditDialog(
            accountId = accountId,
            initialNickname = profileNickname,
            initialSignature = profileSignature,
            featureCall = featureCall,
            onSaved = { newNick, newSig ->
                profileNickname = newNick
                profileSignature = newSig
                showEditProfileDialog = false
            },
            onDismiss = { showEditProfileDialog = false },
        )
    }

    if (showQrDialog) {
        PyDialog(
            onDismiss = { showQrDialog = false },
            title = "我的二维码",
            closeLabel = "关闭",
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    qrLoading -> CircularProgressIndicator(color = PyTheme.colors.accent)
                    qrImageBase64 != null -> {
                        val bmp = remember(qrImageBase64) {
                            runCatching {
                                val bytes = Base64.decode(qrImageBase64, Base64.DEFAULT)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }.getOrNull()
                        }
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "我的微信二维码",
                                modifier = Modifier
                                    .size(210.dp)
                                    .clip(RoundedCornerShape(12.dp)),
                            )
                        } else {
                            Text("二维码解码失败", style = PyTheme.type.footnote, color = PyTheme.colors.destructive)
                        }
                    }
                    else -> Text(
                        text = qrError ?: "暂无法显示二维码",
                        style = PyTheme.type.footnote,
                        color = PyTheme.colors.secondaryText,
                    )
                }
                Text(
                    text = profileNickname.ifBlank { accountId },
                    style = PyTheme.type.footnote,
                    color = PyTheme.colors.secondaryText,
                )
            }
        }
    }
}

@Composable
private fun HubEntryRow(
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    showDot: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = type.body,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = type.caption,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showDot) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(colors.destructive),
            )
        }
        Icon(
            imageVector = PyIcons.chevronRight,
            contentDescription = null,
            tint = colors.tertiaryText,
            modifier = Modifier.size(18.dp),
        )
    }
}

// =====================================================================
// 视频号 Finder
// =====================================================================

private data class FinderFeedItem(
    val id: String,
    val author: String,
    val title: String,
    val videoUrl: String,
    val coverUrl: String,
    val likeCount: Int,
)

@Composable
internal fun FinderScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var query by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<FinderFeedItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var playingItem by remember { mutableStateOf<FinderFeedItem?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }

    fun loadFeed(searchQuery: String = "") {
        scope.launch {
            loading = true
            error = null
            val params = JSONObject().apply {
                if (searchQuery.isBlank()) {
                    put("op", "timeline")
                } else {
                    put("op", "search")
                    put("query", searchQuery)
                }
            }
            runCatching { callMobileFeature(featureCall, "finder_action", params) }
                .onSuccess { reply ->
                    items = parseFinderItems(reply)
                    if (items.isEmpty() && reply.optString("kind") == "problem") {
                        error = reply.optString("code", "加载视频号失败")
                    }
                }
                .onFailure { error = it.message ?: "视频号加载失败" }
            loading = false
        }
    }

    LaunchedEffect(Unit) { loadFeed() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "视频号", onBack = onBack)
        Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索视频号内容或创作者",
                onSubmit = { loadFeed(query.trim()) },
            )
        }
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        error?.let {
            Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }
        feedback?.let {
            Text(it, style = type.footnote, color = colors.accent, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }

        var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
        var isPaused by remember { mutableStateOf(false) }
        var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
        var seekHudText by remember { mutableStateOf<String?>(null) }

        if (playingItem != null && playingItem!!.videoUrl.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(230.dp)
                    .background(Color.Black)
                    .pointerInput(playingItem?.id) {
                        detectTapGestures(
                            onDoubleTap = {
                                val vv = videoViewRef ?: return@detectTapGestures
                                if (vv.isPlaying) {
                                    vv.pause()
                                    isPaused = true
                                } else {
                                    vv.start()
                                    isPaused = false
                                }
                            },
                        )
                    }
                    .pointerInput(playingItem?.id) {
                        var deltaMs = 0
                        detectHorizontalDragGestures(
                            onDragStart = { deltaMs = 0 },
                            onHorizontalDrag = { _, dragAmount ->
                                deltaMs += (dragAmount * 120).toInt()
                                val sec = deltaMs / 1000
                                seekHudText = if (sec >= 0) "快进 +${sec}s" else "快退 ${sec}s"
                            },
                            onDragEnd = {
                                val vv = videoViewRef
                                if (vv != null && deltaMs != 0) {
                                    val target = (vv.currentPosition + deltaMs).coerceAtLeast(0)
                                    runCatching { vv.seekTo(target) }
                                }
                                seekHudText = null
                            },
                            onDragCancel = { seekHudText = null },
                        )
                    },
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                            setVideoURI(Uri.parse(playingItem!!.videoUrl))
                            setOnPreparedListener { mp ->
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    runCatching {
                                        mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed)
                                    }
                                }
                                isPaused = false
                                start()
                            }
                            videoViewRef = this
                        }
                    },
                    update = { vv ->
                        videoViewRef = vv
                        val url = playingItem?.videoUrl ?: return@AndroidView
                        if (vv.tag != url) {
                            vv.tag = url
                            vv.setVideoURI(Uri.parse(url))
                            isPaused = false
                            vv.start()
                        }
                    },
                )
                if (isPaused) {
                    Icon(
                        imageVector = PyIcons.play,
                        contentDescription = "已暂停",
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(52.dp),
                    )
                }
                seekHudText?.let { hud ->
                    Text(
                        text = hud,
                        style = type.headline,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.65f))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
                Text(
                    text = "${playbackSpeed}x",
                    style = type.caption,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable {
                            playbackSpeed = when (playbackSpeed) {
                                1.0f -> 1.5f
                                1.5f -> 2.0f
                                else -> 1.0f
                            }
                            feedback = "已切换倍速：${playbackSpeed}x（双击暂停/播放，左右滑快进退）"
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (items.isEmpty() && !loading) {
                item {
                    PyGroupedCard {
                        PyEmptyState(
                            icon = PyIcons.finder,
                            title = "暂无视频号动态",
                            description = "可下拉刷新或在上方搜索感兴趣的视频号内容。",
                        )
                    }
                }
            } else {
                items(items.size) { idx ->
                    val item = items[idx]
                    PyGroupedCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (item.videoUrl.isNotBlank()) {
                                        playingItem = item
                                    } else {
                                        scope.launch {
                                            val prep = runCatching {
                                                callMobileFeature(
                                                    featureCall,
                                                    "finder_prepare_video",
                                                    JSONObject().put("objectId", item.id),
                                                )
                                            }.getOrNull()
                                            val url = prep?.optJSONObject("data")?.optString("url")
                                                ?: prep?.optString("url")
                                                ?: ""
                                            if (url.isNotBlank()) {
                                                playingItem = item.copy(videoUrl = url)
                                            } else {
                                                feedback = "该视频暂无可播放地址"
                                            }
                                        }
                                    }
                                }
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(item.author.ifBlank { "视频号创作者" }, style = type.footnote, color = colors.accent)
                            Text(item.title.ifBlank { "无标题视频" }, style = type.body, color = colors.primaryText, maxLines = 3)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("赞 ${item.likeCount}", style = type.caption, color = colors.secondaryText)
                                Text(
                                    text = "点赞",
                                    style = type.footnote,
                                    color = colors.accent,
                                    modifier = Modifier.clickable {
                                        scope.launch {
                                            runCatching {
                                                callMobileFeature(
                                                    featureCall,
                                                    "finder_action",
                                                    JSONObject().put("op", "like").put("objectId", item.id),
                                                )
                                            }.onSuccess { feedback = "已点赞" }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun parseFinderItems(reply: JSONObject): List<FinderFeedItem> {
    val data = reply.optJSONObject("data") ?: reply
    val arr = data.optJSONArray("objects")
        ?: data.optJSONArray("items")
        ?: data.optJSONArray("feeds")
        ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").ifBlank { obj.optString("objectId") }
            val author = obj.optString("nickname").ifBlank { obj.optString("author") }
            val title = obj.optString("description").ifBlank { obj.optString("title") }
            val videoUrl = obj.optString("videoUrl").ifBlank { obj.optString("url") }
            val coverUrl = obj.optString("coverUrl").ifBlank { obj.optString("thumbUrl") }
            val likes = obj.optInt("likeCount", 0)
            add(FinderFeedItem(id = id, author = author, title = title, videoUrl = videoUrl, coverUrl = coverUrl, likeCount = likes))
        }
    }
}

// =====================================================================
// 听一听 Ting
// =====================================================================

private data class TingTrackItem(
    val id: String,
    val title: String,
    val author: String,
    val streamUrl: String,
)

@Composable
internal fun TingScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var query by remember { mutableStateOf("") }
    var tracks by remember { mutableStateOf<List<TingTrackItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }

    fun playTrack(track: TingTrackItem) {
        if (track.streamUrl.isBlank()) {
            localError = "当前条目无可用音频流"
            return
        }
        localError = null
        TingPlaybackService.play(
            context = context,
            trackId = track.id,
            title = track.title.ifBlank { "听一听" },
            author = track.author.ifBlank { "小而美音频" },
            url = track.streamUrl,
        )
    }

    fun loadTracks(search: String = "") {
        scope.launch {
            loading = true
            localError = null
            val params = JSONObject().apply {
                if (search.isBlank()) {
                    put("op", "discover")
                } else {
                    put("op", "search")
                    put("query", search)
                }
            }
            runCatching { callMobileFeature(featureCall, "ting_action", params) }
                .onSuccess { reply ->
                    val data = reply.optJSONObject("data") ?: reply
                    val arr = data.optJSONArray("items") ?: data.optJSONArray("tracks") ?: JSONArray()
                    tracks = buildList {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            add(
                                TingTrackItem(
                                    id = obj.optString("id").ifBlank { obj.optString("listenId") },
                                    title = obj.optString("title").ifBlank { obj.optString("name") },
                                    author = obj.optString("author").ifBlank { obj.optString("singer") },
                                    streamUrl = obj.optString("url").ifBlank { obj.optString("audioUrl") },
                                ),
                            )
                        }
                    }
                }
                .onFailure { localError = it.message }
            loading = false
        }
    }

    LaunchedEffect(Unit) { loadTracks() }

    val activeTitle = TingPlaybackState.title
    val activeAuthor = TingPlaybackState.author
    val isPlaying = TingPlaybackState.isPlaying
    val displayError = localError ?: TingPlaybackState.error

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "听一听", onBack = onBack)
        Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索音乐、播客或有声书",
                onSubmit = { loadTracks(query.trim()) },
            )
        }
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        displayError?.let {
            Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }

        if (activeTitle.isNotBlank()) {
            PyGroupedCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(activeTitle, style = type.headline, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = "${activeAuthor.ifBlank { "听一听" }} · 后台播放中",
                            style = type.caption,
                            color = colors.secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        imageVector = if (isPlaying) PyIcons.pause else PyIcons.play,
                        contentDescription = if (isPlaying) "暂停" else "播放",
                        tint = colors.accent,
                        modifier = Modifier
                            .size(28.dp)
                            .clickable { TingPlaybackService.toggle(context) },
                    )
                    Icon(
                        imageVector = PyIcons.close,
                        contentDescription = "停止后台播放",
                        tint = colors.tertiaryText,
                        modifier = Modifier
                            .size(22.dp)
                            .clickable { TingPlaybackService.stop(context) },
                    )
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (tracks.isEmpty() && !loading) {
                item {
                    PyGroupedCard {
                        PyEmptyState(icon = PyIcons.ting, title = "暂无音频推荐", description = "试试在上方搜索歌曲或播客。")
                    }
                }
            } else {
                item {
                    PyGroupedCard {
                        tracks.forEachIndexed { idx, track ->
                            if (idx > 0) PyRowDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { playTrack(track) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(PyIcons.music, contentDescription = null, tint = colors.tintIndigo, modifier = Modifier.size(22.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(track.title.ifBlank { "未命名音频" }, style = type.body, color = colors.primaryText, maxLines = 1)
                                    Text(track.author.ifBlank { "未知作者" }, style = type.caption, color = colors.secondaryText, maxLines = 1)
                                }
                                Icon(PyIcons.play, contentDescription = "播放", tint = colors.accent, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

// =====================================================================
// 看一看 TopStory
// =====================================================================

private data class TopStoryItem(
    val title: String,
    val source: String,
    val summary: String,
    val url: String,
)

@Composable
internal fun TopStoryScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onOpenWebUrl: (url: String, title: String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var query by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<TopStoryItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

    fun load(keyword: String = "") {
        scope.launch {
            loading = true
            val params = JSONObject().apply {
                if (keyword.isBlank()) {
                    put("op", "feed")
                } else {
                    put("op", "search")
                    put("query", keyword)
                }
            }
            val reply = runCatching { callMobileFeature(featureCall, "topstory_action", params) }.getOrNull()
            val data = reply?.optJSONObject("data") ?: reply
            val arr = data?.optJSONArray("items") ?: data?.optJSONArray("articles") ?: JSONArray()
            items = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = obj.optString("title")
                    val url = obj.optString("url").ifBlank { obj.optString("link") }
                    if (title.isBlank() && url.isBlank()) continue
                    add(
                        TopStoryItem(
                            title = title.ifBlank { url },
                            source = obj.optString("source").ifBlank { obj.optString("author") },
                            summary = obj.optString("summary").ifBlank { obj.optString("digest") },
                            url = url,
                        ),
                    )
                }
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) { load() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "看一看", onBack = onBack)
        Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索看一看热点文章",
                onSubmit = { load(query.trim()) },
            )
        }
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (items.isEmpty() && !loading) {
                item {
                    PyGroupedCard {
                        PyEmptyState(icon = PyIcons.topStory, title = "暂无推荐文章", description = "可通过顶部搜索框查找热点资讯。")
                    }
                }
            } else {
                item {
                    PyGroupedCard {
                        items.forEachIndexed { idx, article ->
                            if (idx > 0) PyRowDivider()
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (article.url.isNotBlank()) onOpenWebUrl(article.url, article.title)
                                    }
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(article.title, style = type.headline, color = colors.primaryText, maxLines = 2)
                                if (article.summary.isNotBlank()) {
                                    Text(article.summary, style = type.footnote, color = colors.secondaryText, maxLines = 2)
                                }
                                if (article.source.isNotBlank()) {
                                    Text(article.source, style = type.caption, color = colors.tertiaryText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// =====================================================================
// 搜一搜 Global Search
// =====================================================================

private data class GlobalSearchResult(
    val kind: String,
    val title: String,
    val subtitle: String,
    val url: String = "",
    val appId: String = "",
)

@Composable
internal fun GlobalSearchScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onOpenWebUrl: (url: String, title: String) -> Unit,
    onLaunchMiniProgram: (MiniProgramLaunchParams) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<GlobalSearchResult>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

    fun search() {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        scope.launch {
            loading = true
            val aggregated = mutableListOf<GlobalSearchResult>()
            val webReply = runCatching {
                callMobileFeature(featureCall, "global_web_search", JSONObject().put("query", trimmed))
            }.getOrNull()
            val webArr = webReply?.optJSONObject("data")?.optJSONArray("items")
                ?: webReply?.optJSONArray("items")
                ?: JSONArray()
            for (i in 0 until webArr.length()) {
                val obj = webArr.optJSONObject(i) ?: continue
                val url = obj.optString("url").ifBlank { obj.optString("link") }
                val title = obj.optString("title").ifBlank { url }
                if (title.isNotBlank()) {
                    aggregated += GlobalSearchResult(
                        kind = "网页",
                        title = title,
                        subtitle = obj.optString("summary").ifBlank { url },
                        url = url,
                    )
                }
            }

            val mpReply = runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "miniprogram_search")
                        put("query", trimmed)
                        put("offset", 0)
                    },
                )
            }.getOrNull()
            val mpArr = mpReply?.optJSONArray("items") ?: JSONArray()
            for (i in 0 until mpArr.length()) {
                val obj = mpArr.optJSONObject(i) ?: continue
                val appId = obj.optString("appId").ifBlank { obj.optString("app_id") }
                if (appId.isNotBlank()) {
                    aggregated += GlobalSearchResult(
                        kind = "小程序",
                        title = obj.optString("nickname").ifBlank { appId },
                        subtitle = obj.optString("signature").ifBlank { appId },
                        appId = appId,
                    )
                }
            }
            results = aggregated
            loading = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "搜一搜", onBack = onBack)
        Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索文章、网页、公众号、小程序",
                onSubmit = { search() },
            )
        }
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (results.isEmpty() && !loading) {
                item {
                    PyGroupedCard {
                        PyEmptyState(icon = PyIcons.search, title = "全网搜一搜", description = "输入关键词后点击搜索键即可聚合查询网页与小程序。")
                    }
                }
            } else {
                item {
                    PyGroupedCard {
                        results.forEachIndexed { idx, res ->
                            if (idx > 0) PyRowDivider()
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (res.appId.isNotBlank()) {
                                            onLaunchMiniProgram(
                                                MiniProgramLaunchParams(
                                                    appId = res.appId,
                                                    title = res.title,
                                                    scene = 1005,
                                                ),
                                            )
                                        } else if (res.url.isNotBlank()) {
                                            onOpenWebUrl(res.url, res.title)
                                        }
                                    }
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(res.kind, style = type.caption, color = colors.accent)
                                Text(res.title, style = type.headline, color = colors.primaryText, maxLines = 2)
                                if (res.subtitle.isNotBlank()) {
                                    Text(res.subtitle, style = type.footnote, color = colors.secondaryText, maxLines = 2)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// =====================================================================
// 微信状态 TextStatus
// =====================================================================

@Composable
internal fun TextStatusScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var statusText by remember { mutableStateOf("") }
    var iconId by remember { mutableStateOf("1001") }
    var histories by remember { mutableStateOf<List<String>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun loadHistories() {
        scope.launch {
            val reply = runCatching { callMobileFeature(featureCall, "text_status_histories") }.getOrNull()
            val arr = reply?.optJSONObject("data")?.optJSONArray("histories")
                ?: reply?.optJSONArray("histories")
                ?: JSONArray()
            histories = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    val desc = obj?.optString("description")?.ifBlank { obj.optString("text") }
                    if (!desc.isNullOrBlank()) add(desc)
                }
            }
        }
    }

    LaunchedEffect(Unit) { loadHistories() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "微信状态", onBack = onBack)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                PySectionHeader("发布新状态")
                PyGroupedCard {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = statusText,
                            onValueChange = { statusText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("此刻的想法…") },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PyPrimaryButton(
                                text = "发布状态",
                                enabled = !busy && statusText.isNotBlank(),
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        notice = null
                                        runCatching {
                                            callMobileFeature(
                                                featureCall,
                                                "text_status_publish",
                                                JSONObject()
                                                    .put("description", statusText.trim())
                                                    .put("iconId", iconId),
                                            )
                                        }.onSuccess {
                                            notice = "状态已更新"
                                            statusText = ""
                                            loadHistories()
                                        }.onFailure { notice = it.message }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PySecondaryButton(
                                text = "结束状态",
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        runCatching { callMobileFeature(featureCall, "text_status_clear") }
                                            .onSuccess { notice = "已清除当前状态" }
                                            .onFailure { notice = it.message }
                                        busy = false
                                    }
                                },
                            )
                        }
                        notice?.let { Text(it, style = type.footnote, color = colors.accent) }
                    }
                }
            }
            item {
                PySectionHeader("历史状态")
                PyGroupedCard {
                    if (histories.isEmpty()) {
                        PyEmptyState(icon = PyIcons.add, title = "暂无历史状态")
                    } else {
                        histories.forEachIndexed { idx, entry ->
                            if (idx > 0) PyRowDivider()
                            Text(
                                text = entry,
                                style = type.body,
                                color = colors.primaryText,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

// =====================================================================
// 微信运动 WeRun & 卡包 CardPack
// =====================================================================

private data class WeRunRankEntry(
    val username: String,
    val displayName: String,
    val steps: Int,
    val likes: Int,
)

@Composable
internal fun WeRunScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var entries by remember { mutableStateOf<List<WeRunRankEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

    fun loadRank() {
        scope.launch {
            loading = true
            val reply = runCatching { callMobileFeature(featureCall, "werun_rank") }.getOrNull()
            val arr = reply?.optJSONObject("data")?.optJSONArray("ranks")
                ?: reply?.optJSONArray("ranks")
                ?: JSONArray()
            entries = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val u = obj.optString("username")
                    add(
                        WeRunRankEntry(
                            username = u,
                            displayName = obj.optString("nickname").ifBlank { u },
                            steps = obj.optInt("steps", obj.optInt("score", 0)),
                            likes = obj.optInt("likeCount", 0),
                        ),
                    )
                }
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) { loadRank() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "微信运动", onBack = onBack)
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
        ) {
            item {
                PyGroupedCard {
                    if (entries.isEmpty() && !loading) {
                        PyEmptyState(icon = PyIcons.thumbUp, title = "暂无步数排行")
                    } else {
                        entries.forEachIndexed { idx, row ->
                            if (idx > 0) PyRowDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text("${idx + 1}", style = type.headline, color = colors.accent)
                                PyAvatar(id = row.username, label = row.displayName, size = 38.dp)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(row.displayName, style = type.body, color = colors.primaryText, maxLines = 1)
                                    Text("${row.steps} 步", style = type.footnote, color = colors.secondaryText)
                                }
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            scope.launch {
                                                runCatching {
                                                    callMobileFeature(
                                                        featureCall,
                                                        "werun_like",
                                                        JSONObject().put("username", row.username),
                                                    )
                                                }
                                                loadRank()
                                            }
                                        }
                                        .padding(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(PyIcons.thumbUp, contentDescription = "点赞", tint = colors.tintOrange, modifier = Modifier.size(16.dp))
                                    Text("${row.likes}", style = type.caption, color = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CardPackScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type

    var cards by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        loading = true
        val reply = runCatching { callMobileFeature(featureCall, "card_pack_list") }.getOrNull()
        val arr = reply?.optJSONObject("data")?.optJSONArray("cards")
            ?: reply?.optJSONArray("cards")
            ?: JSONArray()
        cards = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("title").ifBlank { obj.optString("brandName") }
                val sub = obj.optString("subTitle").ifBlank { obj.optString("cardId") }
                if (title.isNotBlank()) add(title to sub)
            }
        }
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(title = "卡包", onBack = onBack)
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
        ) {
            item {
                PyGroupedCard {
                    if (cards.isEmpty() && !loading) {
                        PyEmptyState(icon = PyIcons.tag, title = "卡包为空", description = "暂无可用的会员卡或优惠券。")
                    } else {
                        cards.forEachIndexed { idx, (title, sub) ->
                            if (idx > 0) PyRowDivider()
                            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                Text(title, style = type.headline, color = colors.primaryText)
                                if (sub.isNotBlank()) {
                                    Text(sub, style = type.footnote, color = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
