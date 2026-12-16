package dev.aigw.core.provider.bohr

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ACTION_TASKS
import dev.aigw.core.provider.AggregatedChatCall
import dev.aigw.core.provider.AuthKind
import dev.aigw.core.provider.ChatCall
import dev.aigw.core.provider.CreditInfo
import dev.aigw.core.provider.CreditUnit
import dev.aigw.core.provider.ErrorKind
import dev.aigw.core.provider.FailedChatCall
import dev.aigw.core.provider.OpenAiSseAggregator
import dev.aigw.core.provider.Provider
import dev.aigw.core.provider.ProviderAccount
import dev.aigw.core.provider.ProviderActionResult
import dev.aigw.core.provider.ProviderCapability
import dev.aigw.core.provider.ProviderHooks
import dev.aigw.core.provider.ProviderModel
import dev.aigw.core.provider.ProviderModelCatalogView
import dev.aigw.core.provider.ProviderTask
import dev.aigw.core.provider.ProviderTaskListView
import dev.aigw.core.provider.StreamFailureChatCall
import dev.aigw.core.provider.StreamingChatCall
import dev.aigw.core.provider.UpstreamError
import dev.aigw.core.provider.isStreamingBody
import dev.aigw.core.provider.requestedModelOf
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.boolOrNull
import dev.aigw.core.util.longOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.charset.StandardCharsets

/**
 * 玻尔·科学空间（Bohrium）通道。
 *
 * 移植自 magpie-bohr（baijiu666）与 magpie-plugin-bohrium（sudojia）两个开源插件。
 *
 * 关键点：
 * - 对话走模型网关 [BohrConstants.GATEWAY_BASE]，**OpenAI 兼容**，认证 `Bearer cpa_...`；
 * - 额度 = 光子：读 bohrapi `/account/user/integral` 的 balance（兜底门户 overview.balances.photon），
 *   再退套餐口径；
 * - 签到 = 社区每日任务 [BohrConstants.PATH_DAILY_TASKS]（5 类体验链路）；
 * - 任务 = [BohrTasks] 的每日任务列表 + 单项执行 + 一键完成。
 */
class BohrProvider(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val hooks: ProviderHooks = ProviderHooks(),
    private val endpoints: BohrEndpoints = BohrEndpoints(),
) : Provider {

    private val http = BohrHttp(endpoints)
    private val tasks = BohrTasks(http, log = { msg -> hooks.onLog(msg) })

    override val id: String = ID
    override val displayName: String = "玻尔"
    override val authKind: AuthKind = AuthKind.NONE
    override val capabilities: Set<ProviderCapability> =
        setOf(
            ProviderCapability.CREDIT_REFRESH,
            ProviderCapability.CHECKIN,
            ProviderCapability.TASKS,
        )

    // ------------------------------------------------------------------ 模型

    override fun listModels(account: ProviderAccount?): ProviderModelCatalogView {
        if (account == null) {
            return ProviderModelCatalogView(models = emptyList(), fromFallback = false, error = "")
        }
        val parsed = parseOrNull(account)
            ?: return ProviderModelCatalogView(models = emptyList(), fromFallback = false, error = "账号凭证无法解析")
        if (!parsed.hasKey()) {
            return ProviderModelCatalogView(
                models = emptyList(), fromFallback = false,
                error = "缺少模型网关 Key（请重新网页登录）",
            )
        }
        val res = http.gateway("/models", parsed.accessKey, "GET")
        if (!res.isOk) {
            return ProviderModelCatalogView(
                models = emptyList(), fromFallback = false,
                error = BohrErrors.messageOf(res.body).ifEmpty { "HTTP ${res.status}" },
            )
        }
        // 倍率：sigma 模型目录的 presentation.usageMultiplier（玻尔 App 里显示的倍率）。
        // 按「归一化名字」建索引，因为两边的 id 写法可能不完全一致（大小写/连字符）。
        val rates = multiplierMap(parsed.brmToken)
        val out = ArrayList<ProviderModel>()
        runCatching {
            val obj = JsonParser.parseString(res.body).asJsonObject
            val arr = obj.arrayOrNull("data")
            if (arr != null) {
                for (el in arr) {
                    val m = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val mid = m.str("id")
                    if (mid.isEmpty()) continue
                    val name = m.str("name").ifEmpty { mid }
                    val mult = rates[normalize(mid)] ?: rates[normalize(name)]
                    out.add(
                        ProviderModel(
                            id = mid,
                            name = name,
                            contextWindow = m.longOrNull("context_length") ?: 0L,
                            extra = if (mult != null) mapOf("rate" to formatMultiplier(mult) + "×") else emptyMap(),
                        ),
                    )
                }
            }
        }
        return ProviderModelCatalogView(
            models = out, fromFallback = false,
            error = if (out.isEmpty()) "网关返回了空的模型列表" else "",
        )
    }

    /**
     * 倍率表：sigma 模型目录的 `presentation.usageMultiplier`（玻尔 App 显示的倍率）。
     *
     * 按「归一化名字」建索引（去非字母数字 + 小写），两边的 id 写法可能略有差异。
     * 拿不到返回空表——**绝不编数字**（RateBook 的约定：没有就不显示）。
     */
    private fun multiplierMap(brmToken: String): Map<String, Double> {
        if (brmToken.isEmpty()) return emptyMap()
        val out = HashMap<String, Double>()
        runCatching {
            val r = http.www(BohrConstants.PATH_SIGMA_MODELS, brmToken, "GET")
            if (!r.isOk) return@runCatching
            val obj = JsonParser.parseString(r.body).asJsonObject
            val rows = obj.arrayOrNull("data") ?: return@runCatching
            for (el in rows) {
                val row = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val pres = row.objOrNull("presentation")
                if (pres != null && pres.boolOrNull("visible") == false) continue
                val mult = pres?.get("usageMultiplier")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asDouble }.getOrNull() } ?: continue
                if (!mult.isFinite() || mult <= 0) continue
                val keys = listOf(
                    row.str("id"),
                    pres?.str("name").orEmpty(),
                    row.str("name"),
                )
                for (k in keys) {
                    val n = normalize(k)
                    if (n.isNotEmpty()) out[n] = mult
                }
            }
        }
        return out
    }

    /** 归一化名字：小写 + 只保留字母数字（对齐 magpie 的 normalize）。 */
    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[^a-z0-9]"), "")

    /** 倍率显示：0.11 → "0.11"，1.0 → "1"。 */
    private fun formatMultiplier(v: Double): String {
        if (v == Math.floor(v) && !v.isInfinite()) return v.toLong().toString()
        return java.math.BigDecimal(v).setScale(4, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
    }

    override fun resolveModel(requested: String): String {
        val model = requested.trim()
        if (model.isEmpty()) return BohrConstants.FALLBACK_MODEL
        val prefix = "$ID/"
        val stripped = if (model.startsWith(prefix, ignoreCase = true)) {
            model.substring(prefix.length).trim()
        } else {
            model
        }
        return stripped.ifEmpty { BohrConstants.FALLBACK_MODEL }
    }

    override fun hosts(): List<String> = listOf("bohrium.com", "bohrium.dp.tech", "dp.tech")

    // ------------------------------------------------------------------ 对话

    override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall {
        val parsed = parseOrNull(account) ?: return FailedChatCall(401, "玻尔账号凭证无法解析")
        if (!parsed.hasKey() && parsed.hasSession()) {
            // 有登录 token 没 Key：用门户重新取/建一把
            val fresh = ensureGatewayKey(parsed.brmToken)
            if (fresh.isNotEmpty()) {
                val updated = parsed.copy(accessKey = fresh)
                hooks.onAccountUpdated(account.copySecret(updated))
                return openChatWithKey(account, updated, openAiBody)
            }
        }
        if (!parsed.hasKey()) {
            return FailedChatCall(401, "玻尔缺少模型网关 Key，请重新网页登录或粘贴 cpa_ Key")
        }
        return openChatWithKey(account, parsed, openAiBody)
    }

    private fun openChatWithKey(
        account: ProviderAccount,
        parsed: BohrAccount,
        openAiBody: String,
    ): ChatCall {
        val model = resolveModel(requestedModelOf(openAiBody))
        val streaming = isStreamingBody(openAiBody)
        var result = http.openChat(parsed.accessKey, openAiBody, streaming)

        // 401：Key 失效 → 用 brmToken 重新取一把 Key 重试一次
        if (result.status == 401 && parsed.hasSession()) {
            result.close()
            val fresh = ensureGatewayKey(parsed.brmToken)
            if (fresh.isNotEmpty()) {
                hooks.onAccountUpdated(account.copySecret(parsed.copy(accessKey = fresh)))
                result = http.openChat(fresh, openAiBody, streaming)
            } else {
                return FailedChatCall(401, "玻尔登录态/Key 已失效，需要重新登录")
            }
        }

        if (!result.isOk) {
            val (kind, message) = BohrErrors.classify(result.status, result.errorBody)
            hooks.onLog("玻尔对话失败（HTTP ${result.status}，$kind）：${result.errorBody.take(300)}")
            result.close()
            if (kind == ErrorKind.SESSION_DEAD) {
                hooks.onAccountError(id, account.uid, UpstreamError(kind, message))
            }
            return FailedChatCall(BohrErrors.httpStatusOf(result.status, kind), result.errorBody)
        }

        val stream = result.stream ?: run {
            result.close()
            return FailedChatCall(502, "上游没有返回响应体")
        }
        val probe = stream.peekHead()
        if (!probe.isSse) {
            val text = runCatching {
                probe.stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            }.getOrDefault("")
            result.close()
            if (text.isBlank()) return FailedChatCall(502, "上游返回了空响应体")
            if (BohrErrors.isSessionDeadCode(BohrErrors.codeOf(text))) {
                val (kind, message) = BohrErrors.classify(200, text)
                hooks.onAccountError(id, account.uid, UpstreamError(kind, message))
                return StreamFailureChatCall(BohrErrors.httpStatusOf(200, kind), UpstreamError(kind, message))
            }
            return AggregatedChatCall(200, text)
        }

        val full = probe.stream
        if (streaming) {
            return StreamingChatCall(200, full) { result.close() }
        }
        val aggregated = try {
            OpenAiSseAggregator.aggregate(full, model)
        } catch (e: Exception) {
            result.close()
            return FailedChatCall(502, "聚合流式响应失败：${e.message}")
        }
        result.close()
        return AggregatedChatCall(200, aggregated)
    }

    override fun classify(status: Int, body: String): UpstreamError {
        val (kind, message) = BohrErrors.classify(status, body)
        return UpstreamError(kind, message, BohrErrors.codeOf(body) ?: 0L)
    }

    // ------------------------------------------------------------------ 额度

    /**
     * 光子 = 额度。
     *
     * 优先读真正的光子余额：
     * 1. bohrapi `/account/user/integral` 的 balance（sudojia 口径，最准）
     * 2. 门户 `/portal-api/overview` 的 balances.photon
     * 3. 平台 quota/info（套餐口径 quotaTotal - quotaAvailable / total / extraTotal）
     */
    override fun creditInfo(account: ProviderAccount): CreditInfo? {
        val parsed = parseOrNull(account) ?: return null
        if (!parsed.hasSession()) {
            return CreditInfo(
                balance = 0, known = false,
                detail = "纯 API Key 登录读不到光子（需网页登录）",
                unit = CreditUnit.CREDITS,
            )
        }
        val token = parsed.brmToken
        var photon: Long? = null
        var source = ""
        var plan = ""
        var planDetail = ""

        // 1) bohrapi integral
        runCatching {
            val r = http.www(BohrConstants.PATH_INTEGRAL, token, "GET")
            if (r.isOk) {
                val obj = JsonParser.parseString(r.body).asJsonObject
                val src = obj.objOrNull("data") ?: obj
                val bal = src.get("balance")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asDouble }.getOrNull() }
                if (bal != null && bal >= 0) {
                    photon = Math.round(bal)
                    source = "integral"
                }
            }
        }
        // 2) 门户 overview
        runCatching {
            val r = http.portal(BohrConstants.PATH_OVERVIEW, token, "GET")
            if (r.isOk) {
                val obj = JsonParser.parseString(r.body).asJsonObject
                val src = obj.objOrNull("data") ?: obj
                if (photon == null) {
                    val p = src.objOrNull("balances")?.get("photon")
                        ?.takeIf { it.isJsonPrimitive }
                        ?.let { runCatching { it.asDouble }.getOrNull() }
                    if (p != null && p >= 0) {
                        photon = Math.round(p)
                        source = "portal"
                    }
                }
            }
        }
        // 3) 平台配额 / 会员
        runCatching {
            val r = http.platform(BohrConstants.PATH_QUOTA, token, "GET")
            if (r.isOk) {
                val obj = JsonParser.parseString(r.body).asJsonObject
                val src = obj.objOrNull("data") ?: obj
                val quotaTotal = src.get("quotaTotal")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asDouble }.getOrNull() } ?: -1.0
                val quotaAvail = src.get("quotaAvailable")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asDouble }.getOrNull() } ?: -1.0
                val extra = src.get("extraTotal")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asDouble }.getOrNull() } ?: -1.0
                val total = src.get("total")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asDouble }.getOrNull() } ?: -1.0
                if (photon == null) {
                    photon = when {
                        quotaTotal > 0 && quotaAvail >= 0 -> Math.round(maxOf(0.0, quotaTotal - quotaAvail))
                        total >= 0 -> Math.round(total)
                        extra >= 0 -> Math.round(extra)
                        else -> null
                    }
                    if (photon != null) source = "quota"
                }
                val sb = StringBuilder()
                if (quotaTotal > 0) {
                    sb.append("本月套餐 ").append(
                        Math.round(maxOf(0.0, quotaTotal - maxOf(0.0, quotaAvail))),
                    )
                }
                if (extra > 0) {
                    if (sb.isNotEmpty()) sb.append(" · ")
                    sb.append("额外光子 ").append(Math.round(extra))
                }
                planDetail = sb.toString()
            }
        }
        runCatching {
            val r = http.platform(BohrConstants.PATH_MEMBERSHIP, token, "GET")
            if (r.isOk) {
                val obj = JsonParser.parseString(r.body).asJsonObject
                val src = obj.objOrNull("data") ?: obj
                plan = src.str("level")
            }
        }.onFailure { }
        if (plan.isEmpty()) {
            runCatching {
                val r = http.platform(BohrConstants.PATH_MEMBERSHIP, token, "GET")
            }
        }
        // 会员等级也可能在 portal overview
        if (plan.isEmpty()) {
            runCatching {
                val r = http.portal(BohrConstants.PATH_OVERVIEW, token, "GET")
                if (r.isOk) {
                    val obj = JsonParser.parseString(r.body).asJsonObject
                    val src = obj.objOrNull("data") ?: obj
                    plan = src.str("membership").ifEmpty { src.str("plan") }
                }
            }
        }
        // 邀请进度
        var inviteText = ""
        runCatching {
            val r = http.platform(BohrConstants.PATH_INVITE_DETAIL, token, "GET")
            if (r.isOk) {
                val obj = JsonParser.parseString(r.body).asJsonObject
                val inv = obj.objOrNull("data") ?: obj
                val invited = maxOf(
                    inv.longOrNull("invitedCount") ?: 0L,
                    inv.longOrNull("inviterInvitedCount") ?: 0L,
                )
                val cap = inv.longOrNull("maxInvites") ?: 0L
                val inv2 = inv.objOrNull("invitee")
                if (invited > 0 || inv2 != null) {
                    val sb = StringBuilder("邀请 ")
                    if (invited > 0) sb.append(invited).append(if (cap > 0) "/$cap" else "")
                    if (inv2 != null) {
                        val cc = inv2.longOrNull("completedCount") ?: 0L
                        val need = inv2.longOrNull("needCount") ?: 6L
                        sb.append("（进度 ").append(cc).append("/").append(need).append("）")
                    }
                    inviteText = sb.toString()
                }
            }
        }
        if (photon == null) {
            return CreditInfo(
                balance = 0, known = false,
                detail = "读不到光子余额（token 可能已过期）",
                unit = CreditUnit.CREDITS,
            )
        }
        val detail = listOf(plan, planDetail, inviteText)
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
        return CreditInfo(
            balance = photon,
            known = true,
            detail = detail,
            unit = CreditUnit.CREDITS,
        )
    }

    // ------------------------------------------------------------------ 动作（签到 / 任务）

    override fun performAction(
        account: ProviderAccount,
        action: String,
        payload: JsonObject,
    ): ProviderActionResult = when (action) {
        ACTION_CHECKIN -> checkin(account)
        ACTION_TASKS -> tasksAction(account, payload)
        else -> ProviderActionResult.unsupported(action)
    }

    override fun supportsAction(account: ProviderAccount, action: String): Boolean {
        val parsed = parseOrNull(account) ?: return false
        // 纯 Key 账号没有 brmToken：签到/任务都做不了（上游限制）
        return parsed.hasSession()
    }

    private fun checkin(account: ProviderAccount): ProviderActionResult {
        val parsed = parseOrNull(account) ?: return ProviderActionResult.failure("账号凭证无法解析")
        if (!parsed.hasSession()) {
            return ProviderActionResult.failure("纯 API Key 账号读不到每日任务（需网页登录）")
        }
        return try {
            val msg = tasks.checkin(parsed.brmToken)
            if (msg.contains("失败")) ProviderActionResult.failure(msg)
            else ProviderActionResult.success(msg)
        } catch (e: Exception) {
            ProviderActionResult.failure(e.message ?: "签到失败")
        }
    }

    private fun tasksAction(account: ProviderAccount, payload: JsonObject): ProviderActionResult {
        val parsed = parseOrNull(account) ?: return ProviderActionResult.failure("账号凭证无法解析")
        if (!parsed.hasSession()) {
            return ProviderActionResult.failure("纯 API Key 账号读不到每日任务（需网页登录）")
        }
        val taskKey = payload.str("taskKey")
        return try {
            if (taskKey.isEmpty()) {
                val msg = tasks.completeAllTasks(parsed.brmToken)
                ProviderActionResult.success(msg)
            } else {
                val err = tasks.runOneTask(parsed.brmToken, taskKey)
                if (err == null) ProviderActionResult.success("已提交")
                else ProviderActionResult.failure(err)
            }
        } catch (e: Exception) {
            ProviderActionResult.failure(e.message ?: "任务执行失败")
        }
    }

    /** 任务列表（供 UI 的「任务」按钮展示）。 */
    override fun taskList(account: ProviderAccount): ProviderTaskListView? {
        val parsed = parseOrNull(account) ?: return null
        if (!parsed.hasSession()) {
            return ProviderTaskListView(
                tasks = emptyList(), inPeriod = null,
                error = "纯 API Key 账号读不到每日任务（需网页登录）",
            )
        }
        return try {
            val list = tasks.listDailyTasks(parsed.brmToken)
            val out = list.map { t ->
                val taskKey = t.str("taskKey")
                val status = tasks.statusOf(t)
                val completed = status == 1
                val reward = t.longOrNull("rewardAmount") ?: 0L
                ProviderTask(
                    code = taskKey,
                    title = tasks.labelOf(taskKey),
                    description = "",
                    current = if (completed) 1 else 0,
                    target = 1,
                    status = when (status) {
                        1 -> "completed"
                        -1 -> "claimable"
                        else -> "pending"
                    },
                    locked = false,
                    claimed = completed,
                    rewardCredit = reward,
                )
            }
            ProviderTaskListView(tasks = out, inPeriod = true, error = "")
        } catch (e: Exception) {
            ProviderTaskListView(tasks = emptyList(), inPeriod = null, error = e.message ?: "任务列表拉取失败")
        }
    }

    // ------------------------------------------------------------------ 凭证

    private fun ensureGatewayKey(brmToken: String): String {
        if (brmToken.isEmpty()) return ""
        return runCatching {
            // 1) 门户列 Key，找 name=magpie 的；没有就用第一把
            val list = http.portal(BohrConstants.PATH_KEYS, brmToken, "GET")
            var keyId = ""
            if (list.isOk) {
                val obj = JsonParser.parseString(list.body).asJsonObject
                val arr = obj.arrayOrNull("data")
                if (arr != null) {
                    val ids = ArrayList<Pair<String, String>>()
                    for (el in arr) {
                        val k = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val id = k.str("id")
                        if (id.isNotEmpty()) ids.add(id to k.str("name"))
                    }
                    keyId = (ids.firstOrNull { it.second == BohrConstants.KEY_NAME } ?: ids.firstOrNull())?.first.orEmpty()
                }
            }
            if (keyId.isNotEmpty()) {
                val reveal = http.portal("${BohrConstants.PATH_KEYS}/$keyId/reveal", brmToken, "POST", "{}")
                if (reveal.isOk) {
                    val key = runCatching {
                        JsonParser.parseString(reveal.body).asJsonObject.str("key")
                    }.getOrDefault("")
                    if (key.isNotEmpty() && http.gateway("/models", key, "GET").isOk) {
                        return key
                    }
                }
            }
            // 2) 新建（带 payg_agreements）
            var agreements = JsonArray()
            runCatching {
                val cfg = http.portal(BohrConstants.PATH_PORTAL_CONFIG, brmToken, "GET")
                if (cfg.isOk) {
                    val arr = JsonParser.parseString(cfg.body).asJsonObject.arrayOrNull("payg_agreements")
                    if (arr != null) {
                        for (el in arr) {
                            val a = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            agreements.add(JsonObject().apply {
                                addProperty("key", a.str("key"))
                                addProperty("version", a.str("version"))
                            })
                        }
                    }
                }
            }
            val body = JsonObject().apply {
                addProperty("name", BohrConstants.KEY_NAME)
                addProperty("payment_method", "photon_only")
                add("agreements", agreements)
            }
            val created = http.portal(BohrConstants.PATH_KEYS, brmToken, "POST", body.toString())
            if (!created.isOk) return ""
            val key = runCatching {
                JsonParser.parseString(created.body).asJsonObject.str("key")
            }.getOrDefault("")
            if (key.isEmpty()) "" else key
        }.getOrDefault("")
    }

    // ------------------------------------------------------------------ 导入 / 建号

    /**
     * 粘贴导入：接受 cpa_ Key、brmToken（JWT）、含 brmToken 的 cookie 串或 JSON。
     *
     * 规则：
     * - 有 brmToken → 门户读账户 + 自动取/建网关 Key；
     * - 只有 cpa_ Key → 验活后建号（能对话，读不到光子与任务）。
     */
    override fun importCredentials(raw: String): ProviderAccount? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val token = extractBrmToken(text)
        if (token.isNotEmpty()) {
            val acc = accountOfToken(token) ?: throw IllegalStateException(
                "brmToken 无效或已过期（门户读不到账户信息），请重新网页登录",
            )
            return acc
        }
        val key = extractGatewayKey(text)
        if (key.isNotEmpty()) {
            if (!http.gateway("/models", key, "GET").isOk) {
                throw IllegalStateException("模型网关 Key 校验失败（GET /models 没通过）")
            }
            val shortId = key.take(12)
            val acct = BohrAccount(
                uid = shortId,
                accessKey = key,
                brmToken = "",
                nickname = shortId,
                createdAtMillis = nowMillis(),
            )
            return ProviderAccount(id, acct.uid, acct.nickname, acct.toSecret())
        }
        throw IllegalStateException(
            "无法识别凭证：需要 cpa_ 开头的模型网关 Key、brmToken，或含 brmToken 的 cookie",
        )
    }

    /** 用 brmToken 建号：门户读账户 → 自动取/建网关 Key。 */
    fun accountOfToken(token: String): ProviderAccount? {
        val r = http.portal(BohrConstants.PATH_OVERVIEW, token, "GET")
        if (!r.isOk) return null
        val obj = runCatching { JsonParser.parseString(r.body).asJsonObject }.getOrNull() ?: return null
        val src = obj.objOrNull("data") ?: obj
        val uid = src.str("user_id")
        if (uid.isEmpty()) return null
        val nick = src.str("nickname").ifEmpty { uid }
        val key = ensureGatewayKey(token)
        if (key.isEmpty()) {
            throw IllegalStateException("模型网关 Key 创建/读取失败（门户接口没返回可用 Key）")
        }
        val acct = BohrAccount(
            uid = uid,
            accessKey = key,
            brmToken = token,
            nickname = nick,
            createdAtMillis = nowMillis(),
        )
        return ProviderAccount(id, acct.uid, acct.nickname, acct.toSecret())
    }

    // ------------------------------------------------------------------ 内部

    private fun parseOrNull(account: ProviderAccount): BohrAccount? =
        runCatching { BohrAccount.parse(account.secret) }.getOrNull()

    private fun ProviderAccount.copySecret(account: BohrAccount): ProviderAccount =
        ProviderAccount(providerId, account.uid.ifEmpty { uid }, account.nickname, account.toSecret())

    private class PeekedStream(val stream: InputStream, val isSse: Boolean)

    private fun InputStream.peekHead(): PeekedStream {
        val head = ByteArray(64)
        val n = runCatching { read(head) }.getOrDefault(-1)
        if (n <= 0) return PeekedStream(this, false)
        val text = String(head, 0, n, StandardCharsets.UTF_8)
        val sse = text.startsWith("data:") || text.startsWith(":") || text.contains("event:") ||
            text.startsWith("id:") || text.contains("\ndata:")
        return PeekedStream(SequenceInputStream(ByteArrayInputStream(head, 0, n), this), sse)
    }

    companion object {
        const val ID = "bohr"

        /**
         * 用 brmToken 去门户查 uid（只读账户，不建 Key）——登录页的重复账号闸门用。
         * 查不到（token 无效/未登录）返回空串。
         */
        fun extractUidByPortal(token: String): String {
            if (token.isEmpty()) return ""
            return try {
                val http = BohrHttp()
                val r = http.portal(BohrConstants.PATH_OVERVIEW, token, "GET")
                if (!r.isOk) return ""
                val obj = JsonParser.parseString(r.body).asJsonObject
                val src = obj.objOrNull("data") ?: obj
                src.str("user_id")
            } catch (_: Exception) {
                ""
            }
        }

        /** 从粘贴文本里抽 brmToken（cookie 串 / JWT / JSON 都认）。 */
        fun extractBrmToken(raw: String): String {
            val text = raw.trim()
            if (text.isEmpty()) return ""
            if (text.startsWith("{")) {
                val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                if (obj != null) {
                    for (k in listOf("refresh", "brmToken", "token", "access_token")) {
                        val v = obj.str(k)
                        if (v.isNotEmpty()) return v
                    }
                }
                return ""
            }
            val cookie = text.replaceFirst(Regex("(?i)^cookie\\s*:\\s*"), "")
            for (part in cookie.split(';')) {
                val p = part.trim()
                if (p.startsWith("${BohrConstants.TOKEN_COOKIE}=")) {
                    return p.substring(BohrConstants.TOKEN_COOKIE.length + 1).trim()
                }
            }
            return if (text.matches(Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))) text else ""
        }

        /** 从粘贴文本里抽 cpa_ Key。 */
        fun extractGatewayKey(raw: String): String {
            val m = Regex("\\b(cpa_[A-Za-z0-9_-]{8,})\\b").find(raw)
            if (m != null) return m.groupValues[1]
            val t = raw.trim()
            return if (t.startsWith(BohrConstants.KEY_PREFIX)) t else ""
        }
    }
}
