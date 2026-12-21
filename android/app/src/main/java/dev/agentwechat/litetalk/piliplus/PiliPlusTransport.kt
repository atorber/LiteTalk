package dev.agentwechat.litetalk.piliplus

/**
 * 网络传输抽象：纯逻辑层通过该接口发起请求，宿主端用 `HttpURLConnection` 实现，
 * 单测里用内存假实现替换。
 *
 * 响应体保留原始字节：JSON 接口按 UTF-8 解码，弹幕接口需要原始 deflate 字节。
 */

/** 一次 HTTP 请求。 */
internal data class PiliHttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
)

/** 一次 HTTP 响应。`headerFields` 用于扫码登录提取 `Set-Cookie`。 */
internal data class PiliHttpResponse(
    val statusCode: Int,
    val bodyBytes: ByteArray,
    val headerFields: Map<String, List<String>>,
) {
    /** 按主体按 UTF-8 解码出的文本。 */
    val bodyText: String get() = String(bodyBytes, Charsets.UTF_8)
}

/** 可注入的传输接口。 */
internal interface PiliTransport {
    /** 执行请求；网络异常统一抛 [PiliApiException]（kind=Network）。 */
    suspend fun execute(request: PiliHttpRequest): PiliHttpResponse
}

/** 凭据持久化接口，宿主端用 `SharedPreferences` 实现。 */
internal interface PiliCredentialStore {
    fun load(): PiliCredentials
    fun save(credentials: PiliCredentials)
    fun clear()
}
