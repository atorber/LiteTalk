package dev.agentwechat.litetalk.piliplus

import org.json.JSONObject

/**
 * B 站 playurl（`/x/player/wbi/playurl` / `/x/player/playurl`）的 DASH / durl 解析与选择。
 *
 * 纯逻辑层：不 import android.* / androidx.*，可直接在宿主单测里断言。
 * 与 iOS `PiliPlusAPI` 中 DASH 取流逻辑对齐：
 * - DASH 音视频分离：`dash.video[].baseUrl`(空则 `backupUrl[0]`) 与 `dash.audio[]`；
 * - 视频轨优先 AVC（codecid 7）以保证兼容，其次按带宽降序；
 * - 取不到 DASH（或关闭 DASH）时回退 `durl[].url` 的渐进流。
 */

/** DASH 轨道（视频 / 音频通用），对应 `dash.video[]` / `dash.audio[]` 的单个元素。 */
internal data class PiliDashTrack(
    val id: Int,
    val baseUrl: String,
    val backupUrls: List<String>,
    val bandwidth: Long,
    val codecId: Int,
    val codecs: String,
) {
    /** 首选可播放地址：优先 baseUrl，空则取首个 backup。 */
    val url: String
        get() = if (baseUrl.isNotBlank()) baseUrl else backupUrls.firstOrNull().orEmpty()
}

/** durl 渐进流分段，对应 `durl[]`。 */
internal data class PiliDurlTrack(
    val order: Int,
    val url: String,
    val backupUrls: List<String>,
) {
    val resolved: String
        get() = if (url.isNotBlank()) url else backupUrls.firstOrNull().orEmpty()
}

/** playurl 完整数据：DASH 分轨 + durl 渐进流 + 可选清晰度列表。 */
internal data class PiliPlayUrlInfo(
    val quality: Int,
    val acceptQuality: List<PiliQualityOption>,
    val dashVideo: List<PiliDashTrack>,
    val dashAudio: List<PiliDashTrack>,
    val durl: List<PiliDurlTrack>,
    val headers: Map<String, String>,
) {
    val hasDash: Boolean get() = dashVideo.isNotEmpty() || dashAudio.isNotEmpty()
    val hasDurl: Boolean get() = durl.any { it.resolved.isNotBlank() }
}

/** 播放决策：交给 Media3 建源的类型。 */
internal sealed interface PiliPlayDecision {
    /** DASH 合并（音视频分离）；[audioUrl] 为 null 时只播纯视频轨。 */
    data class Dash(val videoUrl: String, val audioUrl: String?) : PiliPlayDecision

    /** 渐进流（durl / mp4 / flv）。 */
    data class Progressive(val url: String) : PiliPlayDecision

    /** 无可用流。 */
    data object None : PiliPlayDecision
}

internal object PiliPlayUrl {

    /** 视频轨优先的 DASH codec id：7 = AVC（H.264），兼容性最好。 */
    private const val PREFERRED_VIDEO_CODEC = 7

    fun headers(): Map<String, String> = mapOf(
        "Referer" to PiliHttpConstants.referer,
        "User-Agent" to PiliHttpConstants.browserUserAgent,
    )

    /**
     * 解析 playurl 响应数据。DASH 与 durl 都取不到时返回 null。
     * [requestedQn] 用于当响应 `quality` 缺失时兜底。
     */
    fun parse(data: JSONObject, requestedQn: Int): PiliPlayUrlInfo? {
        val dash = data.optJSONObject("dash")
        val dashVideo = parseDashTracks(dash?.optJSONArray("video"))
        val dashAudio = parseDashTracks(dash?.optJSONArray("audio"))
        val durl = parseDurlTracks(data.optJSONArray("durl"))
        if (dashVideo.isEmpty() && dashAudio.isEmpty() && durl.none { it.resolved.isNotBlank() }) {
            return null
        }
        val quality = data.optInt("quality", requestedQn).let { if (it > 0) it else requestedQn }
        return PiliPlayUrlInfo(
            quality = quality,
            acceptQuality = parseAcceptQualities(data),
            dashVideo = dashVideo,
            dashAudio = dashAudio,
            durl = durl,
            headers = headers(),
        )
    }

    /** 省流偏好时把请求/选择清晰度压到 480P（qn=32）；否则保持用户默认清晰度。 */
    fun effectiveQuality(defaultQn: Int, dataSaver: Boolean): Int {
        if (!dataSaver) return defaultQn
        val base = if (defaultQn > 0) defaultQn else 64
        return base.coerceAtMost(32)
    }

    /** 从解析结果中选出一个可播放的决策。 */
    fun select(info: PiliPlayUrlInfo, preferDash: Boolean = true, dataSaver: Boolean = false): PiliPlayDecision {
        if (preferDash && info.dashVideo.isNotEmpty()) {
            val video = selectVideoTrack(info.dashVideo, preferLowBandwidth = dataSaver)
            val videoUrl = video?.url.orEmpty()
            if (videoUrl.isNotBlank()) {
                val audioUrl = selectAudioTrack(info.dashAudio, preferLowBandwidth = dataSaver)?.url?.takeIf { it.isNotBlank() }
                return PiliPlayDecision.Dash(videoUrl = videoUrl, audioUrl = audioUrl)
            }
        }
        val firstDurl = info.durl.firstOrNull { it.resolved.isNotBlank() }
        if (firstDurl != null) {
            return PiliPlayDecision.Progressive(firstDurl.resolved)
        }
        return PiliPlayDecision.None
    }

    /** 视频轨选择：优先 AVC，其次带宽降序；省流时在 AVC（或全部）中取最低带宽。 */
    fun selectVideoTrack(tracks: List<PiliDashTrack>, preferLowBandwidth: Boolean = false): PiliDashTrack? {
        val avc = tracks.filter { it.codecId == PREFERRED_VIDEO_CODEC && it.url.isNotBlank() }
        if (avc.isNotEmpty()) {
            return if (preferLowBandwidth) avc.minByOrNull { it.bandwidth } else avc.maxByOrNull { it.bandwidth }
        }
        val usable = tracks.filter { it.url.isNotBlank() }
        return if (preferLowBandwidth) usable.minByOrNull { it.bandwidth } else usable.maxByOrNull { it.bandwidth }
    }

    /** 音频轨选择：默认带宽降序；省流时取最低带宽。 */
    fun selectAudioTrack(tracks: List<PiliDashTrack>, preferLowBandwidth: Boolean = false): PiliDashTrack? {
        val usable = tracks.filter { it.url.isNotBlank() }
        return if (preferLowBandwidth) usable.minByOrNull { it.bandwidth } else usable.maxByOrNull { it.bandwidth }
    }

    private fun parseDashTracks(arr: org.json.JSONArray?): List<PiliDashTrack> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = mutableListOf<PiliDashTrack>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val base = item.optString("baseUrl", "")
            val backups = parseBackupUrls(item)
            if (base.isBlank() && backups.isEmpty()) continue
            out.add(
                PiliDashTrack(
                    id = item.optInt("id", 0),
                    baseUrl = base,
                    backupUrls = backups,
                    bandwidth = item.optLong("bandwidth", 0L),
                    codecId = item.optInt("codecid", 0),
                    codecs = item.optString("codecs", ""),
                ),
            )
        }
        return out
    }

    private fun parseDurlTracks(arr: org.json.JSONArray?): List<PiliDurlTrack> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = mutableListOf<PiliDurlTrack>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val url = item.optString("url", "")
            val backups = parseBackupUrls(item)
            if (url.isBlank() && backups.isEmpty()) continue
            out.add(PiliDurlTrack(order = item.optInt("order", i), url = url, backupUrls = backups))
        }
        return out.sortedBy { it.order }
    }

    /** `backupUrl`（字符串数组，DASH 用）与 `backup_url`（durl 用）两种键都要兼容。 */
    private fun parseBackupUrls(item: JSONObject): List<String> {
        fun read(key: String): List<String> {
            val arr = item.optJSONArray(key) ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val v = arr.optString(i, "").trim()
                if (v.isNotEmpty()) out.add(v)
            }
            return out
        }
        return read("backupUrl") + read("backup_url")
    }

    private fun parseAcceptQualities(data: JSONObject): List<PiliQualityOption> {
        val acceptQn = data.optJSONArray("accept_quality")
        if (acceptQn == null || acceptQn.length() == 0) {
            return listOf(PiliQualityOption(data.optInt("quality", 0), PiliParsers.qualityFallbackLabel(data.optInt("quality", 0))))
        }
        val acceptDesc = data.optJSONArray("accept_description")
        val out = mutableListOf<PiliQualityOption>()
        for (i in 0 until acceptQn.length()) {
            val q = acceptQn.optInt(i, 0)
            if (q <= 0) continue
            val rawLabel = if (acceptDesc != null && i < acceptDesc.length()) acceptDesc.optString(i, "") else ""
            out.add(PiliQualityOption(q, rawLabel.ifBlank { PiliParsers.qualityFallbackLabel(q) }))
        }
        if (out.isEmpty()) {
            val q = data.optInt("quality", 0)
            out.add(PiliQualityOption(q, PiliParsers.qualityFallbackLabel(q)))
        }
        return out
    }
}

/** 选流 + 备用回退 URL（durl / 另行取回的 streamUrl）。 */
internal data class PiliPlaybackSelection(
    val spec: PiliMediaSourceSpec,
    val fallbackUrl: String? = null,
)

/**
 * 可达视频详情页的播放规划：把 playurl 解析结果映射成 Media3 建源 spec，
 * 同时保留 durl / streamUrl 作为失败回退。纯逻辑，可在宿主单测直接断言：
 * - DASH 直链只生成 `PiliMediaSourceSpec.DashTracks`（`ProgressiveMediaSource` 合并），
 *   绝不生成 `DashManifest`/`DashMediaSource`；
 * - DASH+durl 时主路 DASH、回退 durl；
 * - durl-only 或 playurl 缺失时回退 `streamUrl` 渐进流。
 */
internal object PiliPlaybackPlanner {
    fun select(
        info: PiliPlayUrlInfo?,
        streamUrl: String?,
        headers: Map<String, String>,
        dataSaver: Boolean = false,
    ): PiliPlaybackSelection? {
        fun streamFallback(): String? = streamUrl?.trim()?.takeIf { it.isNotBlank() }
        if (info != null) {
            when (val decision = PiliPlayUrl.select(info, preferDash = true, dataSaver = dataSaver)) {
                is PiliPlayDecision.Dash -> {
                    val durlFallback = info.durl.firstOrNull { it.resolved.isNotBlank() }?.resolved
                    return PiliPlaybackSelection(
                        spec = PiliMedia3Planner.dashSpec(decision.videoUrl, decision.audioUrl, headers),
                        fallbackUrl = durlFallback ?: streamFallback(),
                    )
                }
                is PiliPlayDecision.Progressive -> {
                    val backupDurl = info.durl
                        .firstOrNull { it.resolved.isNotBlank() && it.resolved != decision.url }
                        ?.resolved
                    return PiliPlaybackSelection(
                        spec = PiliMedia3Planner.classifyHttpStream(decision.url, headers),
                        fallbackUrl = backupDurl ?: streamFallback(),
                    )
                }
                PiliPlayDecision.None -> Unit
            }
        }
        return streamFallback()?.let { url ->
            PiliPlaybackSelection(
                spec = PiliMedia3Planner.classifyHttpStream(url, headers),
                fallbackUrl = null,
            )
        }
    }
}
