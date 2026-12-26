package dev.agentwechat.litetalk.piliplus

import org.json.JSONObject
import org.junit.Assert.assertEquals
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
}