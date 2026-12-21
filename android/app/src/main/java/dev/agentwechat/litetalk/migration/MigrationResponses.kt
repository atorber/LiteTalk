package dev.agentwechat.litetalk.migration

import org.json.JSONObject

/** Small result wrapper matching the profile package convention (Ok / Error). */
internal sealed class MigrationResult<out T> {
    data class Ok<T>(val value: T) : MigrationResult<T>()
    data class Error(val message: String) : MigrationResult<Nothing>()
}

/**
 * Parses the session_ffi replies for the migration mobile features.
 *
 * Reply shape: {"kind":"mobileFeature","mobileFeature":{...}}; errors are
 * {"kind":"error","error":"<short code>"}. Handler reply bodies are documented
 * in session_ffi.rs:3074-3134 / 4128-4282.
 */
internal object MigrationResponses {
    private fun payload(reply: JSONObject): MigrationResult<JSONObject> =
        when (reply.optString("kind")) {
            "mobileFeature" -> reply.optJSONObject("mobileFeature")?.let { MigrationResult.Ok(it) }
                ?: MigrationResult.Error("malformed_reply")
            "error" -> {
                val message = reply.optNullableString("error")?.takeIf { it.isNotBlank() }
                MigrationResult.Error(message ?: "malformed_reply")
            }
            else -> MigrationResult.Error("unexpected_kind")
        }

    private inline fun <T> transform(
        reply: JSONObject,
        block: (JSONObject) -> MigrationResult<T>,
    ): MigrationResult<T> = when (val p = payload(reply)) {
        is MigrationResult.Ok -> block(p.value)
        is MigrationResult.Error -> p
    }

    fun inspectQr(reply: JSONObject): MigrationResult<MigrationQrSummary> =
        transform<MigrationQrSummary>(reply) { body ->
            val obj = body.optJSONObject("migrationQr")
                ?: return@transform MigrationResult.Error("malformed_reply")
            MigrationResult.Ok(parseQrSummary(obj))
        }

    fun resolveQr(reply: JSONObject): MigrationResult<MigrationConnectInfo> =
        connectInfo(reply)

    fun acceptMobile(reply: JSONObject): MigrationResult<MigrationConnectInfo> =
        connectInfo(reply)

    private fun connectInfo(reply: JSONObject): MigrationResult<MigrationConnectInfo> =
        transform<MigrationConnectInfo>(reply) { body ->
            val obj = body.optJSONObject("migrationConnectInfo")
                ?: return@transform MigrationResult.Error("malformed_reply")
            MigrationResult.Ok(parseConnectInfo(obj))
        }

    fun start(reply: JSONObject): MigrationResult<Unit> =
        transform<Unit>(reply) { body ->
            if (body.optBoolean("ok", false)) MigrationResult.Ok(Unit)
            else MigrationResult.Error("malformed_reply")
        }

    fun poll(reply: JSONObject): MigrationResult<MigrationProgress> =
        transform<MigrationProgress>(reply) { body ->
            val obj = body.optJSONObject("migrationProgress")
                ?: return@transform MigrationResult.Error("malformed_reply")
            MigrationResult.Ok(parseProgress(obj))
        }

    fun cancel(reply: JSONObject): MigrationResult<Unit> =
        transform<Unit>(reply) { MigrationResult.Ok(Unit) }

    fun notifyStop(reply: JSONObject): MigrationResult<Unit> =
        transform<Unit>(reply) { MigrationResult.Ok(Unit) }

    fun parseQrSummary(obj: JSONObject): MigrationQrSummary = MigrationQrSummary(
        rawUri = obj.optString("rawUri"),
        protocolKind = obj.optString("protocolKind"),
        hostHint = obj.optNullableString("hostHint"),
        portHint = if (obj.has("portHint") && !obj.isNull("portHint")) obj.optInt("portHint") else null,
        sessionId = obj.optNullableString("sessionId"),
        isValidMigrationQr = obj.optBoolean("isValidMigrationQr", false),
    )

    fun parseConnectInfo(obj: JSONObject): MigrationConnectInfo {
        val endpoints = obj.optJSONArray("endpoints")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                if (arr.isNull(i)) null else arr.optString(i)
            }
        } ?: emptyList()
        return MigrationConnectInfo(
            ticketId = obj.optString("ticketId"),
            sessionId = obj.optString("sessionId"),
            sourceDeviceName = obj.optString("sourceDeviceName"),
            sourceAccount = obj.optString("sourceAccount"),
            ownAccount = obj.optString("ownAccount"),
            accountMatches = obj.optBoolean("accountMatches", false),
            wifiName = obj.optString("wifiName"),
            estimatedBytes = obj.optLong("estimatedBytes", 0L),
            endpoints = endpoints,
            scene = obj.optInt("scene", 0),
            protocolKind = obj.optString("protocolKind"),
        )
    }

    fun parseMediaImport(obj: JSONObject): MigrationMediaImport = MigrationMediaImport(
        threadId = obj.optString("threadId"),
        serverOrLocalId = obj.optString("serverOrLocalId"),
        mediaType = obj.optInt("mediaType", 0),
        filePath = obj.optString("filePath"),
    )

    fun parseProgress(obj: JSONObject): MigrationProgress {
        val messages = obj.optJSONArray("messages")?.toJsonObjectList() ?: emptyList()
        val sessionTitles = LinkedHashMap<String, String>()
        obj.optJSONObject("sessionTitles")?.let { titles ->
            val keys = titles.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                sessionTitles[key] = titles.optString(key)
            }
        }
        val mediaImports = obj.optJSONArray("mediaImports")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { parseMediaImport(it) } }
        } ?: emptyList()
        return MigrationProgress(
            active = obj.optBoolean("active", false),
            phase = obj.optString("phase"),
            phaseLabel = obj.optString("phaseLabel"),
            receivedBytes = obj.optLong("receivedBytes", 0L),
            totalBytes = obj.optLong("totalBytes", 0L),
            totalSessions = obj.optInt("totalSessions", 0),
            completedSessions = obj.optInt("completedSessions", 0),
            currentSessionName = obj.optString("currentSessionName"),
            importedMessages = obj.optInt("importedMessages", 0),
            importedMediaFiles = obj.optInt("importedMediaFiles", 0),
            speedBytesPerSec = obj.optLong("speedBytesPerSec", 0L),
            errorMessage = obj.optNullableString("errorMessage"),
            finished = obj.optBoolean("finished", false),
            cancelled = obj.optBoolean("cancelled", false),
            messages = messages,
            sessionTitles = sessionTitles,
            mediaImports = mediaImports,
        )
    }
}
