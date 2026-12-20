package dev.aigw.core.provider.bohr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * 玻尔 Sigma LLM 通道（`www.bohrium.com/bohrapi/v1/sigma-search/api/v1/scix/llm`）
 * 的请求头构造。
 *
 * 平台在 2026-12 把对话从「网关 Key（cpa_…）」改成了需要客户端执行上下文上报：
 * 少了 `x-scix-execution` / `traceparent` / `x-scix-runtime` 任何一项都会被判成
 * 非客户端流量而拒绝。算法与 magpie-bohrium-auth（try2223）0.12.0 的
 * sigmaExecHeader / sigmaHeaders 完全一致：
 *
 * - `storeId`：按账号 uid 的 sha256 稳定推导（同一账号跨会话不变）
 * - `rootSessionId` / `sessionId`：按「首条 system + 首条 user」文本稳定推导
 *   （同一段对话重试时 session 一致，避免被当成新会话）
 * - `callId` / `rootRunId` / `runId`：每次请求随机 UUID
 * - `question`：最后一条 user 消息，截断到 512 字
 *
 * 注意：这里**不能**引入 `java.util.UUID.randomUUID()` 之外的非确定性操作——
 * 必须是纯函数（给定 accountId + messages 输出稳定），测试要能断言。
 */
internal object BohrSigma {

    /** Sigma 端点（模型目录与对话共用前缀）。 */
    const val LLM_BASE =
        "https://www.bohrium.com/bohrapi/v1/sigma-search/api/v1/scix/llm"

    const val TAG = "shrimp-brain-v2"

    /** 模型别名：客户端/老配置里的 id → Sigma 目录里的 id。 */
    private val ALIASES = mapOf(
        "deepseek-v4.1-flash-1214" to "dsflash-high",
        "deepseek-v4.1-flash" to "dsflash-high",
        "deepseek-v4-pro-0813" to "dspro-high",
        "deepseek-v4-pro" to "dspro-high",
        "glm-5.3-flash" to "glm-5.3f",
        "glm-5.3f" to "glm-5.3f",
        "glm-5.4" to "glm-5.4",
        "qwen4-max" to "qwen4-max",
        "kimi-k3" to "kimi-k3",
        "kimi-k3.1-pro" to "kimi-k3.1-pro",
        "standard" to "standard",
        "advanced" to "advanced",
    )

    /** 别名解析：剥掉 `bohrium/`、`sigma/` 前缀，落不住就原样返回。 */
    fun resolveModel(model: String): String {
        var id = model.trim()
        if (id.startsWith("bohrium/", ignoreCase = true)) id = id.substring("bohrium/".length)
        if (id.startsWith("sigma/", ignoreCase = true)) id = id.substring("sigma/".length)
        return ALIASES[id] ?: id.ifEmpty { "standard" }
    }

    /**
     * 带 tag 的端点 URL。
     *
     * @param path `models` 或 `chat/completions`
     */
    fun url(path: String): String = "$LLM_BASE/$path?tag=$TAG"

    /** 由 seed 推导的稳定 UUID 形态字符串（sha256 前 32 hex，按 8-4-4-4-12 分段）。 */
    fun stableUuid(seed: String): String {
        val hex = sha256Hex(seed)
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-4${hex.substring(13, 16)}-a${hex.substring(17, 20)}-${hex.substring(20, 32)}"
    }

    /** traceparent：`00-<32hex>-<16hex>-01`（采样标志固定 01）。 */
    fun traceparent(): String {
        val hex = StringBuilder()
        repeat(48) { hex.append("0123456789abcdef"[randomInt(16)]) }
        return "00-${hex.substring(0, 32)}-${hex.substring(32, 48)}-01"
    }

    /** 从 brmToken 的 JWT payload 里取 userId（取不到退回 uid）。 */
    fun accountId(brmToken: String, uid: String): String {
        if (uid.isNotEmpty()) return uid
        if (brmToken.isEmpty()) return "default"
        return runCatching {
            val parts = brmToken.split('.')
            if (parts.size < 2) return@runCatching ""
            val raw = Base64.getUrlDecoder().decode(parts[1])
            val payload = JsonParser.parseString(String(raw, StandardCharsets.UTF_8)).asJsonObject
            val identity = payload.objOrNull("identity") ?: payload
            identity.str("userId").ifEmpty { identity.str("bizUserId") }
        }.getOrDefault("")
    }

    /** 由 messages 推导稳定 sessionId（首条 system + 首条 user 的文本）。 */
    fun sessionId(messages: List<JsonObject>): String {
        val sys = messages.firstOrNull { it.str("role") == "system" }
        val firstUser = messages.firstOrNull { it.str("role") == "user" }
        val sysText = contentText(sys)
        val userText = contentText(firstUser)
        return stableUuid("sigma-session:$sysText\n$userText")
    }

    /** 最后一条 user 消息的纯文本（≤512 字）。 */
    fun lastUserText(messages: List<JsonObject>): String {
        for (i in messages.indices.reversed()) {
            val m = messages[i]
            if (m.str("role") != "user") continue
            val text = contentText(m)
            if (text.isNotEmpty()) return text.take(512)
        }
        return ""
    }

    /** content 字段的文本表示：字符串原样，数组则把每个元素的 text 拼起来。 */
    private fun contentText(message: JsonObject?): String {
        if (message == null) return ""
        val content = message.get("content") ?: return ""
        return runCatching {
            if (content.isJsonPrimitive) {
                content.asString
            } else if (content.isJsonArray) {
                val arr = content.asJsonArray
                val sb = StringBuilder()
                for (el in arr) {
                    if (el.isJsonPrimitive) {
                        sb.append(el.asString)
                    } else if (el.isJsonObject) {
                        val obj = el.asJsonObject
                        val t = obj.str("text")
                        if (t.isNotEmpty()) {
                            if (sb.isNotEmpty()) sb.append('\n')
                            sb.append(t)
                        }
                    }
                }
                sb.toString()
            } else {
                content.toString()
            }
        }.getOrDefault("")
    }

    /**
     * `x-scix-execution`：base64url(JSON) —— 客户端执行上下文。
     *
     * 字段与 magpie 插件完全一致（v1 协议）。`question` 必须来自最后一条 user 消息，
     * 否则会被判成非真实对话流量。
     */
    fun executionHeader(
        accountId: String,
        messages: List<JsonObject>,
        nowMillis: Long = System.currentTimeMillis(),
        callId: String = UUID.randomUUID().toString(),
        runId: String = UUID.randomUUID().toString(),
    ): String {
        val session = sessionId(messages)
        val payload = JsonObject().apply {
            addProperty("version", 1)
            addProperty("scenario", "local_agent")
            addProperty("storeId", stableUuid("sigma-store:${accountId.ifEmpty { "default" }}"))
            addProperty("rootSessionId", session)
            addProperty("sessionId", session)
            addProperty("callId", callId)
            addProperty("purpose", "agent")
            addProperty("recoveryAttempt", 0)
            addProperty("rootRunId", runId)
            addProperty("runId", runId)
            addProperty("sessionCreatedAt", isoUtc(nowMillis))
            addProperty("question", lastUserText(messages))
        }
        val json = payload.toString().toByteArray(StandardCharsets.UTF_8)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json)
    }

    /** ISO-8601 的 UTC 时间（`2026-12-16T10:00:00.000Z`）。 */
    fun isoUtc(millis: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return fmt.format(java.util.Date(millis))
    }

    /**
     * 组装一次 Sigma 对话/目录请求的完整头（不含 Content-Length）。
     *
     * @param stream 决定 Accept: text/event-stream
     */
    fun headers(
        brmToken: String,
        accountId: String,
        messages: List<JsonObject>,
        stream: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
    ): LinkedHashMap<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Authorization"] = "Bearer $brmToken"
        h["Content-Type"] = "application/json"
        h["Accept"] = if (stream) "text/event-stream" else "application/json"
        h["Origin"] = "https://www.bohrium.com"
        h["Referer"] = "https://www.bohrium.com/"
        h["originator"] = "pi"
        h["User-Agent"] = "pi (android arm64)"
        h["x-scix-runtime"] = "scix_local"
        h["x-scix-execution"] = executionHeader(accountId, messages, nowMillis)
        h["traceparent"] = traceparent()
        return h
    }

    private fun sha256Hex(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0f])
        }
        return sb.toString()
    }

    private fun randomInt(bound: Int): Int = java.util.concurrent.ThreadLocalRandom.current().nextInt(bound)
}

/** messages 解析辅助：把请求体里的 messages 数组转成 JsonObject 列表。 */
internal fun parseMessages(body: String): List<JsonObject> {
    return runCatching {
        val obj = JsonParser.parseString(body).asJsonObject
        val arr = obj.arrayOrNull("messages") ?: return emptyList()
        arr.mapNotNull { it.takeIf { m -> m.isJsonObject }?.asJsonObject }
    }.getOrDefault(emptyList())
}
