package dev.aigw.core.provider.trae

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Trae `create_agent_task` 通道回归。
 *
 * 覆盖：AES-GCM 往返、模型名归一、含图判定、请求体（含 `available_tool_list` 16 槽位）、
 * session 轮换与 4000105 自愈、端点拒绝分类、事件翻译与聚合、占位名工具调用丢弃。
 */
class TraeAgentTaskTest {

    private val account = TraeAccount(
        uid = "12345",
        accessToken = "JWT-TOKEN",
        refreshToken = "",
        expiresAt = 0L,
        nickname = "tester",
        enterpriseId = "",
        machineId = "m".repeat(64),
        deviceId = "123456789012345",
    )

    // ---------------------------------------------------------------- 加密

    @Test
    fun `根密钥是 32 字节且能完成加密往返`() {
        val key = TraeAgentTaskKey.rootKey
        assertEquals(32, key.size)
        val plain = """{"hello":"世界"}"""
        val salt = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val nonce = ByteArray(12) { (0x20 + it).toByte() }
        val sealed = TraeAgentTaskCrypto.seal(key, plain.toByteArray(Charsets.UTF_8), salt, nonce, 1766700000L)
        assertEquals("0102030405060708", sealed.pin)
        assertEquals("1766700000", sealed.at)
        val back = TraeAgentTaskCrypto.unseal(key, sealed.body, sealed.pin, sealed.at)
        assertEquals(plain, String(back, Charsets.UTF_8))
    }

    @Test
    fun `AAD 或 pin 不对时解密失败`() {
        val key = TraeAgentTaskKey.rootKey
        val sealed = TraeAgentTaskCrypto.seal(
            key, "x".toByteArray(), byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), ByteArray(12), 1766700000L,
        )
        assertFails { TraeAgentTaskCrypto.unseal(key, sealed.body, sealed.pin, "1766700099") }
        assertFails { TraeAgentTaskCrypto.unseal(key, sealed.body, "0000000000000000", sealed.at) }
    }

    // ---------------------------------------------------------------- 归一化

    @Test
    fun `model_name 与 config_name 剥离内部后缀与 -max 后缀`() {
        assertEquals("glm-5.2", TraeAgentTask.normalizeModel("glm-5.2__cn"))
        assertEquals("glm-5.2", TraeAgentTask.normalizeModel("glm-5.2-max"))
        assertEquals("glm-4.6", TraeAgentTask.normalizeModel("glm-4.6-max__x"))
        assertEquals("doubao-seed-1.6", TraeAgentTask.normalizeModel("doubao-seed-1.6"))
    }

    @Test
    fun `不含图片与含图片的请求判定`() {
        assertFalse(TraeAgentTask.containsImage("""{"messages":[{"role":"user","content":"你好"}]}"""))
        assertTrue(
            TraeAgentTask.containsImage(
                """{"messages":[{"role":"user","content":[{"type":"text","text":"看图"},{"type":"image_url","image_url":{}}]}]}""",
            ),
        )
    }

    // ---------------------------------------------------------------- 请求体

    @Test
    fun `请求体字段与拍平规则`() {
        val body = """{"model":"glm-5.2-max","messages":[
            {"role":"system","content":"你是助手"},
            {"role":"user","content":"你好"},
            {"role":"assistant","content":"","tool_calls":[{"id":"c1","function":{"name":"get_weather","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"c1","content":"晴"}],
            "tools":[{"type":"function","function":{"name":"get_weather","description":"天气","parameters":{"type":"object","properties":{}}}}]}"""
        val req = assertNotNull(TraeAgentTask.buildRequest(body, account, "glm-5.2-max", "sess-1", "conv-1"))
        assertEquals("conv-1", req.str("conversation_id"))
        assertEquals("sess-1", req.str("session_id"))
        assertEquals("12345", req.str("user_id"))
        assertEquals("123456789012345", req.str("device_id"))
        assertEquals("JWT-TOKEN", req.objOrNull("extra")?.str("auth_token"))
        assertEquals(0, req.get("mode_type").asInt)
        assertEquals("glm-5.2", req.str("config_name"))
        assertEquals("glm-5.2", req.str("model_name"))
        assertEquals("v3", req.str("agent_version"))
        assertEquals("solo_work_lite", req.str("function"))
        val query = req.str("query")
        assertTrue(query.contains("你好"), "query 应含用户消息")
        assertTrue(query.contains("Available tools: get_weather"), "query 应含工具提示")
        assertEquals("你是助手", req.getAsJsonArray("raw_rules")[0].asJsonObject.str("content"))
        val mcp = req.getAsJsonArray("mcp_tool_list")[0].asJsonObject
        assertEquals("client", mcp.str("server_name"))
        val tool = mcp.getAsJsonArray("tools")[0].asJsonObject
        assertEquals("get_weather", tool.str("name"))
        assertEquals("client_get_weather", tool.str("full_label"))
        assertEquals("get_weather", req.objOrNull("mcp_tool_name")?.getAsJsonArray("client")?.get(0)?.asString)
    }

    @Test
    fun `available_tool_list 至少 16 槽且真实工具带 client_ 前缀`() {
        // Trae CN 2026-12-26 起条数 <10 会 403 access_rejected [U002]（NextAgentX #367 对照实验）
        val body = """{"messages":[{"role":"user","content":"hi"}],
            "tools":[{"type":"function","function":{"name":"get_weather","parameters":{"type":"object"}}}]}"""
        val req = assertNotNull(TraeAgentTask.buildRequest(body, account, "m", "s", "c"))
        val avail = req.getAsJsonArray("available_tool_list")
        assertEquals(16, avail.size())
        assertEquals("client_get_weather", avail[0].asString)
        assertEquals("__trae_client_tool_slot_1", avail[1].asString)
        assertEquals("__trae_client_tool_slot_15", avail[15].asString)

        // 无工具：仍发 16 个占位名，mcp_tool_name 是空 map（不能是数组）
        val plain = assertNotNull(TraeAgentTask.buildRequest("""{"messages":[{"role":"user","content":"hi"}]}""", account, "m", "s", "c"))
        val placeholders = plain.getAsJsonArray("available_tool_list")
        assertEquals(16, placeholders.size())
        assertEquals("__trae_client_tool_slot_0", placeholders[0].asString)
        assertEquals("__trae_client_tool_slot_15", placeholders[15].asString)
        assertEquals(0, plain.objOrNull("mcp_tool_name")?.size() ?: -1)
        assertEquals(0, plain.getAsJsonArray("mcp_tool_list").size())
    }

    @Test
    fun `空消息或坏 JSON 时构造失败`() {
        assertNull(TraeAgentTask.buildRequest("{}", account, "m", "s", "c"))
        assertNull(TraeAgentTask.buildRequest("not-json", account, "m", "s", "c"))
    }

    // ---------------------------------------------------------------- 会话轮换

    @Test
    fun `同一 session_id 最多用 3 轮，第 4 轮换随机 24 位 hex`() {
        val sessions = TraeAgentTask.Sessions()
        val first = sessions.allocate("conv-x")
        assertEquals("conv-x", first)
        assertEquals(first, sessions.allocate("conv-x"))
        assertEquals(first, sessions.allocate("conv-x"))
        val fourth = sessions.allocate("conv-x")
        assertTrue(fourth != first)
        assertEquals(24, fourth.length)
        assertEquals(fourth, sessions.allocate("conv-x"))
    }

    @Test
    fun `forceNext 立即换新且重置计数`() {
        val sessions = TraeAgentTask.Sessions()
        val first = sessions.allocate("conv-y")
        val forced = sessions.forceNext("conv-y")
        assertTrue(forced != first)
        assertEquals(forced, sessions.allocate("conv-y"))
    }

    // ---------------------------------------------------------------- 错误分类

    @Test
    fun `403 加 access_rejected 判端点拒绝而不是会话失效`() {
        assertEquals(
            TraeErrorKind.ENDPOINT_REJECTED,
            TraeErrors.fromStatus(403, """{"code":4011,"message":"access_rejected [U002]"}"""),
        )
        assertEquals(
            TraeErrorKind.ENDPOINT_REJECTED,
            TraeErrors.fromStatus(403, """{"msg":"Access_Rejected [U001]"}"""),
        )
        assertEquals(
            TraeErrorKind.ENDPOINT_REJECTED,
            TraeErrors.fromStatus(403, """{"error":{"message":"access_rejected [U003]"}}"""),
        )
        // 裸 403（无 access_rejected 文案）不进端点拒绝分支：按 4xx 归 CLIENT（旧行为不能丢）
        assertEquals(TraeErrorKind.CLIENT, TraeErrors.fromStatus(403, "{}"))
        assertEquals(TraeErrorKind.SESSION_DEAD, TraeErrors.fromStatus(401, ""))
    }

    @Test
    fun `流内端点拒绝文案不复述内部码`() {
        val err = SoloStreamError(4011L, "access_rejected [U002]")
        assertEquals(TraeErrorKind.ENDPOINT_REJECTED, err.kind)
        assertEquals(TraeErrors.ENDPOINT_REJECTED_MESSAGE, err.userMessage())
        val e = TraeHttpException(403, TraeErrorKind.ENDPOINT_REJECTED, """{"message":"access_rejected [U002]"}""")
        assertTrue(e.message!!.contains("端点风控"))
    }

    // ---------------------------------------------------------------- 事件翻译

    @Test
    fun `thought 正文与 reasoning 分开映射，turn_completion 收尾并带 usage`() {
        val translator = AgentTaskTranslator("chatcmpl-t", "glm-5.2")
        val parser = AgentTaskSseParser()
        val sse = "event: thought\n" +
            """data: {"thought":"让我想想","reasoning_content":"step1"}""" + "\n\n" +
            "event: output\n" +
            """data: {"response":"世界","reasoning_content":""}""" + "\n\n" +
            "event: token_usage\n" +
            """data: {"prompt_tokens":100,"completion_tokens":7}""" + "\n\n" +
            "event: turn_completion\n" +
            """data: {"finish_reason":"end_turn"}""" + "\n\n"
        val out = StringBuilder()
        for (line in sse.split("\n")) {
            val event = parser.feed(line) ?: continue
            translator.accept(event).forEach { out.append(it) }
        }
        val text = out.toString()
        assertTrue(text.contains(""""reasoning_content":"step1""""))
        assertTrue(text.contains(""""content":"世界""""))
        assertTrue(text.contains(""""prompt_tokens":100"""))
        assertTrue(text.contains(""""finish_reason":"stop""""))
        assertTrue(text.contains("[DONE]"))
        assertTrue(translator.isDone)
    }

    @Test
    fun `tool_call 分片聚合与 run_mcp 解包`() {
        val translator = AgentTaskTranslator("chatcmpl-t2", "glm-5.2", setOf("get_weather"))
        val parser = AgentTaskSseParser()
        val lines = listOf(
            "event: tool_call",
            """data: {"toolcall_id":"c1","tool_name":"run_mcp","arguments":"{\"tool_name\":\"client_get""",
            """data: _weather\",\"args\":{\"city\":\"北""",
            """data: 京\"}}"}""",
            "",
            "event: turn_completion",
            """data: {"finish_reason":"tool_use"}""",
            "",
        )
        val out = StringBuilder()
        for (line in lines) {
            val event = parser.feed(line) ?: continue
            translator.accept(event).forEach { out.append(it) }
        }
        val text = out.toString()
        assertTrue(text.contains("\"name\":\"get_weather\""))
        assertTrue(text.contains("\\\"city\\\":\\\"北京\\\""))
        assertTrue(text.contains("\"finish_reason\":\"tool_calls\""))
    }

    @Test
    fun `占位名工具调用被丢弃`() {
        val translator = AgentTaskTranslator("chatcmpl-slot", "glm-5.2")
        val parser = AgentTaskSseParser()
        val lines = listOf(
            "event: tool_call",
            """data: {"toolcall_id":"slot-5","tool_name":"__trae_client_tool_slot_5","arguments":"{}"}""",
            "",
            "event: turn_completion",
            """data: {"finish_reason":"tool_use"}""",
            "",
        )
        val out = StringBuilder()
        for (line in lines) {
            val event = parser.feed(line) ?: continue
            translator.accept(event).forEach { out.append(it) }
        }
        assertFalse(out.toString().contains(""""tool_calls":["""))
    }

    @Test
    fun `流内 error 事件映射成 OPENAI 错误帧并识别端点拒绝`() {
        val translator = AgentTaskTranslator("chatcmpl-e", "glm-5.2")
        val parser = AgentTaskSseParser()
        parser.feed("event: error")
        parser.feed("""data: {"code":4011,"message":"access_rejected [U002]"}""")
        val event = parser.feed("")!!
        val out = translator.accept(event).joinToString("")
        assertTrue(out.contains("\"error\""))
        assertTrue(out.contains("4011"))
        assertTrue(out.contains("[DONE]"))
        assertEquals(dev.aigw.core.provider.ErrorKind.SOFT_RATE, errorKindOf(4011L, "access_rejected [U002]"))
    }

    @Test
    fun `聚合整帧与错误帧透传`() {
        val translator = AgentTaskTranslator("chatcmpl-aggr", "glm-5.2")
        val parser = AgentTaskSseParser()
        val out = StringBuilder()
        val lines = listOf(
            "event: output", """data: {"response":"你"}""", "",
            "event: output", """data: {"response":"好"}""", "",
            "event: token_usage", """data: {"prompt_tokens":5,"completion_tokens":2}""", "",
            "event: turn_completion", """data: {"finish_reason":"end_turn"}""", "",
        )
        for (line in lines) {
            val event = parser.feed(line) ?: continue
            translator.accept(event).forEach { out.append(it) }
        }
        val aggregated = JsonParser.parseString(aggregateAgentTaskSse(out.toString(), "glm-5.2")).asJsonObject
        assertEquals("chat.completion", aggregated.str("object"))
        val choice = aggregated.getAsJsonArray("choices")[0].asJsonObject
        assertEquals("你好", choice.getAsJsonObject("message").str("content"))
        assertEquals("stop", choice.str("finish_reason"))
        assertEquals(7L, aggregated.getAsJsonObject("usage").get("total_tokens").asLong)
    }
}
