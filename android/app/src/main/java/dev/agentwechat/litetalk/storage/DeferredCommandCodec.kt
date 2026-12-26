package dev.agentwechat.litetalk.storage

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin codec for the stored deferred-command table ↔ Rust
 * `xm_reproject_deferred` input format (`[{"kind":<i32>,"payload":[<u8>...]}]`).
 */
internal object DeferredCommandCodec {
    const val MAX_INPUT_BYTES = 3 * 1024 * 1024

    fun encodeForReprojection(commands: List<JSONObject>): ByteArray? {
        if (commands.isEmpty()) return null
        val array = JSONArray()
        for (command in commands) {
            if (!command.has("kind")) continue
            val payload = command.optJSONArray("payload") ?: continue
            array.put(
                JSONObject()
                    .put("kind", command.optInt("kind", 0))
                    .put("payload", payload),
            )
        }
        if (array.length() == 0) return null
        val bytes = array.toString().toByteArray(Charsets.UTF_8)
        return bytes.takeIf { it.size in 1..MAX_INPUT_BYTES }
    }
}
