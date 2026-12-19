package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.chat.MessageContentProjection
import dev.agentwechat.litetalk.chat.projectMessageContent
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises production projection using the actual Rust sync row field names. No network or inbox. */
@RunWith(AndroidJUnit4::class)
class MessageContentTest {
    private fun project(payload: String = "{}", body: String = "hello"): MessageContentProjection =
        projectMessageContent(ChatRow("one", body, false, 1, payload = payload))

    @Test fun recallAndSystemNoticeHideStaleAttachments() {
        val stale = """{"attachedFile":{"name":"secret.pdf"},"embeddedQuote":{"text":"secret"}}"""
        val recalled = project(stale, "消息已撤回")
        assertTrue(recalled.notice)
        assertEquals("消息已撤回", recalled.body)
        assertTrue(recalled.details.isEmpty())
        assertNull(recalled.quote)
        val notice = project("""{"systemNoticeType":10000,"attachedLink":{"title":"stale"}}""", "群名称已修改")
        assertTrue(notice.notice)
        assertEquals("系统通知", notice.title)
        assertEquals("群名称已修改", notice.body)
    }

    @Test fun quoteHasExcerptAndMissingOriginalIsExplicit() {
        val quote = project("""{"quoteServerID":"10","embeddedQuote":{"kind":"text","text":"原始内容","truncated":true}}""", "回复")
        assertEquals("回复", quote.body)
        assertTrue(quote.quote!!.contains("原始内容"))
        assertTrue(quote.quote!!.contains("截断"))
        assertTrue(project("""{"quoteServerID":"10"}""").quote!!.contains("原文未随本条消息提供"))
        assertTrue(project("""{"embeddedQuote":{"kind":"image","image":{"protectedPacket":"secret"}}}""").quote!!.contains("图片"))
    }

    @Test fun linkMetadataUsesSafeInertDestinationAndNeverPackets() {
        val card = project("""{"attachedLink":{"kind":"music","title":"Song","summary":"Live","source":"Music","url":"https://example.org/song","thumbnailURL":"https://secret/cover","music":{"singer":"Singer","album":"Album","rawXML":"private XML","dataURL":"https://secret/audio"},"channelsPacket":"opaque"}}""")
        assertEquals("音乐分享", card.title)
        assertEquals("Song", card.body)
        assertTrue(card.details.contains("Singer"))
        assertTrue(card.details.contains("https://example.org/song"))
        val displayed = card.toString()
        assertFalse(displayed.contains("opaque"))
        assertFalse(displayed.contains("private XML"))
        assertFalse(displayed.contains("https://secret"))
        val blocked = project("""{"attachedLink":{"kind":"link","url":"javascript:alert(1)","title":"Article"}}""")
        assertFalse(blocked.toString().contains("javascript"))
    }

    @Test fun staticCardsAndMiniProgramExposeActualContent() {
        val contact = project("""{"attachedContact":{"username":"wxid_abc","nickname":"Alice","alias":"alice","certInfo":"Company"}}""")
        assertEquals("Alice", contact.body)
        assertTrue(contact.details.contains("账号：wxid_abc"))
        val pin = project("""{"attachedLocation":{"latitude":35.1,"longitude":118.2,"name":"Park","address":"Road 1","coordinateSystem":"unknown"}}""")
        assertEquals("Park", pin.body)
        assertTrue(pin.details.any { it.contains("35.100000") && it.contains("坐标系未确认") })
        assertTrue(project("""{"attachedLocation":{"latitude":91,"longitude":181}}""").details.contains("坐标不可用"))
        val mini = project("""{"applicationMessage":{"subtype":33,"placeholder":false},"forwardRich":{"kind":33,"fields":{"title":"Order lunch","des":"Menu"},"identity":{"appid":"app123","pagepath":"pages/menu"}}}""")
        assertEquals("小程序", mini.title)
        assertEquals("Order lunch", mini.body)
        assertTrue(mini.details.contains("页面：pages/menu"))
        assertTrue(mini.details.contains("应用 ID：app123"))
    }

    @Test fun forwardedTranscriptAndGroupNoteAreReadable() {
        val forwarded = project("""{"attachedForward":{"title":"Chat","summary":"Two messages","transcript":"Alice: Hello\nBob: Hi","truncated":true,"hasMedia":true,"protectedPacket":"secret","shareRecord":"private XML"}}""")
        assertEquals("合并转发", forwarded.title)
        assertTrue(forwarded.details.contains("Alice: Hello\nBob: Hi"))
        assertTrue(forwarded.details.contains("内容已截断"))
        assertFalse(forwarded.toString().contains("secret"))
        assertFalse(forwarded.toString().contains("private XML"))
        val note = project("""{"attachedGroupNote":{"title":"Dinner","format":"Name","entries":[{"text":"Alice"},{"text":"Bob"}],"complete":false}}""")
        assertEquals("Dinner", note.body)
        assertTrue(note.details.containsAll(listOf("1. Alice", "2. Bob", "接龙内容尚不完整")))
    }

    @Test fun allMediaRemainHonestMetadataWithoutDownloadActions() {
        val fixtures = listOf(
            "attachedImage" to """{"variants":["thumbnail","original"],"protectedPacket":"secret"}""",
            "attachedVideo" to """{"seconds":9,"copies":[{"kind":"original","byteCount":2048}]}""",
            "attachedVoice" to """{"durationMS":2500,"protectedPacket":"secret"}""",
            "attachedSticker" to """{"digest":"secret"}""",
            "attachedFile" to """{"name":"report.pdf","byteCount":4096,"protectedPacket":"secret"}""",
        )
        for ((field, value) in fixtures) {
            val card = project(JSONObject().put(field, JSONObject(value)).toString())
            assertTrue(field, card.details.any { it.contains("未下载") && it.contains("宿主媒体") })
            assertFalse(field, card.toString().contains("secret"))
        }
        assertTrue(project("""{"attachedVoice":{"durationMS":2500}}""").body!!.contains("2.5"))
        assertTrue(project("""{"attachedFile":{"name":"report.pdf","byteCount":4096}}""").details.contains("4.0 KB"))
        assertTrue(project("""{"attachedFile":{"name":"report.pdf","uploading":true}}""").details.any { it.contains("正在上传") })
    }

    @Test fun unsupportedAndMalformedPayloadKeepSafeFallback() {
        assertEquals("hello", project("not json").body)
        val unsupported = project("""{"applicationMessage":{"subtype":40,"placeholder":true,"expansionPacket":"secret"}}""")
        assertEquals("暂不支持的消息", unsupported.title)
        assertTrue(unsupported.details.any { it.contains("展开接入") })
        assertFalse(unsupported.toString().contains("secret"))
        assertEquals("[消息内容为空]", project(body = " ").body)
    }
}
