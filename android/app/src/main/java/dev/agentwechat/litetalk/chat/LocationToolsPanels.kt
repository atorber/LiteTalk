package dev.agentwechat.litetalk.chat

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class PickedLocation(
    val name: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
    val poiId: String? = null,
)

private val PRESET_POIS = listOf(
    PickedLocation("上海市人民广场", "上海市黄浦区人民大道200号", 31.2304, 121.4737),
    PickedLocation("北京市国贸中心", "北京市朝阳区建国门外大街1号", 39.9087, 116.4585),
    PickedLocation("深圳市腾讯滨海大厦", "广东省深圳市南山区海天二路33号", 22.5228, 113.9367),
    PickedLocation("杭州市西湖断桥", "浙江省杭州市西湖区北山街", 30.2586, 120.1516),
    PickedLocation("广州市广州塔", "广东省广州市海珠区阅江西路222号", 23.1064, 113.3245),
)

@SuppressLint("MissingPermission")
private fun readDeviceLastKnownLocation(context: Context): Location? {
    val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    if (!fine && !coarse) return null
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    val providers = listOf(
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.PASSIVE_PROVIDER,
    )
    var best: Location? = null
    for (p in providers) {
        val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
        if (best == null || loc.time > best.time) best = loc
    }
    return best
}

/**
 * 位置选择与实时位置共享弹窗：
 * - 自动请求定位权限读取系统 GPS / 网络坐标
 * - 调用 `mobile_feature: get_poi_list` 拉取附近真实 POI
 * - 支持发送静态位置卡片，或在聊天页中进入实时位置共享 (`track_room_enter` / `track_room_refresh` / `track_room_exit`)
 */
@Composable
internal fun LocationPickerDialog(
    callFeature: (suspend (JSONObject) -> JSONObject)? = null,
    recipientForLiveShare: String? = null,
    initialLocation: PickedLocation? = null,
    onDismiss: () -> Unit,
    onConfirm: (PickedLocation) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var name by remember { mutableStateOf(initialLocation?.name.orEmpty()) }
    var address by remember { mutableStateOf(initialLocation?.address.orEmpty()) }
    var latText by remember {
        mutableStateOf(
            initialLocation?.latitude?.let { String.format(Locale.US, "%.6f", it) } ?: "31.230400",
        )
    }
    var lonText by remember {
        mutableStateOf(
            initialLocation?.longitude?.let { String.format(Locale.US, "%.6f", it) } ?: "121.473700",
        )
    }
    var poiId by remember { mutableStateOf(initialLocation?.poiId) }
    var keyword by remember { mutableStateOf("") }
    var pois by remember { mutableStateOf<List<PickedLocation>>(PRESET_POIS) }
    var loadingPois by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }

    // 实时位置共享状态
    var liveTrackRoomId by remember { mutableStateOf<String?>(null) }
    var liveShareBusy by remember { mutableStateOf(false) }
    var liveShareTicks by remember { mutableStateOf(0) }

    fun fetchNearbyPois(lat: Double, lon: Double, query: String) {
        if (callFeature == null) {
            pois = if (query.isBlank()) PRESET_POIS else PRESET_POIS.filter {
                it.name.contains(query, ignoreCase = true) || it.address.contains(query, ignoreCase = true)
            }
            return
        }
        scope.launch {
            loadingPois = true
            runCatching {
                callFeature(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "get_poi_list")
                        .put(
                            "params",
                            JSONObject()
                                .put("latitude", lat)
                                .put("longitude", lon)
                                .put("keyword", query),
                        ),
                )
            }.onSuccess { reply ->
                val data = reply.optJSONObject("data") ?: reply
                val arr = data.optJSONArray("pois")
                    ?: data.optJSONArray("items")
                    ?: data.optJSONArray("list")
                    ?: JSONArray()
                val parsed = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val pName = obj.optString("name").ifBlank { obj.optString("title") }
                        val pLat = obj.optDouble("latitude", obj.optDouble("lat", Double.NaN))
                        val pLon = obj.optDouble("longitude", obj.optDouble("lng", Double.NaN))
                        if (pName.isNotBlank() && !pLat.isNaN() && !pLon.isNaN()) {
                            add(
                                PickedLocation(
                                    name = pName,
                                    address = obj.optString("address").ifBlank { obj.optString("addr") },
                                    latitude = pLat,
                                    longitude = pLon,
                                    poiId = obj.optString("poiId").ifBlank { obj.optString("poi_id") }.ifBlank { null },
                                ),
                            )
                        }
                    }
                }
                if (parsed.isNotEmpty()) {
                    pois = parsed
                    if (name.isBlank()) {
                        val first = parsed.first()
                        name = first.name
                        address = first.address
                        poiId = first.poiId
                    }
                } else {
                    pois = PRESET_POIS
                }
            }.onFailure {
                pois = PRESET_POIS
            }
            loadingPois = false
        }
    }

    fun applyDeviceLocation() {
        val loc = readDeviceLastKnownLocation(context)
        if (loc != null) {
            latText = String.format(Locale.US, "%.6f", loc.latitude)
            lonText = String.format(Locale.US, "%.6f", loc.longitude)
            if (name.isBlank()) name = "我的当前位置"
            statusText = "已获取设备坐标 (${String.format(Locale.US, "%.4f, %.4f", loc.latitude, loc.longitude)})"
            fetchNearbyPois(loc.latitude, loc.longitude, keyword)
        } else {
            statusText = "未获取到系统缓存定位，可直接从下方选择或手动输入坐标。"
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.any { it }) {
            applyDeviceLocation()
        } else {
            statusText = "未授予定位权限，可手动输入坐标或选择推荐地点。"
        }
    }

    LaunchedEffect(Unit) {
        val loc = readDeviceLastKnownLocation(context)
        if (loc != null && initialLocation == null) {
            latText = String.format(Locale.US, "%.6f", loc.latitude)
            lonText = String.format(Locale.US, "%.6f", loc.longitude)
            if (name.isBlank()) name = "我的当前位置"
            fetchNearbyPois(loc.latitude, loc.longitude, "")
        }
    }

    // 实时位置共享定时刷新
    LaunchedEffect(liveTrackRoomId) {
        val roomId = liveTrackRoomId ?: return@LaunchedEffect
        while (liveTrackRoomId == roomId) {
            delay(5000L)
            val loc = readDeviceLastKnownLocation(context)
            val lat = loc?.latitude ?: latText.toDoubleOrNull() ?: 31.2304
            val lon = loc?.longitude ?: lonText.toDoubleOrNull() ?: 121.4737
            runCatching {
                callFeature?.invoke(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "track_room_refresh")
                        .put(
                            "params",
                            JSONObject()
                                .put("track_room_id", roomId)
                                .put("latitude", lat)
                                .put("longitude", lon)
                                .put("heading", loc?.bearing?.toDouble() ?: 0.0)
                                .put("refresh_type", 0),
                        ),
                )
            }
            liveShareTicks++
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val roomId = liveTrackRoomId
            if (roomId != null && callFeature != null) {
                scope.launch {
                    runCatching {
                        callFeature(
                            JSONObject()
                                .put("action", "mobile_feature")
                                .put("feature", "track_room_exit")
                                .put("params", JSONObject().put("track_room_id", roomId)),
                        )
                    }
                }
            }
        }
    }

    val parsedLat = latText.toDoubleOrNull()
    val parsedLon = lonText.toDoubleOrNull()
    val valid = parsedLat != null && parsedLon != null &&
        parsedLat in -90.0..90.0 && parsedLon in -180.0..180.0 && name.trim().isNotEmpty()

    PyDialog(
        onDismiss = onDismiss,
        title = "选择位置",
        subtitle = if (liveTrackRoomId != null) "实时位置共享中（已同步 $liveShareTicks 次）" else null,
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(
                enabled = valid,
                onClick = {
                    onConfirm(
                        PickedLocation(
                            name = name.trim(),
                            address = address.trim(),
                            latitude = parsedLat!!,
                            longitude = parsedLon!!,
                            poiId = poiId,
                        ),
                    )
                },
            ) { Text("发送位置") }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CoordinateMapPreviewCard(
                latitude = parsedLat ?: 31.2304,
                longitude = parsedLon ?: 121.4737,
                label = name.ifBlank { "拖动或选择下方地点" },
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PySecondaryButton(
                    text = "获取当前定位",
                    onClick = {
                        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        if (hasPerm) applyDeviceLocation()
                        else permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    },
                    modifier = Modifier.weight(1f),
                )
                if (!recipientForLiveShare.isNullOrBlank() && callFeature != null) {
                    PySecondaryButton(
                        text = if (liveTrackRoomId != null) "结束实时共享" else if (liveShareBusy) "进入中…" else "共享实时位置",
                        enabled = !liveShareBusy,
                        onClick = {
                            scope.launch {
                                liveShareBusy = true
                                val existing = liveTrackRoomId
                                if (existing != null) {
                                    runCatching {
                                        callFeature(
                                            JSONObject()
                                                .put("action", "mobile_feature")
                                                .put("feature", "track_room_exit")
                                                .put("params", JSONObject().put("track_room_id", existing)),
                                        )
                                    }
                                    liveTrackRoomId = null
                                    statusText = "已结束实时位置共享。"
                                } else {
                                    runCatching {
                                        callFeature(
                                            JSONObject()
                                                .put("action", "mobile_feature")
                                                .put("feature", "track_room_enter")
                                                .put("params", JSONObject().put("chat_name", recipientForLiveShare)),
                                        )
                                    }.onSuccess { reply ->
                                        val roomId = reply.optString("trackRoomId")
                                            .ifBlank { reply.optJSONObject("data")?.optString("trackRoomId").orEmpty() }
                                            .ifBlank { reply.optString("track_room_id") }
                                        if (roomId.isNotBlank()) {
                                            liveTrackRoomId = roomId
                                            liveShareTicks = 1
                                            statusText = "已开启实时位置共享。"
                                        } else {
                                            statusText = reply.optString("error").ifBlank { "服务器未返回实时共享房间号。" }
                                        }
                                    }.onFailure {
                                        statusText = "开启实时位置共享失败。"
                                    }
                                }
                                liveShareBusy = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            statusText?.let {
                Text(it, style = type.caption, color = colors.secondaryText)
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(80) },
                label = { Text("地点名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = address,
                onValueChange = { address = it.take(140) },
                label = { Text("详细地址（可选）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = latText,
                    onValueChange = { latText = it.take(16) },
                    label = { Text("纬度") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = lonText,
                    onValueChange = { lonText = it.take(16) },
                    label = { Text("经度") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }

            PySearchField(
                value = keyword,
                onValueChange = { keyword = it },
                placeholder = "搜索附近地点 (POI)",
                onSubmit = {
                    fetchNearbyPois(parsedLat ?: 31.2304, parsedLon ?: 121.4737, keyword.trim())
                },
            )

            if (loadingPois) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在检索附近地点…", style = type.caption, color = colors.secondaryText)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 150.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(pois, key = { "${it.name}:${it.latitude}:${it.longitude}" }) { poi ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(PyDim.smallCorner))
                                .background(colors.groupedBackground)
                                .clickable {
                                    name = poi.name
                                    address = poi.address
                                    latText = String.format(Locale.US, "%.6f", poi.latitude)
                                    lonText = String.format(Locale.US, "%.6f", poi.longitude)
                                    poiId = poi.poiId
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Text(poi.name, style = type.subheadline, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (poi.address.isNotBlank()) {
                                Text(poi.address, style = type.caption, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 聊天位置消息查看弹窗：展示地图坐标预览、复制坐标与外部地图 App 导航。 */
@Composable
internal fun LocationViewerDialog(
    location: PickedLocation,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val colors = PyTheme.colors
    val type = PyTheme.type
    val coordLabel = String.format(Locale.US, "%.6f, %.6f", location.latitude, location.longitude)

    PyDialog(
        onDismiss = onDismiss,
        title = location.name.ifBlank { "位置信息" },
        subtitle = location.address.ifBlank { coordLabel },
        size = PyDialogSize.Md,
        actions = {
            TextButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("location", "${location.name} ${location.address} ($coordLabel)".trim()))
                    onNotice("已复制位置与坐标。")
                },
            ) { Text("复制坐标") }
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CoordinateMapPreviewCard(
                latitude = location.latitude,
                longitude = location.longitude,
                label = location.name.ifBlank { coordLabel },
            )
            if (location.address.isNotBlank()) {
                Text("地址：${location.address}", style = type.subheadline, color = colors.primaryText)
            }
            Text("经纬度：$coordLabel", style = type.caption, color = colors.secondaryText)
            PyRowDivider()
            PyPrimaryButton(
                text = "在系统地图中打开导航",
                onClick = {
                    val uri = Uri.parse(
                        "geo:${location.latitude},${location.longitude}?q=${location.latitude},${location.longitude}(${Uri.encode(location.name.ifBlank { "位置" })})",
                    )
                    val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                        .onFailure { onNotice("设备上未安装支持地理坐标的地图应用。") }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CoordinateMapPreviewCard(
    latitude: Double,
    longitude: Double,
    label: String,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val gridTint = colors.accent.copy(alpha = 0.18f)
    val roadTint = colors.secondaryText.copy(alpha = 0.14f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(104.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.groupedBackground),
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val step = 28f
            var x = 0f
            while (x < size.width) {
                drawLine(gridTint, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                x += step
            }
            var y = 0f
            while (y < size.height) {
                drawLine(gridTint, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                y += step
            }
            // 示意主干道交叉线
            drawLine(roadTint, Offset(0f, size.height * 0.62f), Offset(size.width, size.height * 0.36f), strokeWidth = 6f)
            drawLine(roadTint, Offset(size.width * 0.38f, 0f), Offset(size.width * 0.62f, size.height), strokeWidth = 5f)
            drawCircle(
                color = colors.accent.copy(alpha = 0.22f),
                radius = 22f,
                center = Offset(size.width / 2f, size.height / 2f),
            )
        }
        Icon(
            imageVector = PyIcons.location,
            contentDescription = null,
            tint = colors.destructive,
            modifier = Modifier
                .align(Alignment.Center)
                .size(28.dp),
        )
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.cardBackground.copy(alpha = 0.92f),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp),
        ) {
            Text(
                text = "$label · ${String.format(Locale.US, "%.4f, %.4f", latitude, longitude)}",
                style = type.caption2.copy(fontWeight = FontWeight.Medium),
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}
