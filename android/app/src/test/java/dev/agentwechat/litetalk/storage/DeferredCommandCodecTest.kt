package dev.agentwechat.litetalk.storage

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredCommandCodecTest {

    @Test
    fun encodesStoredCommandsIntoRustReprojectInputArray() {
        val commands = listOf(
            JSONObject().put("kind", 5).put("payload", JSONArray().put(1).put(2).put(3)),
            JSONObject().put("kind", 4096).put("payload", JSONArray().put(255)),
        )
        val bytes = DeferredCommandCodec.encodeForReprojection(commands)
        assertTrue(bytes != null)
        val parsed = JSONArray(String(bytes!!, Charsets.UTF_8))
        assertEquals(2, parsed.length())
        assertEquals(5, parsed.getJSONObject(0).getInt("kind"))
        assertArrayEquals(intArrayOf(1, 2, 3), intArrayOf(
            parsed.getJSONObject(0).getJSONArray("payload").getInt(0),
            parsed.getJSONObject(0).getJSONArray("payload").getInt(1),
            parsed.getJSONObject(0).getJSONArray("payload").getInt(2),
        ))
        assertEquals(4096, parsed.getJSONObject(1).getInt("kind"))
    }

    @Test
    fun skipsMalformedCommandsAndReturnsNullWhenNothingEncodable() {
        assertNull(DeferredCommandCodec.encodeForReprojection(emptyList()))
        assertNull(
            DeferredCommandCodec.encodeForReprojection(
                listOf(
                    JSONObject().put("payload", JSONArray().put(1)), // missing kind
                    JSONObject().put("kind", 5), // missing payload
                ),
            ),
        )
        val mixed = listOf(
            JSONObject().put("kind", 5),
            JSONObject().put("kind", 7).put("payload", JSONArray().put(9)),
        )
        val bytes = DeferredCommandCodec.encodeForReprojection(mixed)
        assertTrue(bytes != null)
        val parsed = JSONArray(String(bytes!!, Charsets.UTF_8))
        assertEquals(1, parsed.length())
        assertEquals(7, parsed.getJSONObject(0).getInt("kind"))
    }
}
