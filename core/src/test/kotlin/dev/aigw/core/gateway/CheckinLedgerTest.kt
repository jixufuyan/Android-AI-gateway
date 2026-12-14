package dev.aigw.core.gateway

import com.google.gson.JsonObject
import dev.aigw.core.InMemoryKeyValueStore
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.UpstreamError
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 签到台账回归（2026-12 用户反馈：批量签到 9 个账号全量重跑，太慢）。
 *
 * 本地网关（Java 版）快是因为调度器有「今天已签过就跳过」的台账
 * （`checkedInToday(a) → continue`），批量根本不触发 WebView 验证码；
 * Kotlin 版没有台账，每次批量都重跑完整链路（小浣熊还要起 WebView，单个 5~15 秒）。
 *
 * 这里锁住新语义：
 * - 签到**成功**记台账（失败不记，下次照常重试）；
 * - 批量/自动签到遇到今天已成功的账号 → 秒回「今日已签到（本地记录，跳过）」，不打上游；
 * - 单账号手动签到永远走完整链路（排障口子，不看台账）；
 * - 台账只认当天：跨天自动失效；非签到动作不受影响。
 */
class CheckinLedgerTest {

    /** 假 Provider：只数动作调用次数，其余按参数给结果。 */
    private class CountingProvider(
        private val failUids: Set<String> = emptySet(),
    ) : Provider {
        override val id: String = "cnt"
        override val displayName: String = "台账测试"
        override val authKind: AuthKind = AuthKind.NONE
        val actionCalls = ConcurrentHashMap<String, AtomicInteger>()

        override fun listModels(account: ProviderAccount?) = ProviderModelCatalogView(emptyList(), true, "")
        override fun resolveModel(requested: String) = requested
        override fun classify(status: Int, body: String) = UpstreamError(ErrorKind.SERVER, body)
        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall =
            throw UnsupportedOperationException()

        override fun performAction(
            account: ProviderAccount,
            action: String,
            payload: JsonObject,
        ): ProviderActionResult {
            actionCalls.getOrPut(account.uid) { AtomicInteger(0) }.incrementAndGet()
            return if (account.uid in failUids) {
                ProviderActionResult.failure("签到被拒")
            } else {
                ProviderActionResult.success("签到成功")
            }
        }

        override fun creditInfo(account: ProviderAccount): CreditInfo = CreditInfo(1, true, "")
    }

    private val clock = AtomicLongBox(System.currentTimeMillis())

    private class AtomicLongBox(@Volatile var value: Long)

    private fun engineWith(provider: Provider): GatewayEngine {
        val engine = GatewayEngine(InMemoryKeyValueStore(), nowMillis = { clock.value })
        engine.registry.register(provider)
        return engine
    }

    private fun targets(vararg uids: String): List<BatchTarget> = uids.map { BatchTarget("cnt", it) }

    private fun GatewayEngine.addAccounts(vararg uids: String) {
        uids.forEach { pool.upsert(ProviderAccount("cnt", it, "账号$it", "{}")) }
    }

    @Test
    fun `今天签到成功的账号再批量直接跳过且不打上游`() {
        val provider = CountingProvider()
        val engine = engineWith(provider)
        engine.addAccounts("u1", "u2")

        val first = engine.performActionAll(targets("u1", "u2"), "checkin")
        assertEquals(2, first.count { it.ok })
        assertEquals(1, provider.actionCalls["u1"]?.get())
        assertEquals(1, provider.actionCalls["u2"]?.get())

        val second = engine.performActionAll(targets("u1", "u2"), "checkin")
        assertEquals(2, second.count { it.ok }, second.toString())
        second.forEach {
            assertTrue(it.message.contains("跳过"), it.message)
        }
        // 没有再打上游
        assertEquals(1, provider.actionCalls["u1"]?.get(), "已签账号不该再打上游")
        assertEquals(1, provider.actionCalls["u2"]?.get(), "已签账号不该再打上游")
    }

    @Test
    fun `单账号手动签到永远走完整链路`() {
        val provider = CountingProvider()
        val engine = engineWith(provider)
        engine.addAccounts("u1")

        engine.performActionAll(targets("u1"), "checkin")
        // 台账说今天签过了，但手动单签不看台账（排障口子）
        val again = engine.performAction("cnt", "u1", "checkin")
        assertTrue(again.ok, again.message)
        assertEquals(2, provider.actionCalls["u1"]?.get(), "手动单签必须真打上游")
    }

    @Test
    fun `失败不记台账下次照常重试`() {
        val provider = CountingProvider(failUids = setOf("u2"))
        val engine = engineWith(provider)
        engine.addAccounts("u1", "u2")

        engine.performActionAll(targets("u1", "u2"), "checkin")
        val second = engine.performActionAll(targets("u1", "u2"), "checkin")
        // u1 成功被跳过；u2 失败没台账 → 真跑
        assertEquals(1, provider.actionCalls["u1"]?.get(), "u1 已签应跳过")
        assertEquals(2, provider.actionCalls["u2"]?.get(), "u2 失败必须重试")
        assertTrue(second.single { it.uid == "u2" }.message.contains("跳过").not())
    }

    @Test
    fun `跨天后台账失效重新走完整链路`() {
        val provider = CountingProvider()
        val engine = engineWith(provider)
        engine.addAccounts("u1")

        engine.performActionAll(targets("u1"), "checkin")
        clock.value += 25 * 60 * 60 * 1000L // 跳到明天
        val tomorrow = engine.performActionAll(targets("u1"), "checkin")
        assertEquals(2, provider.actionCalls["u1"]?.get(), "跨天必须重新签")
        assertTrue(tomorrow.single().message.contains("跳过").not())
    }

    @Test
    fun `非签到动作不受台账影响`() {
        val provider = CountingProvider()
        val engine = engineWith(provider)
        engine.addAccounts("u1")

        engine.performActionAll(targets("u1"), "tasks")
        engine.performActionAll(targets("u1"), "tasks")
        assertEquals(2, provider.actionCalls["u1"]?.get(), "任务动作不该被签到台账拦")
    }

    @Test
    fun `跳过的回执按传入顺序排回原位`() {
        val provider = CountingProvider()
        val engine = engineWith(provider)
        engine.addAccounts("u1", "u2", "u3")

        // 先单独把中间的 u2 签掉
        engine.performAction("cnt", "u2", "checkin")
        val results = engine.performActionAll(targets("u1", "u2", "u3"), "checkin")
        assertEquals(listOf("u1", "u2", "u3"), results.map { it.uid }, results.toString())
        assertTrue(results[1].message.contains("跳过"), results[1].message)
    }
}
