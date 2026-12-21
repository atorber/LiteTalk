package dev.agentwechat.litetalk.mentions

import org.json.JSONArray
import org.json.JSONObject

/**
 * Adds the two Rust SendText mention fields to an existing send_text request.
 *
 * Rust (session_ffi.rs Request::SendText) declares exactly
 *   mentions: Vec<String>   (serde default)
 *   mention_everyone: bool  (serde default)
 * and Request is #[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)],
 * so these spellings are the only valid wire names.
 */
internal object MentionRequests {
    fun withMentions(request: JSONObject, mentions: List<String>, everyone: Boolean): JSONObject {
        val copy = JSONObject(request.toString())
        val array = JSONArray()
        mentions.forEach { array.put(it) }
        copy.put("mentions", array)
        copy.put("mention_everyone", everyone)
        return copy
    }

    /** Convenience for wiring an already validated send plan. */
    fun withPlan(request: JSONObject, plan: MentionSendPlan): JSONObject {
        require(plan.ok) { "MentionSendPlan must be successful" }
        return withMentions(request, plan.mentions, plan.everyone)
    }
}

