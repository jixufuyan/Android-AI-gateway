package dev.aigw.core.provider.raccoon

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.WebCheckinBridge
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 小浣熊每日签到（daily-claim 两步）回归。
 *
 * <p>真实故障：签到一直显示失败，日志里 `grant` 恒返回 `granted:false`。
 * 根因是打错了端点 —— `desktop/v1/login/points/grant` 是<b>桌面端登录奖励</b>，
 * 不是每日领取。官方 App 用的是两步 `daily-claim`。</p>
 *
 * <p>而 `daily-claim` 需要 `captcha_param`（阿里云 TRACELESS 指纹产物），
 * 纯 HTTP 算不出来 —— 所以这里的重点是验证「400 之后会去要 WebView 验证码，
 * 拿到后重试能成功」这条链路。</p>
 */
class RaccoonCheckinDailyClaimTest {

    private companion object {
        const val PREPARE_PATH = "/api/web/points/v2/daily-claim/prepare"
        const val CLAIM_PATH = "/api/web/points/v2/daily-claim"
        const val SETTING_INFO_PATH = "/api/web/office/v3/setting_info"
        const val BILLS_PATH = "/api/web/points/v1/bills"
    }

    private fun account() = ProviderAccount(
        providerId = RaccoonProvider.ID,
        uid = "u1",
        nickname = "测试",
        secret = """{"accessToken":"a.b.c","refreshToken":"r","expiresAt":0,"userId":"u1","nickname":"测试"}""",
    )

    private fun startServer(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { it.start() }

    private fun HttpServer.json(path: String, body: String, status: Int = 200) {
        createContext(path) { ex ->
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    // ------------------------------------------------------------------ 正常两步签到

    @Test
    fun `prepare 成功后直接 claim 成功时汇报到账积分`() {
        val server = startServer()
        val claimBodies = mutableListOf<String>()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1","points":300}}""")
        server.createContext(CLAIM_PATH) { ex ->
            claimBodies += ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val body = """{"code":0,"data":{"status":"claimed","granted_points":300}}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val result = RaccoonProvider(host = base).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, result.message)
            assertTrue(result.message.contains("300"), result.message)
            // 第一次不带 captcha_param 就已经成功，不该再要验证码
            assertEquals(1, claimBodies.size, "不应重复提交：$claimBodies")
            assertFalse(claimBodies[0].contains("captcha_param"), claimBodies[0])
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `claim 请求带官方 App 请求头（含 JS 无法携带的 X-Requested-With）`() {
        val server = startServer()
        val headers = AtomicReference<Map<String, List<String>>>(emptyMap())
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.createContext(CLAIM_PATH) { ex ->
            headers.set(ex.requestHeaders.entries.associate { it.key.lowercase() to it.value })
            val body = """{"code":0,"data":{"status":"claimed","granted_points":100}}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            RaccoonProvider(host = base).performAction(account(), ACTION_CHECKIN, JsonObject())
            val h = headers.get()
            assertEquals("app-android", h["x-client-platform"]?.firstOrNull(), h.toString())
            assertEquals("1.1.3", h["x-client-version"]?.firstOrNull(), h.toString())
            // 这个头不在 CORS 白名单里，只能由原生侧发
            assertEquals("com.xiaohuanxiong.office", h["x-requested-with"]?.firstOrNull(), h.toString())
            // 设备 ID 不发裸 uid：上游的设备指纹是 16 位 hex（抓包 5eb3fdd0e81d8db3 同形），
            // 由账号稳定派生，HTTP 签到与 WebView 验证码两处必须同值
            val deviceId = h["x-client-device-id"]?.firstOrNull()
            assertEquals(RaccoonProvider.stableDeviceId(account()), deviceId, "设备 ID 要与账号稳定绑定：$h")
            assertTrue(deviceId.orEmpty().matches(Regex("[0-9a-f]{16}")), "设备 ID 应为 16 位 hex：$deviceId")
        } finally {
            server.stop(0)
        }
    }

    // ------------------------------------------------------------------ 400 → 走 WebView

    @Test
    fun `claim 返回 400 时向 WebView 要 captcha_param 并重试成功`() {
        val server = startServer()
        val calls = AtomicInteger()
        val secondBody = AtomicReference("")
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.createContext(CLAIM_PATH) { ex ->
            val n = calls.incrementAndGet()
            val req = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            if (n == 1) {
                // 第一次：缺 captcha_param → 官方返回 400
                val body = """{"biz_code":"CAPTCHA_REQUIRED","code":400,"message":"captcha required"}"""
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(400, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } else {
                secondBody.set(req)
                val body = """{"code":0,"data":{"status":"claimed","granted_points":300}}"""
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            var askedRoot = ""
            var askedToken = ""
            val hooks = ProviderHooks(
                webCheckin = WebCheckinBridge { _, root, token, _ ->
                    askedRoot = root
                    askedToken = token
                    "PARAM_FROM_WEBVIEW"
                },
            )
            val result = RaccoonProvider(host = base, hooks = hooks)
                .performAction(account(), ACTION_CHECKIN, JsonObject())

            assertTrue(result.ok, result.message)
            assertEquals(2, calls.get(), "应该重试一次")
            assertTrue(secondBody.get().contains("PARAM_FROM_WEBVIEW"), secondBody.get())
            assertTrue(secondBody.get().contains("tok1"), "claim_token 必须原样带上：${secondBody.get()}")
            assertEquals(base, askedRoot, "WebView 要拿站点根地址")
            assertEquals("a.b.c", askedToken, "WebView 要拿账号的 access_token")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `WebView 没拿到验证码时如实报失败而不是假装成功`() {
        val server = startServer()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.json(CLAIM_PATH, """{"code":400,"message":"captcha required"}""", status = 400)
        // 退回 setting_info 也不该报成功
        server.json(SETTING_INFO_PATH, """{"code":0,"data":{}}""")
        server.json(BILLS_PATH, """{"code":0,"data":{"items":[]}}""")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val hooks = ProviderHooks(webCheckin = WebCheckinBridge { _, _, _, _ -> null })
            val result = RaccoonProvider(host = base, hooks = hooks)
                .performAction(account(), ACTION_CHECKIN, JsonObject())
            assertFalse(result.ok, "拿不到 captcha_param 就不能算签到成功：${result.message}")
            assertTrue(result.message.contains("人机验证"), result.message)
        } finally {
            server.stop(0)
        }
    }

    // ------------------------------------------------------------------ 已领过

    @Test
    fun `claimed 但 granted 为 0 视为今日已领`() {
        val server = startServer()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.json(
            CLAIM_PATH,
            """{"code":0,"data":{"status":"claimed","granted_points":0}}""",
        )
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val result = RaccoonProvider(host = base).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, result.message)
            assertTrue(result.message.contains("已领"), result.message)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `already_claimed 视为今日已领`() {
        val server = startServer()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.json(CLAIM_PATH, """{"code":0,"data":{"status":"already_claimed"}}""")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val result = RaccoonProvider(host = base).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, result.message)
            assertTrue(result.message.contains("已领"), result.message)
        } finally {
            server.stop(0)
        }
    }

    // ------------------------------------------------------------------ 409 已领

    @Test
    fun `claim 返回 409 already_claimed 视为今日已领而不是失败`() {
        // 实测截图：daily-claim 提交失败（HTTP 409）
        //   {"biz_code":"POINTS_DAILY_CLAIM_ALREADY_CLAIMED","code":1000204,
        //    "message":"already_claimed","details":"每日积分已领取"}
        // 这不是错误 —— 验证码通过了、claim 也执行了，只是服务端说今天已经领过。
        val server = startServer()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.json(
            CLAIM_PATH,
            """{"biz_code":"POINTS_DAILY_CLAIM_ALREADY_CLAIMED","code":1000204,""" +
                """"message":"already_claimed","details":"每日积分已领取"}""",
            status = 409,
        )
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val result = RaccoonProvider(host = base).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, "409 already_claimed 不能算失败：${result.message}")
            assertTrue(result.message.contains("已领"), result.message)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `409 且不是 already_claimed 时仍如实报失败`() {
        val server = startServer()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.json(CLAIM_PATH, """{"code":500,"message":"conflict"}""", status = 409)
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val result = RaccoonProvider(host = base).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertFalse(result.ok, "409 但不是已领，不能假装成功：${result.message}")
        } finally {
            server.stop(0)
        }
    }

    // ------------------------------------------------------------------ 业务码驱动的验证码分支（2026-12 回归）

    @Test
    fun `claim 用业务码要验证码时转 WebView 而不是判失败`() {
        // 服务端把「缺验证码」表达成 HTTP 200 + code=1000201（官方前端错误码表），
        // 旧实现只看 HTTP 状态码，直接判「签到返回异常」——根本走不到 WebView。
        val server = startServer()
        val claims = AtomicInteger()
        val secondBody = AtomicReference("")
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.createContext(CLAIM_PATH) { ex ->
            val n = claims.incrementAndGet()
            val req = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val body = if (n == 1) {
                """{"code":1000201,"message":"captcha invalid"}"""
            } else {
                secondBody.set(req)
                """{"code":0,"data":{"status":"claimed","granted_points":50}}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val hooks = ProviderHooks(webCheckin = WebCheckinBridge { _, _, _, _ -> "cap-1" })
            val result = RaccoonProvider(host = base, hooks = hooks)
                .performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, result.message)
            assertTrue(secondBody.get().contains("captcha_param"), secondBody.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `1000204 今日已领是幂等成功`() {
        val server = startServer()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.json(CLAIM_PATH, """{"code":1000204,"message":"already claimed today"}""")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val result = RaccoonProvider(host = base).performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, "1000204 是「今日已领」不是失败：${result.message}")
            assertTrue(result.message.contains("已领"), result.message)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `claim_token 过期换新 token 重跑验证码再提交`() {
        // 1000203 = claim_token 过期（官方映射 clearToken）：要重新 prepare + 重新验证，
        // 复用旧 token 只会连环失败
        val server = startServer()
        val prepares = AtomicInteger()
        val claims = AtomicInteger()
        val lastBody = AtomicReference("")
        server.createContext(PREPARE_PATH) { ex ->
            val n = prepares.incrementAndGet()
            val body = """{"code":0,"data":{"claim_token":"tok$n"}}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext(CLAIM_PATH) { ex ->
            val n = claims.incrementAndGet()
            lastBody.set(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            val body = if (n < 3) {
                """{"code":1000203,"message":"claim token expired"}"""
            } else {
                """{"code":0,"data":{"status":"claimed","granted_points":66}}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val solves = AtomicInteger()
            val hooks = ProviderHooks(
                webCheckin = WebCheckinBridge { _, _, _, _ -> "cap-${solves.incrementAndGet()}" },
            )
            val result = RaccoonProvider(host = base, hooks = hooks)
                .performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, result.message)
            assertTrue(result.message.contains("66"), result.message)
            // 最后一发必须是「新 claim_token + 新验证码」
            assertTrue(lastBody.get().contains("tok3"), lastBody.get())
            assertTrue(lastBody.get().contains("captcha_param"), lastBody.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `每日领取卡片显示已领时不再判失败`() {
        // 真实场景：账号已被官方客户端/别的程序签过，WebView 验证码跑不出来，
        // setting_info 的 daily_point_claim.status 不是 claimable → 今日已领
        val server = startServer()
        server.json(PREPARE_PATH, """{"code":0,"data":{"claim_token":"tok1"}}""")
        server.json(CLAIM_PATH, """{"code":1000201,"message":"captcha required"}""")
        server.json(
            SETTING_INFO_PATH,
            """{"code":0,"data":{"daily_point_claim":{"enabled":true,"status":"claimed"}}}""",
        )
        server.json(BILLS_PATH, """{"code":0,"data":{"items":[]}}""")
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val hooks = ProviderHooks(webCheckin = WebCheckinBridge { _, _, _, _ -> null })
            val result = RaccoonProvider(host = base, hooks = hooks)
                .performAction(account(), ACTION_CHECKIN, JsonObject())
            assertTrue(result.ok, "卡片显示已领就不能报失败：${result.message}")
            assertTrue(result.message.contains("已领"), result.message)
        } finally {
            server.stop(0)
        }
    }

    // ------------------------------------------------------------------ 端点常量

    @Test
    fun `端点常量与官方 App 抓包一致`() {
        assertEquals("/api/web/points/v2/daily-claim/prepare", RaccoonProvider.PATH_DAILY_CLAIM_PREPARE)
        assertEquals("/api/web/points/v2/daily-claim", RaccoonProvider.PATH_DAILY_CLAIM)
        // 旧的桌面端登录奖励端点不该再被签到使用
        assertTrue(RaccoonProvider.PATH_GRANT.contains("desktop"), RaccoonProvider.PATH_GRANT)
        assertTrue(RaccoonProvider.PATH_GRANT != RaccoonProvider.PATH_DAILY_CLAIM)
    }
}
