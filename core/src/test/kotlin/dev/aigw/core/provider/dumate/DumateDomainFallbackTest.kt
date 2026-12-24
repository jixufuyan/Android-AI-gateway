package dev.aigw.core.provider.dumate

import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderHooks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 双域兜底回归（2026-12 官网迁域事故）。
 *
 * 真实故障：百度搭子官网从 www.dumate.cn 迁到 dumate.baidu.com 后，旧域的
 * `quota_overview` 被 BFE 拆掉 —— 回 **HTTP 200 + Content-Length: 0**。
 * 只看 HTTP 状态码的实现会把空体当成功，解析不出任何积分字段 →
 * 用户看到「百度无法读取已有积分」。
 *
 * 这里用两个本地假上游分别扮演「旧域（200 空体）」与「新域（正常数据）」，
 * 验证额度读取会自动换域并解析出积分。
 */
class DumateDomainFallbackTest {

    private fun account() = ProviderAccount(
        providerId = DumateProvider.ID,
        uid = "u-123",
        nickname = "测试号",
        secret = DumateAccount(
            uid = "u-123",
            cookie = "BDUSS=abc; STOKEN=def",
            nickname = "测试号",
            token = "tk-ok",
            tokenExpiresAtMillis = 0L,
            createdAtMillis = 0L,
        ).toSecret(),
    )

    @Test
    fun `旧域额度接口回 200 空体时自动换新域读出积分`() {
        val dead = FakeDumateUpstream().start() // 扮演旧域：quota 回 200 空体
        val live = FakeDumateUpstream().start() // 扮演新域：quota 正常
        dead.quotaBody = ""
        live.quotaBody =
            """{"code":0,"result":{"totalPoints":"28700.00","usedPoints":"338.42","isSubscribed":true}}"""
        try {
            val provider = DumateProvider(
                hooks = ProviderHooks(),
                endpoints = DumateEndpoints(
                    webBase = dead.endpoints.webBase,
                    webBaseAlt = live.endpoints.webBase,
                ),
            )
            val credit = assertNotNull(provider.creditInfo(account()))
            assertTrue(credit.known, credit.detail)
            // 28700.00 - 338.42 = 28361.58 → 余额按整数展示（向下取整）
            assertEquals(28361L, credit.balance, credit.detail)
        } finally {
            dead.stop()
            live.stop()
        }
    }

    @Test
    fun `旧域被 BFE 拦 403 时签到换新域仍能领`() {
        // 2026-12-22 起 web 端签到写接口也带桌面形状头、并打 console 端 → 两个实例各占一端
        val shared = SharedPoints()
        val dead = FakeDumateUpstream(shared, "web").start()
        val live = FakeDumateUpstream(shared, "web").start()
        val console = FakeDumateUpstream(shared, "console").start()
        dead.bonusStatus = 403
        dead.bonusBody = """{"error":"forbidden"}"""
        try {
            val provider = DumateProvider(
                hooks = ProviderHooks(),
                endpoints = DumateEndpoints(
                    webBase = dead.url,
                    webBaseAlt = live.url,
                    consoleBase = console.url,
                ),
            )
            val result = provider.performAction(
                account(), dev.aigw.core.provider.ACTION_CHECKIN, com.google.gson.JsonObject(),
            )
            assertTrue(result.ok, result.message)
            // 旧域 web 端被 BFE 拦 → 换新域领到（旧域那发被挡，新域那发成功）
            assertEquals(1, live.webBonusCalls, "换域后新域 web 端应被领一次")
            assertEquals(1, console.desktopBonusCalls, "客户端那一半应照常领")
            assertTrue(result.message.contains("500"), result.message)
        } finally {
            dead.stop()
            live.stop()
            console.stop()
        }
    }

    @Test
    fun `重复签到回已领取文案判成功而不是失败`() {
        val shared = SharedPoints()
        val web = FakeDumateUpstream(shared, "web").start()
        val console = FakeDumateUpstream(shared, "console").start()
        web.hasIssuedWeb = true
        console.hasIssuedDesktop = true
        try {
            val provider = DumateProvider(
                hooks = ProviderHooks(),
                endpoints = DumateEndpoints(
                    webBase = web.url,
                    webBaseAlt = web.url,
                    consoleBase = console.url,
                ),
            )
            val result = provider.performAction(
                account(), dev.aigw.core.provider.ACTION_CHECKIN, com.google.gson.JsonObject(),
            )
            assertTrue(result.ok, result.message)
            assertTrue(result.message.contains("已签到") || result.message.contains("已领取"), result.message)
        } finally {
            web.stop()
            console.stop()
        }
    }
}
