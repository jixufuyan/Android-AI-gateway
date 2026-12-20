package dev.aigw.core.provider.bohr

import com.google.gson.JsonParser
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str

/**
 * 玻尔·科学空间上游错误分类。
 *
 * 判读规则来自 magpie-bohr 的 `http.mjs`（businessStatusOf / loginEvidenceOf）：
 * 业务码 401x 段或 4100403 = 登录失效；402x 段 / 文案「光子不足」= 额度耗尽；
 * 429x = 限流；403x = 无权限；404x = 不存在。HTTP 状态码兜底。
 */
internal object BohrErrors {

    private val SESSION_DEAD_MARKERS = listOf(
        "登录态已失效", "登录已失效", "登录已经过期", "未登录", "请重新登录",
        "not signed in", "login expired", "session expired", "invalid api key",
        "invalid_api_key", "unauthorized", "authfailed",
        // Sigma LLM 401 的固定文案（{"code":401,"error":{"message":"unauthenticated"}}）
        "unauthenticated", "token is expired", "token expired", "invalid token",
    )

    private val QUOTA_MARKERS = listOf(
        "光子不足", "余额不足", "额度不足", "积分不足", "欠费", "用量耗尽",
        "insufficient", "exhausted", "quota exceeded", "quota_exceeded",
    )

    private val RATE_MARKERS = listOf("too many requests", "rate limit", "rate_limit", "请求过于频繁", "限流")

    private val PERMISSION_MARKERS = listOf(
        "forbidden", "permission denied", "access denied", "无权限", "权限不足", "禁止访问",
    )

    private val NOT_FOUND_MARKERS = listOf("not found", "does not exist", "不存在", "未找到")

    /** 从响应体取业务码；取不到返回 null。 */
    fun codeOf(body: String): Long? {
        if (body.isEmpty()) return null
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        val raw = obj.get("code")
        if (raw != null && raw.isJsonPrimitive) {
            runCatching { raw.asLong }.getOrNull()?.let { return it }
        }
        val err = obj.objOrNull("error")
        val ec = err?.get("code")
        if (ec != null && ec.isJsonPrimitive) {
            return runCatching { ec.asLong }.getOrNull()
        }
        return null
    }

    /**
     * 业务码是否表示登录态失效。
     *
     * 两种形状都认：
     * - 玻尔旧网关的 401x 段（4010..4019）与 4100403；
     * - Sigma LLM 直接用 HTTP 语义当 code：`{"code":401,"error":{"message":"unauthenticated"}}`。
     */
    fun isSessionDeadCode(code: Long?): Boolean {
        if (code == null) return false
        if (code == BohrConstants.CODE_SIGNIN_4100403) return true
        if (code == 401L) return true
        return code in 4010..4019
    }

    /** 业务码是否表示额度不足（402x 段）。 */
    fun isQuotaCode(code: Long?): Boolean = code != null && code in 4020..4029

    /** 分类：返回 [ErrorKind] 与给用户看的一句话。 */
    fun classify(status: Int, body: String): Pair<ErrorKind, String> {
        val code = codeOf(body)
        val message = messageOf(body)
        val text = (message + " " + body).lowercase()

        if (isSessionDeadCode(code) || SESSION_DEAD_MARKERS.any { text.contains(it) }) {
            return ErrorKind.SESSION_DEAD to "玻尔登录态已失效，需要重新登录"
        }
        if (isQuotaCode(code) || QUOTA_MARKERS.any { text.contains(it) }) {
            return ErrorKind.QUOTA to "玻尔光子不足，去官网签到或换账号"
        }
        if (code != null && code in 4290..4299 || RATE_MARKERS.any { text.contains(it) }) {
            return ErrorKind.SOFT_RATE to message.ifEmpty { "玻尔请求过于频繁，已被限流" }
        }
        if (code != null && code in 4030..4039 || status == 403 || PERMISSION_MARKERS.any { text.contains(it) }) {
            return ErrorKind.CLIENT to message.ifEmpty { "玻尔拒绝访问（HTTP 403，可能是模型未授权）" }
        }
        if (status == 401) {
            return ErrorKind.SESSION_DEAD to "玻尔登录态已失效，需要重新登录"
        }
        if (code != null && code in 4040..4049 || status == 404 || NOT_FOUND_MARKERS.any { text.contains(it) }) {
            return ErrorKind.NOT_FOUND to message.ifEmpty { "玻尔接口或模型不存在（HTTP 404）" }
        }
        if (status == 429) {
            return ErrorKind.SOFT_RATE to message.ifEmpty { "请求过于频繁，已被上游限流" }
        }
        if (status == 402) {
            return ErrorKind.QUOTA to message.ifEmpty { "玻尔光子已耗尽" }
        }
        if (status in 500..599) {
            return ErrorKind.SERVER to message.ifEmpty { "玻尔上游服务异常（HTTP $status）" }
        }
        return ErrorKind.CLIENT to message.ifEmpty { "玻尔拒绝了本次请求（HTTP $status）" }
    }

    /** 从响应体取可读消息。 */
    fun messageOf(body: String): String {
        if (body.isEmpty()) return ""
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return body.trim().take(200)
        val err = obj.objOrNull("error")
        if (err != null) {
            val m = err.str("message")
            if (m.isNotEmpty()) return m
            if (err.get("error") != null && err.get("error")!!.isJsonPrimitive) {
                val m2 = err.str("error")
                if (m2.isNotEmpty()) return m2
            }
        }
        for (key in listOf("message", "msg", "error_description")) {
            val value = obj.str(key)
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    /** HTTP 状态码 → 对外的 HTTP 状态码（业务码优先）。 */
    fun httpStatusOf(status: Int, kind: ErrorKind): Int = when (kind) {
        ErrorKind.SESSION_DEAD -> 401
        ErrorKind.QUOTA -> 402
        ErrorKind.SOFT_RATE -> 429
        ErrorKind.NOT_FOUND -> 404
        ErrorKind.SERVER -> 502
        ErrorKind.NETWORK -> 502
        else -> if (status in 400..499) status else 400
    }
}
