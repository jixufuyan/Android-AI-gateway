package dev.aigw.core.provider.bohr

import dev.aigw.core.util.HttpSupport
import java.io.InputStream
import java.net.HttpURLConnection

/** 一次普通 JSON 请求的结果；网络层失败也归一成 status=0。 */
internal class BohrJsonResult(val status: Int, val body: String) {
    val isOk: Boolean get() = status in 200..299
}

/** 一次流式请求的连接。非 2xx 时 [stream] 为 null，错误体在 [errorBody]。 */
internal class BohrStreamResult(
    val status: Int,
    val errorBody: String,
    val stream: InputStream?,
    private val connection: HttpURLConnection?,
) {
    val isOk: Boolean get() = status in 200..299 && stream != null

    fun close() {
        runCatching { stream?.close() }
        runCatching { connection?.disconnect() }
    }
}

/**
 * 端点集合（测试可指向本地假上游，生产走官方域名）。
 */
data class BohrEndpoints(
    val gatewayBase: String = BohrConstants.GATEWAY_BASE,
    val portalBase: String = BohrConstants.PORTAL_BASE,
    val platformBase: String = BohrConstants.PLATFORM_BASE,
    val clubBase: String = BohrConstants.CLUB_BASE,
    val sbCloudBase: String = BohrConstants.SB_CLOUD,
    val websiteBase: String = BohrConstants.WEBSITE,
)

/**
 * 玻尔的 HTTP 底座。
 *
 * 四种鉴权头各走各的（这家的坑就在「头对了才通」）：
 * - 网关：`Authorization: Bearer <cpa_ Key>`
 * - 门户：`x-bohrium-token: <brmToken>`（**不是** Bearer）
 * - 平台：`Authorization: Bearer <brmToken>` + `x-bohrium-platform: web`
 * - 社区：`Cookie: brmToken=<brmToken>` + `x-plaza-daily-task-gateway: production`
 */
internal class BohrHttp(private val endpoints: BohrEndpoints = BohrEndpoints()) {

    private fun baseHeaders(json: Boolean): MutableMap<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Accept"] = "application/json"
        h["User-Agent"] = BohrConstants.UA
        if (json) h["Content-Type"] = "application/json"
        return h
    }

    private fun request(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        readTimeoutMs: Int,
    ): BohrJsonResult {
        val conn = try {
            HttpSupport.open(
                url = url,
                method = method,
                headers = headers,
                body = body,
                connectTimeoutMs = BohrConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = readTimeoutMs,
            )
        } catch (e: Exception) {
            return BohrJsonResult(0, e.message.orEmpty())
        }
        return try {
            BohrJsonResult(conn.responseCode, HttpSupport.readBody(conn))
        } catch (e: Exception) {
            BohrJsonResult(0, e.message.orEmpty())
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** 网关请求（模型网关 Key：Bearer cpa_...）。 */
    fun gateway(
        path: String,
        key: String,
        method: String = "GET",
        body: String? = null,
        readTimeoutMs: Int = BohrConstants.WEB_TIMEOUT_MS,
    ): BohrJsonResult {
        val h = baseHeaders(body != null)
        if (key.isNotEmpty()) h["Authorization"] = "Bearer $key"
        return request(endpoints.gatewayBase + path, method, h, body, readTimeoutMs)
    }

    /**
     * 抓一次 HTTP 响应（返回状态码与 body）。流式/非流式都走它，调用方自己解析。
     *
     * [headers] 直接进 HttpSupport.open —— 注意 HttpSupport 是逐字节透传的，
     * 所以头名大小写按调用方给的来（Sigma 头用的小写 `x-scix-execution` 等，
     * 大小写不敏感的服务端无所谓，但 `traceparent` 这类 W3C 头要保持原样）。
     */
    fun raw(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        readTimeoutMs: Int,
    ): BohrJsonResult = request(url, method, headers, body, readTimeoutMs)

    /** Sigma 请求：模型目录（GET）。 */
    fun sigmaModels(brmToken: String, accountId: String): BohrJsonResult {
        val h = BohrSigma.headers(brmToken, accountId, emptyList(), false)
        return request(BohrSigma.url("models"), "GET", h, null, BohrConstants.WEB_TIMEOUT_MS)
    }

    /** Sigma 请求：对话（POST，body 原样透传给上游）。 */
    fun sigmaChat(
        brmToken: String,
        accountId: String,
        body: String,
        stream: Boolean,
    ): BohrStreamResult {
        val messages = parseMessages(body)
        val h = BohrSigma.headers(brmToken, accountId, messages, stream)
        val conn = try {
            HttpSupport.open(
                url = BohrSigma.url("chat/completions"),
                method = "POST",
                headers = h,
                body = body,
                connectTimeoutMs = BohrConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = BohrConstants.CHAT_READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            return BohrStreamResult(0, e.message.orEmpty(), null, null)
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            return BohrStreamResult(0, e.message.orEmpty(), null, null)
        }
        if (status !in 200..299) {
            val err = runCatching { HttpSupport.readBody(conn) }.getOrDefault("")
            runCatching { conn.disconnect() }
            return BohrStreamResult(status, err, null, null)
        }
        val streamIn = runCatching { conn.inputStream }.getOrNull()
        if (streamIn == null) {
            runCatching { conn.disconnect() }
            return BohrStreamResult(502, "上游没有返回响应体", null, null)
        }
        return BohrStreamResult(status, "", streamIn, conn)
    }

    /** 门户请求（x-bohrium-token: brmToken）。 */
    fun portal(
        path: String,
        brmToken: String,
        method: String = "GET",
        body: String? = null,
        readTimeoutMs: Int = BohrConstants.WEB_TIMEOUT_MS,
    ): BohrJsonResult {
        val h = baseHeaders(body != null)
        if (brmToken.isNotEmpty()) h["x-bohrium-token"] = brmToken
        return request(endpoints.portalBase + path, method, h, body, readTimeoutMs)
    }

    /** 平台请求（Bearer brmToken + x-bohrium-platform: web）。 */
    fun platform(
        path: String,
        brmToken: String,
        method: String = "GET",
        body: String? = null,
        readTimeoutMs: Int = BohrConstants.WEB_TIMEOUT_MS,
    ): BohrJsonResult {
        val h = baseHeaders(body != null)
        h["x-bohrium-platform"] = "web"
        if (brmToken.isNotEmpty()) h["Authorization"] = "Bearer $brmToken"
        return request(endpoints.platformBase + path, method, h, body, readTimeoutMs)
    }

    /** 社区请求（Cookie: brmToken=... + x-plaza-daily-task-gateway）。 */
    fun club(
        path: String,
        brmToken: String,
        method: String = "GET",
        body: String? = null,
        readTimeoutMs: Int = BohrConstants.WEB_TIMEOUT_MS,
    ): BohrJsonResult {
        val h = baseHeaders(body != null)
        h["Origin"] = endpoints.clubBase
        h["Referer"] = endpoints.clubBase + "/"
        h["x-plaza-daily-task-gateway"] = "production"
        h["Cookie"] = BohrConstants.TOKEN_COOKIE + "=" + brmToken
        return request(endpoints.clubBase + path, method, h, body, readTimeoutMs)
    }

    /** sb-cloud 请求（Bearer brmToken，Origin/Referer 是 www.bohrium.com）。 */
    fun sbCloud(
        path: String,
        brmToken: String,
        method: String = "POST",
        body: String? = null,
        readTimeoutMs: Int = BohrConstants.WEB_TIMEOUT_MS,
    ): BohrJsonResult {
        val h = baseHeaders(body != null)
        h["Origin"] = endpoints.websiteBase
        h["Referer"] = endpoints.websiteBase + "/"
        if (brmToken.isNotEmpty()) h["Authorization"] = "Bearer $brmToken"
        return request(endpoints.sbCloudBase + path, method, h, body, readTimeoutMs)
    }

    /** 玻尔站点请求（Bearer brmToken）。 */
    fun www(
        path: String,
        brmToken: String,
        method: String = "GET",
        body: String? = null,
        readTimeoutMs: Int = BohrConstants.WEB_TIMEOUT_MS,
    ): BohrJsonResult {
        val h = baseHeaders(body != null)
        h["Origin"] = endpoints.websiteBase
        h["Referer"] = endpoints.websiteBase + "/"
        if (brmToken.isNotEmpty()) h["Authorization"] = "Bearer $brmToken"
        return request(endpoints.websiteBase + path, method, h, body, readTimeoutMs)
    }

    /** 对话（OpenAI 兼容流式）。 */
    fun openChat(key: String, body: String, stream: Boolean): BohrStreamResult {
        val h = LinkedHashMap<String, String>()
        h["Authorization"] = "Bearer $key"
        h["Content-Type"] = "application/json"
        h["Accept"] = if (stream) "text/event-stream" else "application/json"
        val conn = try {
            HttpSupport.open(
                url = endpoints.gatewayBase + "/chat/completions",
                method = "POST",
                headers = h,
                body = body,
                connectTimeoutMs = BohrConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = BohrConstants.CHAT_READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            return BohrStreamResult(0, e.message.orEmpty(), null, null)
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            return BohrStreamResult(0, e.message.orEmpty(), null, null)
        }
        if (status !in 200..299) {
            val err = runCatching { HttpSupport.readBody(conn) }.getOrDefault("")
            runCatching { conn.disconnect() }
            return BohrStreamResult(status, err, null, null)
        }
        val streamIn = runCatching { conn.inputStream }.getOrNull()
        if (streamIn == null) {
            runCatching { conn.disconnect() }
            return BohrStreamResult(502, "上游没有返回响应体", null, null)
        }
        return BohrStreamResult(status, "", streamIn, conn)
    }
}
