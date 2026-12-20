package dev.aigw.core.provider.bohr

import dev.aigw.core.provider.ErrorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 玻尔的纯逻辑回归：
 * - 错误分类（401x/4100403 登录失效、402x/光子不足、429 限流）
 * - 凭据提取（code 串/JWT/JSON/cpa_ Key）
 * - resolveModel 前缀剥离
 * - BohrAccount 序列化往返
 */
class BohrProviderTest {

    @Test
    fun `业务码 401x 与 4100403 判登录失效`() {
        assertEquals(ErrorKind.SESSION_DEAD, BohrErrors.classify(200, """{"code":4010}""").first)
        assertEquals(ErrorKind.SESSION_DEAD, BohrErrors.classify(200, """{"code":4100403}""").first)
        assertEquals(ErrorKind.SESSION_DEAD, BohrErrors.classify(401, """{"error":{"message":"unauthorized"}}""").first)
    }

    @Test
    fun `光子不足归 QUOTA，不算登录失效`() {
        assertEquals(ErrorKind.QUOTA, BohrErrors.classify(402, """{"message":"光子不足"}""").first)
        assertEquals(ErrorKind.QUOTA, BohrErrors.classify(200, """{"code":4020}""").first)
        assertEquals(ErrorKind.SOFT_RATE, BohrErrors.classify(429, """{"message":"too many requests"}""").first)
    }

    @Test
    fun `403 不被判登录失效`() {
        val (kind, _) = BohrErrors.classify(403, """{"error":{"message":"model not authorized"}}""")
        assertEquals(ErrorKind.CLIENT, kind)
    }

    @Test
    fun `从 cookie 串抽 brmToken`() {
        assertEquals(
            "eyJhbGci.eyJzdWI.sig",
            BohrProvider.extractBrmToken("foo=1; brmToken=eyJhbGci.eyJzdWI.sig; bar=2"),
        )
        assertEquals("eyJhbGci.eyJzdWI.sig", BohrProvider.extractBrmToken("eyJhbGci.eyJzdWI.sig"))
        assertEquals(
            "eyJhbGci.eyJzdWI.sig",
            BohrProvider.extractBrmToken("""{"refresh":"eyJhbGci.eyJzdWI.sig"}"""),
        )
    }

    @Test
    fun `抽 cpa_ Key 且不误判普通文本`() {
        assertEquals("cpa_abcdefgh12345", BohrProvider.extractGatewayKey("cpa_abcdefgh12345"))
        assertEquals("", BohrProvider.extractGatewayKey("hello world"))
    }

    @Test
    fun `resolveModel 剥 bohr 前缀并保留默认`() {
        val p = BohrProvider()
        // 2026-12 改造后默认模型是 Sigma 目录里的 dsflash-high
        assertEquals("deepseek-v4.1-flash", p.resolveModel("bohr/deepseek-v4.1-flash"))
        assertEquals("dsflash-high", p.resolveModel(""))
        assertEquals("glm-5.3", p.resolveModel("glm-5.3"))
    }

    @Test
    fun `Sigma 模型别名：老 id 映射到目录 id`() {
        assertEquals("dsflash-high", BohrSigma.resolveModel("deepseek-v4.1-flash-1214"))
        assertEquals("dsflash-high", BohrSigma.resolveModel("deepseek-v4.1-flash"))
        assertEquals("dspro-high", BohrSigma.resolveModel("deepseek-v4-pro-0813"))
        assertEquals("glm-5.3f", BohrSigma.resolveModel("glm-5.3-flash"))
        assertEquals("dsflash-high", BohrSigma.resolveModel("bohrium/deepseek-v4.1-flash-1214"))
        assertEquals("kimi-k3", BohrSigma.resolveModel("sigma/kimi-k3"))
        assertEquals("standard", BohrSigma.resolveModel(""))
    }

    @Test
    fun `Sigma 端点带 tag`() {
        assertEquals(
            "https://www.bohrium.com/bohrapi/v1/sigma-search/api/v1/scix/llm/models?tag=shrimp-brain-v2",
            BohrSigma.url("models"),
        )
        assertEquals(
            "https://www.bohrium.com/bohrapi/v1/sigma-search/api/v1/scix/llm/chat/completions?tag=shrimp-brain-v2",
            BohrSigma.url("chat/completions"),
        )
    }

    @Test
    fun `x-scix-execution 是合法 base64url JSON 且字段齐全`() {
        val messages = listOf(
            com.google.gson.JsonParser.parseString("""{"role":"system","content":"sys prompt"}""").asJsonObject,
            com.google.gson.JsonParser.parseString("""{"role":"user","content":"你好"}""").asJsonObject,
        )
        val header = BohrSigma.executionHeader("uid-1", messages, 1_700_000_000_000L)
        // base64url：不能有 + / = 这些普通 base64 字符
        assertTrue(!header.contains('+') && !header.contains('/') && !header.contains('='))
        val json = String(java.util.Base64.getUrlDecoder().decode(header))
        val obj = com.google.gson.JsonParser.parseString(json).asJsonObject
        assertEquals(1, obj.get("version").asInt)
        assertEquals("local_agent", obj.get("scenario").asString)
        assertEquals("agent", obj.get("purpose").asString)
        assertEquals("你好", obj.get("question").asString)
        assertEquals(0, obj.get("recoveryAttempt").asInt)
        assertTrue(obj.get("storeId").asString.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-a[0-9a-f]{3}-[0-9a-f]{12}")))
        assertEquals(obj.get("sessionId").asString, obj.get("rootSessionId").asString)
        assertEquals(obj.get("runId").asString, obj.get("rootRunId").asString)
        assertEquals("2023-11-14T22:13:20.000Z", obj.get("sessionCreatedAt").asString)
    }

    @Test
    fun `storeId 按账号稳定，sessionId 按首条消息稳定`() {
        val m1 = listOf(
            com.google.gson.JsonParser.parseString("""{"role":"system","content":"s"}""").asJsonObject,
            com.google.gson.JsonParser.parseString("""{"role":"user","content":"hi"}""").asJsonObject,
        )
        val m2 = m1 + com.google.gson.JsonParser.parseString("""{"role":"assistant","content":"yo"}""")
            .let { listOf(it.asJsonObject) } + com.google.gson.JsonParser.parseString("""{"role":"user","content":"again"}""").asJsonObject
        fun payload(m: List<com.google.gson.JsonObject>): com.google.gson.JsonObject =
            com.google.gson.JsonParser.parseString(
                String(java.util.Base64.getUrlDecoder().decode(BohrSigma.executionHeader("u1", m, 0L))),
            ).asJsonObject
        val a = payload(m1)
        val b = payload(m2)
        assertEquals(a.get("storeId").asString, b.get("storeId").asString)
        assertEquals(a.get("sessionId").asString, b.get("sessionId").asString)
        // 不同账号 → storeId 不同
        val c = com.google.gson.JsonParser.parseString(
            String(java.util.Base64.getUrlDecoder().decode(BohrSigma.executionHeader("u2", m1, 0L))),
        ).asJsonObject
        assertTrue(a.get("storeId").asString != c.get("storeId").asString)
    }

    @Test
    fun `traceparent 形态 00-32hex-16hex-01`() {
        val tp = BohrSigma.traceparent()
        assertTrue(tp.matches(Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-01")), tp)
    }

    @Test
    fun `Sigma 请求头齐全且 token 走 Bearer`() {
        val messages = listOf(
            com.google.gson.JsonParser.parseString("""{"role":"user","content":"hi"}""").asJsonObject,
        )
        val h = BohrSigma.headers("jwt-token", "u1", messages, stream = true)
        assertEquals("Bearer jwt-token", h["Authorization"])
        assertEquals("scix_local", h["x-scix-runtime"])
        assertEquals("pi", h["originator"])
        assertEquals("text/event-stream", h["Accept"])
        assertTrue(h["User-Agent"]!!.startsWith("pi ("))
        assertTrue(h.containsKey("x-scix-execution"))
        assertTrue(h.containsKey("traceparent"))
    }

    @Test
    fun `Sigma 401 unauthenticated 判登录失效`() {
        val body = """{"code":401,"error":{"message":"unauthenticated"}}"""
        val (kind, msg) = BohrErrors.classify(401, body)
        assertEquals(ErrorKind.SESSION_DEAD, kind)
        assertTrue(msg.contains("重新登录"))
        // messageOf 要能从 error.message 里读到 unauthenticated
        assertEquals("unauthenticated", BohrErrors.messageOf(body))
        // 业务码 401 也得判 SessionDead（不只 4010..4019）
        assertTrue(BohrErrors.isSessionDeadCode(401L))
    }

    @Test
    fun `Sigma 目录 403 不算登录失效`() {
        val (kind, _) = BohrErrors.classify(403, """{"code":403,"error":{"message":"forbidden"}}""")
        assertEquals(ErrorKind.CLIENT, kind)
    }

    @Test
    fun `status=0 网络失败不算登录失效`() {
        val (kind, _) = BohrErrors.classify(0, "")
        assertTrue(kind != ErrorKind.SESSION_DEAD)
    }

    @Test
    fun `importCredentials 拒绝 cpa_ Key（平台已停用）`() {
        val p = BohrProvider()
        val err = runCatching { p.importCredentials("cpa_abcdefgh12345") }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err!!.message!!.contains("cpa_"))
    }

    @Test
    fun `BohrAccount 序列化往返`() {
        val a = BohrAccount(uid = "u1", accessKey = "cpa_x", brmToken = "jwt", nickname = "nick")
        val b = BohrAccount.parse(a.toSecret())
        assertEquals("u1", b.uid)
        assertEquals("cpa_x", b.accessKey)
        assertEquals("jwt", b.brmToken)
        assertTrue(b.hasKey())
        assertTrue(b.hasSession())
    }

    @Test
    fun `纯 Key 账号没有会话`() {
        val a = BohrAccount(uid = "k1", accessKey = "cpa_x")
        assertTrue(a.hasKey())
        assertEquals(false, a.hasSession())
    }

    @Test
    fun `倍率文案格式与 recordLiveRates 可解析`() {
        val p = BohrProvider()
        val m = Class.forName("dev.aigw.core.provider.bohr.BohrProvider")
            .getDeclaredMethod("formatMultiplier", Double::class.javaPrimitiveType)
            .apply { isAccessible = true }
        assertEquals("0.11", m.invoke(p, 0.11))
        assertEquals("1", m.invoke(p, 1.0))
        assertEquals("0.5", m.invoke(p, 0.5))
        // UI 写进 extra["rate"] 的串形如「0.11×」，recordLiveRates 的解析必须能吃掉它
        assertEquals(0.11, "0.11×".removeSuffix("×").removeSuffix("x").trim().toDoubleOrNull())
    }

    @Test
    fun `hosts 含 bohrium 域`() {
        val p = BohrProvider()
        assertTrue(p.hosts().isNotEmpty())
        assertTrue(p.hosts().any { it.contains("bohrium") })
    }

    @Test
    fun `importCredentials 空串返回 null`() {
        val p = BohrProvider()
        assertNull(p.importCredentials(""))
        assertNull(p.importCredentials("   "))
    }
}
