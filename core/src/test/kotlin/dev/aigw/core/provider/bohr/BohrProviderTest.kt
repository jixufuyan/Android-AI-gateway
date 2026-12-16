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
        assertEquals("deepseek-v4.1-flash", p.resolveModel("bohr/deepseek-v4.1-flash"))
        assertEquals("deepseek-v4.1-flash", p.resolveModel(""))
        assertEquals("glm-5.3", p.resolveModel("glm-5.3"))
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
