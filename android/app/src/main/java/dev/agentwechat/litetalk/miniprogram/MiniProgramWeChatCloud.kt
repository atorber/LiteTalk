package dev.agentwechat.litetalk.miniprogram

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * Android WeChat Cloud Development (`wx.cloud.*`) adapter over the authenticated
 * Rust `miniprogram_bridge` -> `operateWXData` (`qbase_commapi` / `tcbapi_*`) transport.
 * Supports `init`, `callFunction` (with status polling), `database.*` CRUD/count,
 * `getTempFileURL`, and `deleteFile`.
 */
internal class MiniProgramWeChatCloud(
    private val appId: String,
    private val sessionId: String,
    private val invokeOperateWxData: suspend (JSONObject) -> JSONObject,
) {
    private val sdkSessionId = System.currentTimeMillis().toString()
    @Volatile
    private var envCache: String = ""

    suspend fun handleMethod(method: String, params: JSONObject): JSONObject {
        val topEnv = params.optString("env").trim()
        return runCatching {
            when (method) {
                "cloud.init", "cloudInit" -> opInit(params, topEnv)
                "cloud.callFunction", "callFunction" -> opCallFunction(params, topEnv)
                "cloud.database.get", "cloudDbGet" -> opDbQuery(params, topEnv)
                "cloud.database.add", "cloudDbAdd" -> opDbAdd(params, topEnv)
                "cloud.database.set", "cloudDbSet" -> opDbSet(params, topEnv)
                "cloud.database.update", "cloudDbUpdate" -> opDbUpdate(params, topEnv)
                "cloud.database.remove", "cloudDbRemove" -> opDbRemove(params, topEnv)
                "cloud.database.count", "cloudDbCount" -> opDbCount(params, topEnv)
                "watch", "cloud.database.watch", "cloudDbWatch", "database.watch", "collection.watch" ->
                    MiniProgramUnsupportedCapabilities.buildErrorPayload(
                        method = method,
                        capability = MiniProgramUnsupportedCapability.CLOUD_DB_WATCH,
                    )
                "cloud.getTempFileURL", "cloudGetTempFileURL" -> opGetTempFileUrl(params, topEnv)
                "cloud.deleteFile", "cloudDeleteFile" -> opDeleteFile(params, topEnv)
                else -> JSONObject().put("error", "$method:fail unsupported cloud operation")
            }
        }.getOrElse { err ->
            JSONObject().put("error", "$method:fail ${err.message ?: "cloud error"}")
        }
    }

    private suspend fun opInit(params: JSONObject, topEnv: String): JSONObject {
        val requested = normalizeEnv(topEnv)
        if (requested.isNotEmpty()) envCache = requested
        val req = JSONObject().apply {
            put("trace_user", params.optBoolean("traceUser", true))
            if (requested.isNotEmpty()) put("env", requested)
        }
        val resp = qbaseCall("tcbapi_init", req, requested)
        val resolved = normalizeEnv(resp.optString("env"))
        if (resolved.isNotEmpty()) envCache = resolved
        return JSONObject()
            .put("env", envCache)
            .put("errMsg", "cloud.init:ok")
    }

    private suspend fun opCallFunction(params: JSONObject, topEnv: String): JSONObject {
        val name = params.optString("name").trim()
        if (name.isEmpty()) throw IllegalArgumentException("missing function name")
        val env = resolveEnv(topEnv)
        val dataObj = params.opt("data")
        val dataJson = when (dataObj) {
            is JSONObject -> dataObj.toString()
            is String -> dataObj.ifBlank { "{}" }
            null -> "{}"
            else -> JSONObject().put("value", dataObj).toString()
        }
        val callId = "${System.currentTimeMillis()}-${Random.nextDouble()}"
        val initReq = JSONObject().apply {
            put("function_name", name)
            put("data", dataJson)
            put("action", 1)
            put("scene", 1)
            put("call_id", callId)
            put("cloudid_list", JSONArray())
        }
        var resp = qbaseCall("tcbapi_slowcallfunction_v2", initReq, env)
        var attempts = 0
        while (resp.optInt("status", -1) == 0 && attempts < 24) {
            attempts++
            delay(500)
            val pollReq = JSONObject().apply {
                put("function_name", name)
                put("action", 2)
                put("scene", 2)
                put("call_id", callId)
                put("cloudid_list", JSONArray())
            }
            resp = qbaseCall("tcbapi_slowcallfunction_v2", pollReq, env)
        }
        val status = resp.optInt("status", -1)
        if (status == 0) throw IllegalStateException("云函数调用超时")
        if (status != 1) throw IllegalStateException("云函数执行失败 (status=$status)")

        val rawResult = resp.optString("response_data")
        val parsedResult: Any = runCatching {
            when {
                rawResult.trimStart().startsWith("{") -> JSONObject(rawResult)
                rawResult.trimStart().startsWith("[") -> JSONArray(rawResult)
                else -> rawResult
            }
        }.getOrDefault(rawResult)

        return JSONObject()
            .put("result", parsedResult)
            .put("requestID", resp.optString("request_id"))
            .put("errMsg", "cloud.callFunction:ok")
    }

    private suspend fun opDbQuery(params: JSONObject, topEnv: String): JSONObject {
        val collection = params.optString("collectionName").ifBlank { params.optString("collection") }
        if (collection.isBlank()) throw IllegalArgumentException("missing collection")
        val req = JSONObject().apply {
            put("collectionName", collection)
            put("query", params.optJSONObject("query") ?: JSONObject())
            if (params.has("limit")) put("limit", params.optInt("limit", 20))
            if (params.has("offset")) put("offset", params.optInt("offset", 0))
            params.optJSONArray("orderBy")?.let { put("order", it) }
            params.optJSONObject("field")?.let { put("projection", it) }
        }
        val resp = qbaseCall("tcbapi_db_querydocument", req, resolveEnv(topEnv))
        val docs = resp.optJSONObject("data")?.optJSONArray("list")
            ?: resp.optJSONArray("data")
            ?: JSONArray()
        return JSONObject()
            .put("data", docs)
            .put("errMsg", "collection.get:ok")
    }

    private suspend fun opDbAdd(params: JSONObject, topEnv: String): JSONObject {
        val collection = params.optString("collectionName").ifBlank { params.optString("collection") }
        val data = params.optJSONObject("data") ?: JSONObject()
        val req = JSONObject()
            .put("collectionName", collection)
            .put("data", data)
        val resp = qbaseCall("tcbapi_db_adddocument", req, resolveEnv(topEnv))
        return JSONObject()
            .put("_id", resp.optString("_id").ifBlank { resp.optJSONObject("data")?.optString("_id").orEmpty() })
            .put("errMsg", "collection.add:ok")
    }

    private suspend fun opDbSet(params: JSONObject, topEnv: String): JSONObject {
        val collection = params.optString("collectionName").ifBlank { params.optString("collection") }
        val req = JSONObject()
            .put("collectionName", collection)
            .put("query", params.optJSONObject("query") ?: JSONObject())
            .put("data", params.optJSONObject("data") ?: JSONObject())
        val resp = qbaseCall("tcbapi_db_setdocument", req, resolveEnv(topEnv))
        return JSONObject()
            .put("stats", resp.optJSONObject("stats") ?: JSONObject())
            .put("errMsg", "document.set:ok")
    }

    private suspend fun opDbUpdate(params: JSONObject, topEnv: String): JSONObject {
        val collection = params.optString("collectionName").ifBlank { params.optString("collection") }
        val req = JSONObject()
            .put("collectionName", collection)
            .put("query", params.optJSONObject("query") ?: JSONObject())
            .put("data", params.optJSONObject("data") ?: JSONObject())
            .put("multi", params.optBoolean("multi", false))
        val resp = qbaseCall("tcbapi_db_updatedocument", req, resolveEnv(topEnv))
        return JSONObject()
            .put("stats", resp.optJSONObject("stats") ?: JSONObject())
            .put("errMsg", "collection.update:ok")
    }

    private suspend fun opDbRemove(params: JSONObject, topEnv: String): JSONObject {
        val collection = params.optString("collectionName").ifBlank { params.optString("collection") }
        val req = JSONObject()
            .put("collectionName", collection)
            .put("query", params.optJSONObject("query") ?: JSONObject())
            .put("multi", params.optBoolean("multi", false))
        val resp = qbaseCall("tcbapi_db_deletedocument", req, resolveEnv(topEnv))
        return JSONObject()
            .put("stats", resp.optJSONObject("stats") ?: JSONObject())
            .put("errMsg", "collection.remove:ok")
    }

    private suspend fun opDbCount(params: JSONObject, topEnv: String): JSONObject {
        val collection = params.optString("collectionName").ifBlank { params.optString("collection") }
        val req = JSONObject()
            .put("collectionName", collection)
            .put("query", params.optJSONObject("query") ?: JSONObject())
        val resp = qbaseCall("tcbapi_db_countdocument", req, resolveEnv(topEnv))
        return JSONObject()
            .put("total", resp.optInt("total", 0))
            .put("errMsg", "collection.count:ok")
    }

    private suspend fun opGetTempFileUrl(params: JSONObject, topEnv: String): JSONObject {
        val rawList = params.optJSONArray("fileList") ?: JSONArray()
        val reqList = JSONArray()
        for (i in 0 until rawList.length()) {
            val item = rawList.opt(i)
            when (item) {
                is String -> reqList.put(JSONObject().put("fileid", item).put("max_age", 7200))
                is JSONObject -> reqList.put(
                    JSONObject()
                        .put("fileid", item.optString("fileID").ifBlank { item.optString("fileid") })
                        .put("max_age", item.optInt("maxAge", 7200)),
                )
            }
        }
        val resp = qbaseCall("tcbapi_gettempfileurl", JSONObject().put("file_list", reqList), resolveEnv(topEnv))
        val outList = resp.optJSONArray("download_list") ?: resp.optJSONArray("file_list") ?: JSONArray()
        return JSONObject()
            .put("fileList", outList)
            .put("errMsg", "cloud.getTempFileURL:ok")
    }

    private suspend fun opDeleteFile(params: JSONObject, topEnv: String): JSONObject {
        val rawList = params.optJSONArray("fileList") ?: JSONArray()
        val resp = qbaseCall("tcbapi_deletefile", JSONObject().put("fileid_list", rawList), resolveEnv(topEnv))
        val outList = resp.optJSONArray("delete_list") ?: resp.optJSONArray("file_list") ?: JSONArray()
        return JSONObject()
            .put("fileList", outList)
            .put("errMsg", "cloud.deleteFile:ok")
    }

    private suspend fun qbaseCall(apiName: String, req: JSONObject, env: String): JSONObject {
        val qbaseOptions = JSONObject().apply {
            val norm = normalizeEnv(env)
            if (norm.isNotEmpty()) put("env", norm)
            if (appId.isNotBlank()) put("appid", appId)
        }
        val qbaseData = JSONObject().apply {
            put("qbase_api_name", apiName)
            put("qbase_req", req.toString())
            put("qbase_options", qbaseOptions)
            put(
                "qbase_meta",
                JSONObject()
                    .put("sdk_version", "wx-miniprogram-sdk/3.17.5 (platform/android)")
                    .put("session_id", sdkSessionId),
            )
            put("cli_req_id", "${System.currentTimeMillis()}_${Random.nextDouble()}")
        }
        val envelope = JSONObject().apply {
            put("api_name", "qbase_commapi")
            put("data", qbaseData)
            put("operate_directly", false)
            put("env", 1)
        }
        val reply = invokeOperateWxData(
            JSONObject().apply {
                put("action", "miniprogram_bridge")
                put("session_id", sessionId)
                put("method", "operateWXData")
                put("params", JSONObject().put("data", envelope))
            },
        )
        if (reply.has("error") && reply.optString("error").isNotBlank()) {
            throw IllegalStateException(reply.optString("error"))
        }
        val outer = reply.optJSONObject("result") ?: reply
        val errCode = outer.optInt("errCode", 0)
        if (errCode != 0) {
            throw IllegalStateException(outer.optString("errMsg", "operateWXData errCode=$errCode"))
        }
        val layer1 = when (val raw = outer.opt("data")) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrNull() ?: outer
            else -> outer
        }
        val innerData = layer1.opt("data")
        return when (innerData) {
            is JSONObject -> innerData
            is String -> runCatching { JSONObject(innerData) }.getOrNull() ?: layer1
            else -> layer1
        }
    }

    private fun resolveEnv(requested: String): String {
        val norm = normalizeEnv(requested)
        return norm.ifEmpty { envCache }
    }

    private fun normalizeEnv(raw: String): String =
        raw.trim().takeIf { it.isNotEmpty() && !it.equals("DYNAMIC_CURRENT_ENV", ignoreCase = true) }.orEmpty()
}
