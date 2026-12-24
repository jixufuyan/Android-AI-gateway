package dev.aigw.core.provider.dumate

import dev.aigw.core.util.HttpSupport
import java.io.InputStream
import java.net.HttpURLConnection

/** 一次普通 JSON 请求的结果；网络层失败也归一成 status=0。 */
internal class DumateJsonResult(val status: Int, val body: String) {
    val isOk: Boolean get() = status in 200..299
}

/** 一次流式请求的连接。非 2xx 时 [stream] 为 null，错误体在 [errorBody]。 */
internal class DumateStreamResult(
    val status: Int,
    val errorBody: String,
    val stream: InputStream?,
    val realModel: String,
    private val connection: HttpURLConnection?,
) {
    val isOk: Boolean get() = status in 200..299 && stream != null

    fun close() {
        runCatching { stream?.close() }
        runCatching { connection?.disconnect() }
    }
}

/**
 * 端点集合。
 *
 * 抽成数据类而不是直接读常量，是为了让测试能指向本地假上游——「换个 URL 就能
 * 端到端跑一遍」，比给每个方法加 if 分支可靠得多。
 */
data class DumateEndpoints(
    val webBase: String = DumateConstants.WEB_BASE,
    /**
     * 兜底域。自定义 [webBase]（单测指到本地假上游）时默认与主域相同 =
     * 不外联兜底，保证测试不会意外打真上游；生产默认值仍是旧域。
     */
    val webBaseAlt: String =
        if (webBase == DumateConstants.WEB_BASE) DumateConstants.WEB_BASE_ALT else webBase,
    /**
     * BCE 控制台域（客户端那一半签到打它）。自定义 [webBase] 时默认与主域相同，
     * 理由同上：单测不能外联真上游。
     */
    val consoleBase: String =
        if (webBase == DumateConstants.WEB_BASE) DumateConstants.CONSOLE_BASE else webBase,
    val gatewayBase: String = "https://${DumateConstants.GATEWAY_HOST}${DumateConstants.GATEWAY_PREFIX}",
)

/**
 * 搭子的 HTTP 底座。
 *
 * 两条链路的请求头差别很大（网页业务接口要 Cookie + Referer，网关要 Bearer），
 * 所以这里只统一「建连 + 限长读取」这两件与协议无关的事，请求头由调用方逐个注入。
 */
internal class DumateHttp(private val endpoints: DumateEndpoints = DumateEndpoints()) {

    /** 网页业务接口：带 cookie 的同源浏览器请求。Referer/Origin 必须与目标域一致。 */
    private fun webHeaders(cookie: String, json: Boolean, base: String): Map<String, String> = buildMap {
        put("Cookie", cookie)
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "zh-CN,zh;q=0.9")
        // 缺这个头会被上游当成非浏览器来源
        put(DumateConstants.CLIENT_TYPE_HEADER, DumateConstants.CLIENT_TYPE_WEB)
        // 跨域会被当成 CSRF 直接拒：Referer/Origin 跟着实际打的域走
        put("Referer", "$base/app")
        put("Origin", base)
        put("User-Agent", DumateConstants.USER_AGENT)
        if (json) put("Content-Type", "application/json")
    }

    /**
     * 控制台（PC 端）业务接口头：和官方桌面客户端 `bceConsoleRequest` 一致。
     *
     * 2026-12-20 起签到活动改成「双端领」：服务端按 `X-Dumate-Client-Type` 区分端，
     * 客户端那一端（desktop）还要带 `dumate-version` 过活动版本闸门（缺了回 410105
     * 「您当前版本无法参加此活动，请更新成最新版本」），POST 另需 `csrftoken` +
     * `X-Requested-With` 过 CSRF。控制台域没有 csrf 时一律回「登录凭证已过期」。
     */
    private fun consoleHeaders(
        cookie: String,
        json: Boolean,
        csrf: String,
        deviceId: String,
    ): Map<String, String> = buildMap {
        val base = endpoints.consoleBase
        // 2026-12-22 起上游对 cookie 头的拼法敏感：含 : | ; = 空白的值要用双引号包住
        put("Cookie", DumateCookiePick.formatHeader(cookie))
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "zh-CN,zh;q=0.9")
        put(DumateConstants.CLIENT_TYPE_HEADER, DumateConstants.CLIENT_TYPE_DESKTOP)
        put(DumateConstants.VERSION_HEADER, DumateConstants.CLIENT_VERSION)
        put(DumateConstants.CHANNEL_HEADER, DumateConstants.CLIENT_CHANNEL)
        if (deviceId.isNotEmpty()) put(DumateConstants.DEVICE_ID_HEADER, deviceId)
        put("Referer", "$base/")
        put("Origin", base)
        put("User-Agent", DumateConstants.DESKTOP_USER_AGENT)
        if (csrf.isNotEmpty()) put(DumateConstants.CSRF_HEADER, csrf)
        if (json) {
            put("Content-Type", "application/json")
            put(DumateConstants.XRW_HEADER, "XMLHttpRequest")
        }
    }

    /**
     * 签到写接口（`POST loginBonus`）的**桌面活动形状头**。
     *
     * 2026-12-22 真机 A/B（dumate2api issue #30）定案：网页形状（`client-type: web` +
     * Chrome UA）打 `dumate.baidu.com` 的 `POST loginBonus` 一律 410105
     * 「您当前版本无法参加此活动」；**换整套桌面形状头**（本函数：desktop 版头里的
     * client-type / dumate-version / 桌面 UA / X-Requested-With / csrftoken /
     * X-Dumate-Device-Id）后同一请求成功（+500 分）。**单加任一项都不够，必须成套**。
     *
     * 只给签到写接口用：只读端点（loginBonusInfo / tasks / draw 状态）在 web 头下是 200，
     * 保持原样不改。
     */
    private fun desktopWriteHeaders(
        cookie: String,
        csrf: String,
        deviceId: String,
        base: String,
    ): Map<String, String> = buildMap {
        put("Cookie", DumateCookiePick.formatHeader(cookie))
        put("Accept", "application/json, text/plain, */*")
        put("Accept-Language", "zh-CN,zh;q=0.9")
        put(DumateConstants.CLIENT_TYPE_HEADER, DumateConstants.CLIENT_TYPE_DESKTOP)
        put(DumateConstants.VERSION_HEADER, DumateConstants.CLIENT_VERSION)
        put(DumateConstants.CHANNEL_HEADER, DumateConstants.CLIENT_CHANNEL)
        if (deviceId.isNotEmpty()) put(DumateConstants.DEVICE_ID_HEADER, deviceId)
        put("Referer", "$base/app")
        put("Origin", base)
        put("User-Agent", DumateConstants.DESKTOP_USER_AGENT)
        if (csrf.isNotEmpty()) put(DumateConstants.CSRF_HEADER, csrf)
        put("Content-Type", "application/json")
        put(DumateConstants.XRW_HEADER, "XMLHttpRequest")
    }

    /**
     * 用桌面活动形状头打**网页域**的签到写接口（`POST loginBonus`）。
     *
     * 双域兜底照旧（`shouldFallback` 同口径：网络失败 / 403 / 404 / 200 空体 → 换旧域补一发），
     * 只有「请求根本没被业务处理」才补，不会把一次真签到打成两次。
     */
    fun webActivityJson(
        path: String,
        cookie: String,
        csrf: String,
        deviceId: String,
        body: String,
        readTimeoutMs: Int = DumateConstants.WEB_READ_TIMEOUT_MS,
    ): DumateJsonResult {
        val primary = webActivityOn(endpoints.webBase, path, cookie, csrf, deviceId, body, readTimeoutMs)
        val status = primary.second
        val r = primary.first
        val worth = status == 0 || status == 403 || status == 404 || (r.isOk && r.body.isBlank())
        if (!worth || endpoints.webBaseAlt.isEmpty() || endpoints.webBaseAlt == endpoints.webBase) return r
        return webActivityOn(endpoints.webBaseAlt, path, cookie, csrf, deviceId, body, readTimeoutMs).first
    }

    private fun webActivityOn(
        base: String,
        path: String,
        cookie: String,
        csrf: String,
        deviceId: String,
        body: String,
        readTimeoutMs: Int,
    ): Pair<DumateJsonResult, Int> {
        val conn = try {
            HttpSupport.open(
                url = base + path,
                method = "POST",
                headers = desktopWriteHeaders(cookie, csrf, deviceId, base),
                body = body,
                connectTimeoutMs = DumateConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = readTimeoutMs,
            )
        } catch (e: Exception) {
            return DumateJsonResult(0, e.message.orEmpty()) to 0
        }
        return try {
            val st = conn.responseCode
            DumateJsonResult(st, HttpSupport.readBody(conn)) to st
        } catch (e: Exception) {
            DumateJsonResult(0, e.message.orEmpty()) to 0
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 打控制台（PC 端）业务接口。不做换域兜底：控制台只有这一个域，
     * 且这条链路只在签到（双端领取）里用。
     */
    fun consoleJson(
        path: String,
        method: String,
        cookie: String,
        csrf: String,
        deviceId: String,
        body: String? = null,
        readTimeoutMs: Int = DumateConstants.WEB_READ_TIMEOUT_MS,
    ): DumateJsonResult {
        val conn = try {
            HttpSupport.open(
                url = endpoints.consoleBase + path,
                method = method,
                headers = consoleHeaders(cookie, json = body != null, csrf = csrf, deviceId = deviceId),
                body = body,
                connectTimeoutMs = DumateConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = readTimeoutMs,
            )
        } catch (e: Exception) {
            return DumateJsonResult(0, e.message.orEmpty())
        }
        return try {
            DumateJsonResult(conn.responseCode, HttpSupport.readBody(conn))
        } catch (e: Exception) {
            DumateJsonResult(0, e.message.orEmpty())
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** 云端模型网关：Bearer token。 */
    private fun gatewayHeaders(token: String, stream: Boolean): Map<String, String> = buildMap {
        put("Authorization", "Bearer $token")
        put("Content-Type", "application/json")
        put("Accept", if (stream) "text/event-stream" else "application/json")
        put(DumateConstants.CLIENT_TYPE_HEADER, DumateConstants.CLIENT_TYPE_WEB)
        put(DumateConstants.ACCOUNT_ID_HEADER, DumateConstants.ACCOUNT_ID_GLOBAL)
    }

    /**
     * 打一个网页业务接口。
     *
     * **双域自动兜底**：先打新域 [DumateConstants.WEB_BASE]（官方现状），
     * 遇到「网络失败 / 403（旧域 BFE 拦截的形态）/ 404 / 200 空体
     * （旧域 quota_overview 被拆掉的形态）」再换旧域 [DumateConstants.WEB_BASE_ALT]
     * 补一次。POST 也只在这些「请求根本没被业务处理」的形态下才重试，
     * 不会把一次真签到打成两次。
     */
    fun webJson(
        path: String,
        method: String,
        cookie: String,
        body: String? = null,
        readTimeoutMs: Int = DumateConstants.WEB_READ_TIMEOUT_MS,
    ): DumateJsonResult = webJsonWithStatus(path, method, cookie, body, readTimeoutMs).first

    /**
     * 带 HTTP 状态的版本：排错时要把「上游回了什么」原样打出来，
     * 只拿到 body 分不清「接口 404」和「接口返回了空对象」。
     */
    fun webJsonWithStatus(
        path: String,
        method: String,
        cookie: String,
        body: String? = null,
        readTimeoutMs: Int = DumateConstants.WEB_READ_TIMEOUT_MS,
    ): Pair<DumateJsonResult, Int> {
        val primary = webJsonOn(endpoints.webBase, path, method, cookie, body, readTimeoutMs)
        if (!shouldFallback(primary)) return primary
        if (endpoints.webBaseAlt.isEmpty() || endpoints.webBaseAlt == endpoints.webBase) return primary
        // 旧域兜底（只在「请求没被业务处理」时补一发）；两边都没被处理就以兜底那边收口
        return webJsonOn(endpoints.webBaseAlt, path, method, cookie, body, readTimeoutMs)
    }

    /** 是否值得换域重试：网络失败、403、404、或「200 但响应体为空」（旧域路由被拆的形态）。 */
    private fun shouldFallback(res: Pair<DumateJsonResult, Int>): Boolean {
        val (r, status) = res
        return status == 0 || status == 403 || status == 404 || (r.isOk && r.body.isBlank())
    }

    /** 单域打一个网页业务接口。网络异常归一成 status=0，不抛给上层。 */
    private fun webJsonOn(
        base: String,
        path: String,
        method: String,
        cookie: String,
        body: String?,
        readTimeoutMs: Int,
    ): Pair<DumateJsonResult, Int> {
        val conn = try {
            HttpSupport.open(
                url = base + path,
                method = method,
                headers = webHeaders(cookie, json = body != null, base = base),
                body = body,
                connectTimeoutMs = DumateConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = readTimeoutMs,
            )
        } catch (e: Exception) {
            return DumateJsonResult(0, e.message.orEmpty()) to 0
        }
        return try {
            val status = conn.responseCode
            DumateJsonResult(status, HttpSupport.readBody(conn)) to status
        } catch (e: Exception) {
            DumateJsonResult(0, e.message.orEmpty()) to 0
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 打开一次对话请求。
     *
     * 响应头一到就返回，流的读取交给调用方——这是「首字尽早出站」的前提：
     * 先把整条流读进内存再返回，流式就退化成非流式了。
     */
    fun openChat(token: String, body: String, stream: Boolean): DumateStreamResult {
        val conn = try {
            HttpSupport.open(
                url = endpoints.gatewayBase + DumateConstants.PATH_CHAT_COMPLETIONS,
                method = "POST",
                headers = gatewayHeaders(token, stream),
                body = body,
                connectTimeoutMs = DumateConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = DumateConstants.CHAT_READ_TIMEOUT_MS,
            )
        } catch (e: Exception) {
            return DumateStreamResult(0, e.message.orEmpty(), null, "", null)
        }
        val status = try {
            conn.responseCode
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            return DumateStreamResult(0, e.message.orEmpty(), null, "", null)
        }
        // 真实后端模型：别名（model-text / glm-5）落到哪个模型只有上游知道，
        // 响应头一到就取走——流结束时连接可能已经读不到头了
        val realModel = runCatching {
            conn.getHeaderField(DumateConstants.REAL_MODEL_HEADER).orEmpty()
        }.getOrDefault("")

        if (status !in 200..299) {
            val errorBody = runCatching { HttpSupport.readBody(conn) }.getOrDefault("")
            runCatching { conn.disconnect() }
            return DumateStreamResult(status, errorBody, null, realModel, null)
        }
        val input = try {
            conn.inputStream
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            return DumateStreamResult(status, e.message.orEmpty(), null, realModel, null)
        }
        return DumateStreamResult(status, "", input, realModel, conn)
    }
}
