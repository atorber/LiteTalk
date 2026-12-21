package dev.agentwechat.litetalk.migration

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/** Mirrors Rust `MigrationQrSummary` (wechat-ext-compat ecosystem_ext.rs:9060). */
internal data class MigrationQrSummary(
    val rawUri: String,
    val protocolKind: String,
    val hostHint: String? = null,
    val portHint: Int? = null,
    val sessionId: String? = null,
    val isValidMigrationQr: Boolean = false,
)

/** Mirrors Rust `MigrationConnectInfo` (chat_migration.rs:66), serde camelCase. */
internal data class MigrationConnectInfo(
    val ticketId: String,
    val sessionId: String,
    val sourceDeviceName: String = "",
    val sourceAccount: String = "",
    val ownAccount: String = "",
    val accountMatches: Boolean = true,
    val wifiName: String = "",
    val estimatedBytes: Long = 0L,
    val endpoints: List<String> = emptyList(),
    val scene: Int = 0,
    val protocolKind: String = "",
)

/** Mirrors Rust `MigrationMediaImport`. */
internal data class MigrationMediaImport(
    val threadId: String,
    val serverOrLocalId: String,
    val mediaType: Int,
    val filePath: String,
)

/** Mirrors the JSON returned by `ChatMigrationState::poll_and_drain` (chat_migration.rs:413-431). */
internal data class MigrationProgress(
    val active: Boolean = false,
    val phase: String = "",
    val phaseLabel: String = "",
    val receivedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val totalSessions: Int = 0,
    val completedSessions: Int = 0,
    val currentSessionName: String = "",
    val importedMessages: Int = 0,
    val importedMediaFiles: Int = 0,
    val speedBytesPerSec: Long = 0L,
    val errorMessage: String? = null,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val messages: List<JSONObject> = emptyList(),
    val sessionTitles: Map<String, String> = emptyMap(),
    val mediaImports: List<MigrationMediaImport> = emptyList(),
) {
    /** No message batch and no media batch in this poll: the drain queue is empty. */
    val drainedAll: Boolean get() = messages.isEmpty() && mediaImports.isEmpty()

    val progressFraction: Float
        get() = if (totalBytes <= 0L) 0f
        else (receivedBytes.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0).toFloat()
}

/** Mirrors the iOS `IncomingMobileMigrationEvent` (DemoStore.swift:2368). */
internal data class IncomingMobileMigrationEvent(
    val op: Long,
    val phoneIp: String? = null,
    val contactName: String? = null,
    val scene: Int = 0,
    val serverId: String? = null,
    val createTime: Long = 0L,
) {
    val id: String
        get() = listOf(
            op.toString(),
            serverId ?: "",
            phoneIp ?: "",
            contactName ?: "",
            createTime.toString(),
        ).joinToString("-")

    companion object {
        fun fromJson(obj: JSONObject): IncomingMobileMigrationEvent = IncomingMobileMigrationEvent(
            op = obj.optLong("op"),
            phoneIp = obj.optNullableString("phoneIp"),
            contactName = obj.optNullableString("contactName"),
            scene = obj.optInt("scene", 0),
            serverId = obj.optNullableString("serverId"),
            createTime = obj.optLong("createTime"),
        )
    }
}

/** Reading helper shared by the migration parsers. */
internal fun JSONObject.optNullableString(name: String): String? =
    if (has(name) && !isNull(name)) optString(name) else null

internal fun JSONArray.toJsonObjectList(): List<JSONObject> {
    val out = ArrayList<JSONObject>(length())
    for (i in 0 until length()) {
        optJSONObject(i)?.let { out.add(it) }
    }
    return out
}

/**
 * Local equivalent of Rust `inspect_migration_qr` (wechat-ext-compat ecosystem_ext.rs:9071).
 * Used as an instant preview before the host answers `migration_inspect_qr`, and as the
 * offline fallback the iOS bridge uses when no session is available.
 */
internal object MigrationQrInspector {
    private val migrationPrefixes = listOf("weixin://dl/chatmigrate", "wxchatmigrate://")

    fun inspect(raw: String): MigrationQrSummary {
        val trimmed = raw.trim()
        val isMigration = migrationPrefixes.any { trimmed.startsWith(it) } ||
            trimmed.contains("chatmigration")
        val pairs = queryPairs(trimmed)
        val hostHint = pairs.firstOrNull { it.first == "ip" || it.first == "host" }?.second
        val portHint = pairs.firstOrNull { it.first == "port" }?.second
            ?.toIntOrNull()
            ?.takeIf { it in 0..65535 }
        val sessionId = pairs.firstOrNull { it.first in setOf("id", "session", "ticket") }?.second
        return MigrationQrSummary(
            rawUri = trimmed,
            protocolKind = if (isMigration) "WeChat LAN Migration" else "Unknown",
            hostHint = hostHint,
            portHint = portHint,
            sessionId = sessionId,
            isValidMigrationQr = isMigration,
        )
    }

    private fun queryPairs(uri: String): List<Pair<String, String>> {
        val start = uri.indexOf('?')
        if (start < 0) return emptyList()
        val query = uri.substring(start + 1).substringBefore('#')
        if (query.isEmpty()) return emptyList()
        return query.split('&').mapNotNull { part ->
            if (part.isEmpty()) return@mapNotNull null
            val index = part.indexOf('=')
            val rawKey = if (index < 0) part else part.substring(0, index)
            val rawValue = if (index < 0) "" else part.substring(index + 1)
            decode(rawKey) to decode(rawValue)
        }
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: Exception) {
        value
    }
}

/**
 * Staging directory naming mirrored from iOS ChatMigrationPanel:
 * phone import -> `<root>/litetalk-migration-<ticketId>`,
 * mobile accept -> `<root>/litetalk-migration-pc-<epochSeconds>`.
 */
internal object MigrationStaging {
    fun phoneImportDir(stagingRoot: String, ticketId: String): String =
        join(stagingRoot, "litetalk-migration-" + ticketId)

    fun mobileReceiveDir(stagingRoot: String, epochSeconds: Long): String =
        join(stagingRoot, "litetalk-migration-pc-" + epochSeconds)

    private fun join(root: String, name: String): String =
        root.trimEnd('/') + "/" + name
}
