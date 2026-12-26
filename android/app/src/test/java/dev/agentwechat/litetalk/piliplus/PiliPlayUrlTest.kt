package dev.agentwechat.litetalk.piliplus

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DASH / durl 播放信息解析与选流（纯函数）测试。 */
class PiliPlayUrlTest {

    private val dashFull = JSONObject(
        """{"quality":80,"accept_quality":[80,64],"accept_description":["高清 1080P","高清 720P"],
        "dash":{
          "video":[{"id":80,"baseUrl":"https://upos/v.m4s","backupUrl":["https://upos/vb.m4s"],"bandwidth":500000,"codecid":7}],
          "audio":[{"id":30280,"baseUrl":"https://upos/a.m4s","bandwidth":128000,"codecid":0}]
        },
        "durl":[{"url":"https://upos/durl.m4s","order":1}]}""",
    )

    @Test
    fun parseReadsDashAndDurlAndQuality() {
        val info = PiliPlayUrl.parse(dashFull, 64)!!
        assertEquals(80, info.quality)
        assertEquals(2, info.acceptQuality.size)
        assertEquals(80, info.acceptQuality[0].qn)
        assertEquals("高清 1080P", info.acceptQuality[0].label)
        assertTrue(info.hasDash)
        assertTrue(info.hasDurl)
        assertEquals("https://www.bilibili.com/", info.headers["Referer"])
        assertEquals(PiliHttpConstants.browserUserAgent, info.headers["User-Agent"])
    }

    @Test
    fun selectPrefersDashMergingVideoAndAudio() {
        val info = PiliPlayUrl.parse(dashFull, 64)!!
        val decision = PiliPlayUrl.select(info, preferDash = true)
        assertTrue(decision is PiliPlayDecision.Dash)
        decision as PiliPlayDecision.Dash
        assertEquals("https://upos/v.m4s", decision.videoUrl)
        assertEquals("https://upos/a.m4s", decision.audioUrl)
    }

    @Test
    fun selectFallsBackToDurlWhenPreferringProgressive() {
        val info = PiliPlayUrl.parse(dashFull, 64)!!
        val decision = PiliPlayUrl.select(info, preferDash = false)
        assertTrue(decision is PiliPlayDecision.Progressive)
        assertEquals("https://upos/durl.m4s", (decision as PiliPlayDecision.Progressive).url)
    }

    @Test
    fun selectFallsBackToDurlWhenDashMissing() {
        val onlyDurl = PiliPlayUrl.parse(JSONObject("{\"quality\":32,\"durl\":[{\"url\":\"https://upos/d.m4s\"}]}"), 32)!!
        val decision = PiliPlayUrl.select(onlyDurl, preferDash = true)
        assertTrue(decision is PiliPlayDecision.Progressive)
        assertEquals("https://upos/d.m4s", (decision as PiliPlayDecision.Progressive).url)
    }

    @Test
    fun dashVideoOnlyYieldsVideoWithoutAudio() {
        val data = JSONObject(
            """{"dash":{"video":[{"id":80,"baseUrl":"https://upos/v.m4s","bandwidth":400,"codecid":7}]}}""",
        )
        val decision = PiliPlayUrl.select(PiliPlayUrl.parse(data, 80)!!, preferDash = true)
        assertTrue(decision is PiliPlayDecision.Dash)
        val dash = decision as PiliPlayDecision.Dash
        assertEquals("https://upos/v.m4s", dash.videoUrl)
        assertNull(dash.audioUrl)
    }

    @Test
    fun selectVideoTrackPrefersAvcOverHigherBandwidthHevc() {
        val avc = PiliDashTrack(id = 64, baseUrl = "https://avc", backupUrls = emptyList(), bandwidth = 1000, codecId = 7, codecs = "avc")
        val hevc = PiliDashTrack(id = 80, baseUrl = "https://hevc", backupUrls = emptyList(), bandwidth = 9000, codecId = 12, codecs = "hev")
        val picked = PiliPlayUrl.selectVideoTrack(listOf(hevc, avc))
        assertEquals("https://avc", picked?.url)
    }

    @Test
    fun selectVideoTrackFallsBackToHighestBandwidthWhenNoAvc() {
        val hevc = PiliDashTrack(id = 80, baseUrl = "https://hevc", backupUrls = emptyList(), bandwidth = 9000, codecId = 12, codecs = "hev")
        val av1 = PiliDashTrack(id = 80, baseUrl = "https://av1", backupUrls = emptyList(), bandwidth = 2000, codecId = 13, codecs = "av01")
        assertEquals("https://hevc", PiliPlayUrl.selectVideoTrack(listOf(av1, hevc))?.url)
    }

    @Test
    fun selectAudioTrackPicksHighestBandwidth() {
        val low = PiliDashTrack(id = 30216, baseUrl = "https://low", backupUrls = emptyList(), bandwidth = 64000, codecId = 0, codecs = "aac")
        val high = PiliDashTrack(id = 30232, baseUrl = "https://high", backupUrls = emptyList(), bandwidth = 192000, codecId = 0, codecs = "aac")
        assertEquals("https://high", PiliPlayUrl.selectAudioTrack(listOf(low, high))?.url)
    }

    @Test
    fun dashTrackUsesBackupUrlWhenBaseUrlBlank() {
        val track = PiliDashTrack(id = 64, baseUrl = "", backupUrls = listOf("https://upos/backup.m4s"), bandwidth = 100, codecId = 7, codecs = "")
        assertEquals("https://upos/backup.m4s", track.url)
    }

    @Test
    fun durlReadsBackupUrlField() {
        val data = JSONObject("{\"durl\":[{\"backup_url\":[\"https://upos/b.m4s\"]}]}")
        val info = PiliPlayUrl.parse(data, 32)!!
        val decision = PiliPlayUrl.select(info, preferDash = true)
        assertTrue(decision is PiliPlayDecision.Progressive)
        assertEquals("https://upos/b.m4s", (decision as PiliPlayDecision.Progressive).url)
    }

    @Test
    fun parseReturnsNullWhenNothingPlayable() {
        assertNull(PiliPlayUrl.parse(JSONObject("{}"), 64))
        assertNull(PiliPlayUrl.parse(JSONObject("{\"durl\":[]}"), 64))
        assertEquals(PiliPlayDecision.None, PiliPlayUrl.select(PiliPlayUrlInfo(0, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap()), preferDash = true))
    }

    private val dashOnly = PiliPlayUrl.parse(
        JSONObject(
            """{"quality":80,"dash":{
              "video":[{"id":80,"baseUrl":"https://upos/v_only.m4s","bandwidth":500000,"codecid":7}],
              "audio":[{"id":30280,"baseUrl":"https://upos/a_only.m4s","bandwidth":128000,"codecid":0}]
            }}""",
        ),
        80,
    )!!

    private val durlOnly = PiliPlayUrl.parse(
        JSONObject("""{"quality":32,"durl":[{"url":"https://upos/only.mp4","order":1}]}"""),
        32,
    )!!

    @Test
    fun dashDirectLinksNeverPlanDashMediaSourceForAllResponseFixtures() {
        val headers = PiliPlayUrl.headers()

        // DASH-only fixture: direct .m4s tracks -> Progressive merge plan, not DashMediaSource.
        val dashOnlySelection = PiliPlaybackPlanner.select(dashOnly, streamUrl = null, headers = headers)!!
        assertEquals(PiliSourceKind.DASH_DIRECT_TRACKS, PiliMedia3Planner.plan(dashOnlySelection.spec).kind)
        assertFalse(PiliMedia3Planner.plan(dashOnlySelection.spec).usesDashMediaSource)
        assertTrue(dashOnlySelection.spec is PiliMediaSourceSpec.DashTracks)
        assertNull(dashOnlySelection.fallbackUrl)

        // DASH+durl fixture: primary DASH direct tracks, fallback durl always available.
        val both = PiliPlayUrl.parse(dashFull, 64)!!
        val bothSelection = PiliPlaybackPlanner.select(both, streamUrl = null, headers = headers)!!
        val bothPlan = PiliMedia3Planner.plan(bothSelection.spec)
        assertEquals(PiliSourceKind.DASH_DIRECT_TRACKS, bothPlan.kind)
        assertFalse(bothPlan.usesDashMediaSource)
        assertEquals("https://upos/v.m4s", bothPlan.primaryUrl)
        assertEquals("https://upos/a.m4s", bothPlan.secondaryUrl)
        assertEquals("https://upos/durl.m4s", bothSelection.fallbackUrl)

        // durl-only fixture: progressive plan, never DASH.
        val durlSelection = PiliPlaybackPlanner.select(durlOnly, streamUrl = null, headers = headers)!!
        assertEquals(PiliSourceKind.PROGRESSIVE_HTTP, PiliMedia3Planner.plan(durlSelection.spec).kind)
        assertFalse(PiliMedia3Planner.plan(durlSelection.spec).usesDashMediaSource)
        assertEquals("https://upos/only.mp4", PiliMedia3Planner.plan(durlSelection.spec).primaryUrl)

        // No playurl info but separately fetched durl/streamUrl: still playable fallback.
        val streamOnly = PiliPlaybackPlanner.select(null, streamUrl = "https://upos/stream.mp4", headers = headers)!!
        assertEquals(PiliSourceKind.PROGRESSIVE_HTTP, PiliMedia3Planner.plan(streamOnly.spec).kind)
        assertNull(streamOnly.fallbackUrl)

        // A real .mpd manifest is the only case that maps to DashMediaSource.
        val mpdSpec = PiliMedia3Planner.dashSpec(
            videoUrl = "https://upos/manifest.mpd",
            audioUrl = null,
            headers = headers,
        )
        val mpdPlan = PiliMedia3Planner.plan(mpdSpec)
        assertEquals(PiliSourceKind.DASH_MANIFEST, mpdPlan.kind)
        assertTrue(mpdPlan.usesDashMediaSource)
    }

    @Test
    fun liveStreamSourceClassificationHandlesHlsFlvAndPlainProgressive() {
        val headers = PiliPlayUrl.headers()
        val hls = PiliMedia3Planner.classifyHttpStream("https://live.example/a.m3u8?token=1", headers)
        assertTrue(hls is PiliMediaSourceSpec.Hls)

        val flv = PiliMedia3Planner.plan(
            PiliMedia3Planner.classifyHttpStream("https://live.example/a.flv?x=1", headers),
        )
        assertEquals(PiliSourceKind.PROGRESSIVE_HTTP, flv.kind)
        assertEquals("video/x-flv", flv.mimeType)

        val mp4 = PiliMedia3Planner.plan(
            PiliMedia3Planner.classifyHttpStream("https://upos/plain.mp4", headers),
        )
        assertEquals(PiliSourceKind.PROGRESSIVE_HTTP, mp4.kind)
        assertNull(mp4.mimeType)

        val mpd = PiliMedia3Planner.plan(
            PiliMedia3Planner.classifyHttpStream("https://upos/real.mpd", headers),
        )
        assertTrue(mpd.usesDashMediaSource)
    }

    @Test
    fun dataSaverPreferenceLowersRequestedQualityAndPicksLowestBandwidthTracks() {
        assertEquals(80, PiliPlayUrl.effectiveQuality(80, dataSaver = false))
        assertEquals(64, PiliPlayUrl.effectiveQuality(64, dataSaver = false))
        assertEquals(32, PiliPlayUrl.effectiveQuality(80, dataSaver = true))
        assertEquals(32, PiliPlayUrl.effectiveQuality(64, dataSaver = true))
        assertEquals(16, PiliPlayUrl.effectiveQuality(16, dataSaver = true))

        val low = PiliDashTrack(id = 32, baseUrl = "https://upos/v_low.m4s", backupUrls = emptyList(), bandwidth = 300_000, codecId = 7, codecs = "avc")
        val high = PiliDashTrack(id = 80, baseUrl = "https://upos/v_high.m4s", backupUrls = emptyList(), bandwidth = 3_000_000, codecId = 7, codecs = "avc")
        val durlLow = PiliDurlTrack(order = 1, url = "https://upos/low.mp4", backupUrls = emptyList())
        val info = PiliPlayUrlInfo(
            quality = 80,
            acceptQuality = emptyList(),
            dashVideo = listOf(high, low),
            dashAudio = emptyList(),
            durl = listOf(durlLow),
            headers = PiliPlayUrl.headers(),
        )
        val normal = PiliPlayUrl.select(info, preferDash = true, dataSaver = false) as PiliPlayDecision.Dash
        assertEquals("https://upos/v_high.m4s", normal.videoUrl)
        val saver = PiliPlayUrl.select(info, preferDash = true, dataSaver = true) as PiliPlayDecision.Dash
        assertEquals("https://upos/v_low.m4s", saver.videoUrl)
    }
}
