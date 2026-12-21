package dev.agentwechat.litetalk.services

import org.json.JSONArray
import org.json.JSONObject

/** org.json 小工具：缺键 / JSON null / 类型不符一律当缺省，避免抛出宿主异常。 */
internal object ServicesJson {
    fun stringOrNull(o: JSONObject?, key: String): String? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        return (o.opt(key) as? String)?.takeIf { it.isNotEmpty() }
    }

    fun boolOrNull(o: JSONObject?, key: String): Boolean? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        return o.opt(key) as? Boolean
    }

    fun intOrNull(o: JSONObject?, key: String): Int? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        return (o.opt(key) as? Number)?.toInt()
    }

    fun arrayObjects(array: JSONArray?): List<JSONObject> {
        if (array == null) return emptyList()
        val out = ArrayList<JSONObject>(array.length())
        for (i in 0 until array.length()) {
            val value = array.opt(i)
            if (value is JSONObject) out += value
        }
        return out
    }

    fun stringArray(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = array.opt(i)
            if (value is String && value.isNotBlank()) out += value
        }
        return out
    }
}

/** 本机偏好的纯 JSON 编解码（不碰 Android API，方便宿主单测）。 */
internal object ServicesCodec {
    fun invoiceTitleToJson(item: InvoiceTitle): JSONObject = JSONObject()
        .put("id", item.id)
        .put("titleType", item.titleType)
        .put("title", item.title)
        .put("taxNumber", item.taxNumber)
        .put("companyAddress", item.companyAddress)
        .put("telephone", item.telephone)
        .put("bankName", item.bankName)
        .put("bankAccount", item.bankAccount)
        .put("email", item.email)

    fun invoiceTitleFromJson(o: JSONObject): InvoiceTitle = InvoiceTitle(
        id = o.optLong("id", 0L),
        titleType = ServicesJson.stringOrNull(o, "titleType") ?: "0",
        title = o.optString("title", ""),
        taxNumber = o.optString("taxNumber", ""),
        companyAddress = o.optString("companyAddress", ""),
        telephone = o.optString("telephone", ""),
        bankName = o.optString("bankName", ""),
        bankAccount = o.optString("bankAccount", ""),
        email = o.optString("email", ""),
    )

    fun invoiceTitlesToJson(items: List<InvoiceTitle>): String {
        val array = JSONArray()
        items.forEach { array.put(invoiceTitleToJson(it)) }
        return array.toString()
    }

    fun invoiceTitlesFromJson(raw: String?): List<InvoiceTitle> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return ServicesJson.arrayObjects(array).map(::invoiceTitleFromJson)
    }

    fun encodeStringList(values: List<String>): String {
        val array = JSONArray()
        values.forEach { array.put(it) }
        return array.toString()
    }

    fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return ServicesJson.stringArray(array).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    fun knownSendersToJson(items: List<KnownServiceSender>): String {
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().put("username", item.username).put("displayName", item.displayName))
        }
        return array.toString()
    }

    fun knownSendersFromJson(raw: String?): List<KnownServiceSender> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return ServicesJson.arrayObjects(array).mapNotNull { o ->
            val username = ServicesJson.stringOrNull(o, "username")?.trim().orEmpty()
            if (username.isEmpty()) return@mapNotNull null
            val displayName = ServicesJson.stringOrNull(o, "displayName")?.trim().orEmpty()
            KnownServiceSender(username, displayName.ifEmpty { username })
        }
    }
}
