package dev.aigw.core.provider.dumate

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/**
 * 本地假上游：模拟搭子的两个端点（cookie→token、OpenAI 兼容网关）以及双端签到。
 *
 * 为什么用真实 HTTP 而不是 mock 掉 HTTP 层：这条链路的坑几乎全在协议细节上
 * （HTTP 200 + 业务码、SSE 首块、真实模型响应头、信封层级、双端请求头），
 * 把它们替换成假对象就等于把要验证的东西删掉了。起一个真 socket 才能测到真实行为。
 *
 * 签到按真实上游建模：`hasIssued` **按端**记（web / desktop 各一份），
 * `totalPoints` 共享；web 端 POST 领 200 分，desktop 端领 300 分。
 * 这个假上游同时也是 console 域（自定义 webBase 时 consoleBase 与它相同）。
 */
/** 多实例共享的总积分盒（真实上游 totalPoints 是账户共享的）。 */
internal class SharedPoints(initial: String = "1000.00") {
    @Volatile var value: String = initial
}

internal class FakeDumateUpstream(
    /** 两个端共享的总积分（真实上游 `totalPoints` 是账户共享的）。 */
    val shared: SharedPoints = SharedPoints(),
    /**
     * 这个假上游扮演哪个端：`web` / `console` / `both`。
     *
     * 2026-12-22 起签到写接口**两端都用桌面形状头**（client-type=desktop），
     * 不能再靠头区分端了；单测里改成「两个实例各扮演一端」。
     */
    private val role: String = "both",
) {

    /** token 接口的行为。 */
    @Volatile var tokenStatus: Int = 200
    @Volatile var tokenBody: String =
        """{"code":0,"result":{"token":"tk-ok","expired_at":"2099-01-01T00:00:00Z"}}"""

    /** 对话接口的行为。 */
    @Volatile var chatStatus: Int = 200
    @Volatile var chatBody: String = ""
    @Volatile var chatContentType: String = "text/event-stream"
    @Volatile var chatRealModel: String = "deepseek-v4.1-flash-low-latency"

    /** 账号信息接口的行为。 */
    @Volatile var userInfoStatus: Int = 200
    @Volatile var userInfoBody: String =
        """{"code":0,"result":{"uid":"u-123","nickname":"测试号","bceAccountId":"acc-123"}}"""

    /** 积分接口。 */
    @Volatile var quotaStatus: Int = 200
    @Volatile var quotaBody: String =
        """{"code":0,"result":{"totalPoints":1000,"usedPoints":250,"isSubscribed":true}}"""

    // ------------------------------------------------------------------ 双端签到

    /** 签到状态（loginBonusInfo）的覆写：非空就原样回，不按状态机走。 */
    @Volatile var infoStatus: Int = 200
    @Volatile var infoBodyOverride: String = ""

    /** web 端 POST 的覆写（status != 200 或 body 非空时生效）。 */
    @Volatile var bonusStatus: Int = 200
    @Volatile var bonusBody: String = ""

    /** desktop 端 POST 的覆写（status != 200 或 body 非空时生效）。 */
    @Volatile var desktopBonusStatus: Int = 200
    @Volatile var desktopBonusBody: String = ""

    /** 两端今天是否已领（按端记，与真实上游一致）。 */
    @Volatile var hasIssuedWeb: Boolean = false
    @Volatile var hasIssuedDesktop: Boolean = false

    /** 账户共享的总积分（带两位小数的字符串，与真实上游一致）。 */
    var totalPoints: String
        get() = shared.value
        set(value) {
            shared.value = value
        }

    /** 本实例的 base URL（两个实例拼一套 `DumateEndpoints` 时用）。 */
    val url: String
        get() {
            val port = server?.address?.port ?: error("上游未启动")
            return "http://127.0.0.1:$port"
        }

    /** 和另一个实例（扮演 console 端）拼一套端点。 */
    fun endpointsWith(other: FakeDumateUpstream): DumateEndpoints = DumateEndpoints(
        webBase = url,
        webBaseAlt = url,
        consoleBase = other.url,
        gatewayBase = "$url/gateway/apis/v1",
    )

    /** 记录最近一次请求的头，供断言「双端头有没有带对」。 */
    @Volatile var lastChatHeaders: Map<String, String> = emptyMap()
    @Volatile var lastBonusHeaders: Map<String, String> = emptyMap()
    @Volatile var lastDesktopBonusHeaders: Map<String, String> = emptyMap()
    @Volatile var lastWebInfoHeaders: Map<String, String> = emptyMap()
    @Volatile var lastDesktopInfoHeaders: Map<String, String> = emptyMap()
    @Volatile var lastBonusBody: String = ""
    @Volatile var lastDesktopBonusBody: String = ""

    /** web / desktop 两端 POST 各被调用了几次。 */
    @Volatile var webBonusCalls: Int = 0
    @Volatile var desktopBonusCalls: Int = 0

    /** 只让第一次对话失败（验证 401 强刷重试）。 */
    @Volatile var chatFailFirst: Boolean = false
    @Volatile var lastChatBody: String = ""
    @Volatile var chatCallCount: Int = 0
    @Volatile var lastTokenCookie: String = ""

    private var server: HttpServer? = null

    val endpoints: DumateEndpoints
        get() {
            val port = server?.address?.port ?: error("上游未启动")
            return DumateEndpoints(
                webBase = "http://127.0.0.1:$port",
                gatewayBase = "http://127.0.0.1:$port/gateway/apis/v1",
            )
        }

    fun start(): FakeDumateUpstream {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/api/dumate/app/token/get") { ex ->
            lastTokenCookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            respond(ex, tokenStatus, tokenBody, "application/json")
        }
        s.createContext("/api/dumate/user/info") { ex ->
            respond(ex, userInfoStatus, userInfoBody, "application/json")
        }
        s.createContext("/api/dumate/points/quota_overview") { ex ->
            respond(ex, quotaStatus, quotaBody, "application/json")
        }
        s.createContext("/api/dumate/points/loginBonusInfo") { ex ->
            val headers = headerMap(ex)
            val desktop = isDesktop(ex)
            if (desktop) lastDesktopInfoHeaders = headers else lastWebInfoHeaders = headers
            if (infoBodyOverride.isNotEmpty()) {
                respond(ex, infoStatus, infoBodyOverride, "application/json")
                return@createContext
            }
            val issued = if (desktop) hasIssuedDesktop else hasIssuedWeb
            respond(
                ex,
                200,
                """{"code":0,"result":{"hasIssued":$issued,"totalPoints":"$totalPoints","totalTimes":1,"signInDays":[]}}""",
                "application/json",
            )
        }
        s.createContext("/api/dumate/points/loginBonus") { ex ->
            val headers = headerMap(ex)
            val desktop = isDesktop(ex)
            if (desktop) {
                lastDesktopBonusHeaders = headers
                lastDesktopBonusBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                desktopBonusCalls += 1
                if (desktopBonusStatus != 200 || desktopBonusBody.isNotEmpty()) {
                    respond(ex, desktopBonusStatus, desktopBonusBody, "application/json")
                    return@createContext
                }
                if (hasIssuedDesktop) {
                    respond(ex, 200, """{"code":410105,"success":false,"message":"您当前版本无法参加此活动，请更新成最新版本"}""", "application/json")
                    return@createContext
                }
                hasIssuedDesktop = true
                totalPoints = (totalPoints.toBigDecimal() + java.math.BigDecimal("300")).toPlainString()
                respond(ex, 200, """{"code":0,"result":true}""", "application/json")
                return@createContext
            }
            lastBonusHeaders = headers
            lastBonusBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            webBonusCalls += 1
            if (bonusStatus != 200 || bonusBody.isNotEmpty()) {
                respond(ex, bonusStatus, bonusBody, "application/json")
                return@createContext
            }
            if (hasIssuedWeb) {
                respond(ex, 200, """{"code":0,"result":true}""", "application/json")
                return@createContext
            }
            hasIssuedWeb = true
            totalPoints = (totalPoints.toBigDecimal() + java.math.BigDecimal("200")).toPlainString()
            respond(ex, 200, """{"code":0,"result":true}""", "application/json")
        }
        s.createContext("/gateway/apis/v1/chat/completions") { ex ->
            chatCallCount += 1
            lastChatHeaders = headerMap(ex)
            lastChatBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val failNow = chatFailFirst && chatCallCount == 1
            if (chatRealModel.isNotEmpty()) ex.responseHeaders.add(DumateConstants.REAL_MODEL_HEADER, chatRealModel)
            if (failNow) respond(ex, 401, """{"code":10001,"message":"登录态已失效"}""", "application/json")
            else respond(ex, chatStatus, chatBody, chatContentType)
        }
        s.start()
        server = s
        return this
    }

    fun stop() {
        runCatching { server?.stop(0) }
        server = null
    }

    private fun headerMap(ex: HttpExchange): Map<String, String> =
        ex.requestHeaders.entries.associate { (k, v) -> k.lowercase() to (v.firstOrNull().orEmpty()) }

    /** 是不是客户端（desktop）那一端：按实例角色，未指定角色时看 X-Dumate-Client-Type 头。 */
    private fun isDesktop(ex: HttpExchange): Boolean = when (role) {
        "web" -> false
        "console" -> true
        else -> ex.requestHeaders.getFirst(DumateConstants.CLIENT_TYPE_HEADER)
            ?.equals(DumateConstants.CLIENT_TYPE_DESKTOP, ignoreCase = true) == true
    }

    private fun respond(
        ex: HttpExchange,
        status: Int,
        body: String,
        contentType: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", contentType)
        ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        runCatching {
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
        }
        runCatching { ex.close() }
    }
}
