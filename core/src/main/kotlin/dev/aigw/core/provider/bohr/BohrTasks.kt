package dev.aigw.core.provider.bohr

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.arrayOrNull
import dev.aigw.core.util.boolOrNull
import dev.aigw.core.util.longOrNull
import dev.aigw.core.util.objOrNull
import dev.aigw.core.util.str
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * 玻尔·科学空间的「每日任务」（= 签到）+ 新手任务 + 光子领取。
 *
 * 每日任务不是点一下就完：要真的去触发对应产品的体验链路（对话 / 文献阅读 / 写作），
 * 服务端才会计入完成 —— 做法对齐 sudojia/magpie-plugin-bohrium：
 *
 * 1. 读每日任务列表 `club /api/plaza/tasks`（只算 publisher=bohrium-user-community）；
 * 2. 有待领取（status=-1）的先 `POST /api/plaza/tasks/claim`；
 * 3. 对每个未完成的任务，按 taskKey 触发对应体验：
 *    - web / client / app / writing：`sb-cloud /api/v1/chat` 发起一次对话
 *    - literature：建文件夹 → 上传最小 PDF → 提交 → 建阅读条目 → 等解析就绪 → 带 entryId 提问
 *    然后 `POST /api/v1/query-events` 上报 task_key；
 * 4. 轮询任务状态（最多 5 次 × 1.2s），如实回报「已完成 x/y」。
 *
 * 身份（userId/orgId）直接从 brmToken（JWT）的 payload 里解。
 */
internal class BohrTasks(
    private val http: BohrHttp,
    private val log: (String) -> Unit = {},
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {

    /** 从 brmToken 的 JWT payload 取 userId / orgId；取不到返回 null。 */
    fun jwtIdentity(token: String): Pair<Long, Long>? {
        return try {
            val t = token.replaceFirst(Regex("(?i)^Bearer\\s+"), "")
            val parts = t.split('.')
            if (parts.size < 2) return null
            val raw = Base64.getUrlDecoder().decode(parts[1])
            val payload = JsonParser.parseString(String(raw, StandardCharsets.UTF_8)).asJsonObject
            val identity = payload.objOrNull("identity") ?: payload
            val userId = identity.get("userId")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asLong }.getOrNull() }
                ?: identity.get("bizUserId")?.takeIf { it.isJsonPrimitive }
                    ?.let { runCatching { it.asLong }.getOrNull() }
                ?: 0L
            val orgId = identity.get("orgId")?.takeIf { it.isJsonPrimitive }
                ?.let { runCatching { it.asLong }.getOrNull() } ?: 0L
            if (userId <= 0 || orgId <= 0) null else (userId to orgId)
        } catch (_: Exception) {
            null
        }
    }

    /** 每日任务列表（只含玻尔社区发布的）。 */
    fun listDailyTasks(brmToken: String): List<JsonObject> {
        val res = http.club(BohrConstants.PATH_DAILY_TASKS, brmToken, "GET")
        if (!res.isOk) return emptyList()
        val root = runCatching { JsonParser.parseString(res.body).asJsonObject }.getOrNull()
            ?: return emptyList()
        val data = root.objOrNull("data") ?: root
        val list = data.arrayOrNull("list") ?: return emptyList()
        return list.mapNotNull { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            if (o.str("publisher") == BohrConstants.DAILY_PUBLISHER) o else null
        }
    }

    fun claimDailyTasks(brmToken: String): Boolean {
        val body = JsonObject().apply { addProperty("publisher", BohrConstants.DAILY_PUBLISHER) }
        return http.club(BohrConstants.PATH_DAILY_CLAIM, brmToken, "POST", body.toString()).isOk
    }

    /** 任务状态：-1 可领 / 0 待完成 / 1 已完成。 */
    fun statusOf(task: JsonObject): Int {
        val v = task.get("status")
        if (v != null && v.isJsonPrimitive) {
            return runCatching { v.asInt }.getOrDefault(1)
        }
        return 1
    }

    fun labelOf(taskKey: String): String =
        BohrConstants.DAILY_TASK_LABELS[taskKey] ?: taskKey

    /** 签到（每日任务）入口。返回给用户看的一句话。 */
    fun checkin(brmToken: String): String {
        var list = listDailyTasks(brmToken)
        if (list.isEmpty()) {
            return "当前没有可用的每日任务（活动未开启或不在白名单）"
        }
        val total = list.size
        var done = list.count { statusOf(it) == 1 }
        if (done == total) {
            return "今日每日任务已全部完成"
        }
        val claimable = list.count { statusOf(it) == -1 }
        if (claimable > 0 && !claimDailyTasks(brmToken)) {
            return "领取每日任务失败"
        }
        val identity = jwtIdentity(brmToken)
        val pending = list.filter { statusOf(it) != 1 }
        var attempted = false
        if (identity != null) {
            val seen = HashSet<String>()
            for (t in pending) {
                val taskKey = t.str("taskKey")
                if (taskKey.isEmpty() || !seen.add(taskKey)) continue
                val kind = BohrConstants.DAILY_TASK_KEYS.entries
                    .firstOrNull { it.value == taskKey }?.key ?: continue
                attempted = true
                val err = completeDailyTask(kind, brmToken, identity)
                if (err != null) {
                    log("玻尔每日任务「$taskKey」自动完成：$err")
                }
            }
        }
        if (attempted || claimable > 0) {
            val loops = if (attempted) 5 else 1
            for (i in 0 until loops) {
                val again = listDailyTasks(brmToken)
                if (again.isNotEmpty()) {
                    list = again
                    done = list.count { statusOf(it) == 1 }
                }
                if (done >= total) break
                if (!attempted) break
                runCatching { sleep(1200) }
            }
        }
        // 新手任务 + 收客户端注册光子（尽力而为）
        runCatching { doNoviceAndPhoton(brmToken) }
        return if (done >= total) {
            "今日每日任务 $done/$total 全部完成"
        } else if (claimable > 0) {
            "已领取今日每日任务，已完成 $done/$total"
        } else {
            "今日每日任务已完成 $done/$total"
        }
    }

    /** 单个任务执行（UI 单项按钮用）。返回 null 成功，否则失败原因。 */
    fun runOneTask(brmToken: String, taskKey: String): String? {
        val kind = BohrConstants.DAILY_TASK_KEYS.entries
            .firstOrNull { it.value == taskKey }?.key ?: return "未知任务"
        val identity = jwtIdentity(brmToken) ?: return "登录 token 缺少账号身份（userId/orgId）"
        val list = listDailyTasks(brmToken)
        val task = list.firstOrNull { it.str("taskKey") == taskKey }
        if (task != null && statusOf(task) == -1) {
            if (!claimDailyTasks(brmToken)) return "领取每日任务失败"
        }
        return completeDailyTask(kind, brmToken, identity)
    }

    /** 一键完成全部任务。返回汇总文案。 */
    fun completeAllTasks(brmToken: String): String {
        val list = listDailyTasks(brmToken)
        if (list.isEmpty()) return "当前没有可用的每日任务"
        val claimable = list.count { statusOf(it) == -1 }
        if (claimable > 0 && !claimDailyTasks(brmToken)) return "领取每日任务失败"
        val identity = jwtIdentity(brmToken)
        var done = list.count { statusOf(it) == 1 }
        if (identity != null) {
            val seen = HashSet<String>()
            for (t in list) {
                if (statusOf(t) == 1) continue
                val taskKey = t.str("taskKey")
                if (taskKey.isEmpty() || !seen.add(taskKey)) continue
                val kind = BohrConstants.DAILY_TASK_KEYS.entries
                    .firstOrNull { it.value == taskKey }?.key ?: continue
                completeDailyTask(kind, brmToken, identity)
            }
        }
        var total = list.size
        for (i in 0 until 5) {
            runCatching { sleep(1200) }
            val again = listDailyTasks(brmToken)
            if (again.isNotEmpty()) {
                total = again.size
                done = again.count { statusOf(it) == 1 }
            }
            if (done >= total) break
        }
        return "每日任务已完成 $done/$total"
    }

    /** 触发一个每日任务的真实体验链路。返回 null 成功，否则失败原因。 */
    private fun completeDailyTask(kind: String, token: String, identity: Pair<Long, Long>): String? {
        val taskKey = BohrConstants.DAILY_TASK_KEYS[kind] ?: return "未知任务"
        if (kind == "literature") {
            val entryId = createReadingEntry(token)
                ?: return "文献阅读：创建/上传/解析失败"
            val chat = brainCloudChat(token, "这篇论文的核心结论是什么？", "web", entryId)
                ?: return "文献阅读提问失败"
            return reportQueryEvent(token, identity, chat, taskKey)
        }
        val cfg: Pair<String, String> = when (kind) {
            "web" -> "web" to "请简述钙钛矿太阳能电池稳定性的关键影响因素。"
            "client" -> "desktop" to "请简述固态电解质界面稳定性的关键影响因素。"
            "writing" -> "web" to "请帮我写一段关于固态电解质界面稳定性的综述引言，约200字。"
            "app" -> "app" to "请简述钙钛矿太阳能电池稳定性的关键影响因素。"
            else -> return "暂不支持自动完成"
        }
        val queryId = brainCloudChat(token, cfg.second, cfg.first, "")
            ?: return "对话触发失败"
        return reportQueryEvent(token, identity, queryId, taskKey)
    }

    /** 发起一次对话，返回 queryId（workflowId）；失败返回 null。 */
    private fun brainCloudChat(
        token: String,
        prompt: String,
        appId: String,
        readerEntryId: String,
    ): String? {
        return try {
            val queryId = UUID.randomUUID().toString()
            val body = JsonObject().apply {
                addProperty("text", prompt)
                addProperty("clientTimeZone", "Asia/Shanghai")
                addProperty("distributionAppId", appId)
                addProperty("queryId", queryId)
                addProperty("invocationRequestId", UUID.randomUUID().toString())
                addProperty("modelSelectionOptionId", "sigma/dspro-high")
                addProperty("reasoningEffort", "high")
                if (readerEntryId.isNotEmpty()) addProperty("readerEntryId", readerEntryId)
            }
            val res = http.sbCloud(
                BohrConstants.PATH_SB_CHAT, token, "POST", body.toString(),
            )
            if (!res.isOk) return null
            val o = JsonParser.parseString(res.body).asJsonObject
            val workflowId = o.str("workflowId")
            if (workflowId.isNotEmpty()) workflowId else queryId
        } catch (_: Exception) {
            null
        }
    }

    private fun reportQueryEvent(
        token: String,
        identity: Pair<Long, Long>,
        queryId: String,
        taskKey: String,
    ): String? {
        return try {
            val body = JsonObject().apply {
                addProperty("userId", identity.first)
                addProperty("orgId", identity.second)
                addProperty("queryId", queryId)
                addProperty("queryTime", System.currentTimeMillis() / 1000L)
                addProperty("eventKey", "${identity.first}:${identity.second}:$queryId")
                addProperty("task_key", taskKey)
            }
            val res = http.sbCloud(
                BohrConstants.PATH_SB_QUERY_EVENTS, token, "POST", body.toString(),
            )
            if (res.isOk) null else BohrErrors.messageOf(res.body).ifEmpty { "HTTP ${res.status}" }
        } catch (e: Exception) {
            e.message ?: "上报异常"
        }
    }

    /** 文献阅读流程：建文件夹→上传最小 PDF→提交→建阅读条目→等就绪。返回 entryId 或 null。 */
    private fun createReadingEntry(token: String): String? {
        return try {
            val folderBody = JsonObject().apply {
                addProperty("scene", "reader")
                addProperty("parentId", 0)
                addProperty("folderName", "文献阅读")
            }
            val folder = http.www(
                "/bohrapi/v1/literature-sage/api/v1/folder/create",
                token, "POST", folderBody.toString(),
            )
            if (!folder.isOk) return null
            val folderId = JsonParser.parseString(folder.body).asJsonObject
                .objOrNull("data")?.longOrNull("folderId") ?: return null
            if (folderId <= 0) return null

            val pdf = buildReadingPdf()
            val md5 = md5Hex(pdf)
            val fileName = "bohrium-daily-${System.currentTimeMillis()}.pdf"
            val mpPath = "/bohrapi/v1/literature-sage/api/v1/file/multipart" +
                "?scene=reader&parentId=$folderId" +
                "&fileName=${java.net.URLEncoder.encode(fileName, "UTF-8")}" +
                "&md5=$md5&size=${pdf.size}"
            val mp = http.www(mpPath, token, "GET")
            if (!mp.isOk) return null
            val mpd = JsonParser.parseString(mp.body).asJsonObject.objOrNull("data")
            var resourceId = mpd?.str("userResourceId").orEmpty()
            val uploadPath = mpd?.str("path").orEmpty()
            val host = mpd?.str("host").orEmpty().ifEmpty { "https://tiefblue.dp.tech" }
            val uploadToken = mpd?.str("token").orEmpty()
            val reuse = mpd?.boolOrNull("alreadyInFolder") == true && resourceId.isNotEmpty()
            val fileExist = mpd?.boolOrNull("fileExist") == true
            if (!reuse && uploadPath.isEmpty()) return null
            if (!reuse && !fileExist) {
                if (uploadToken.isEmpty()) return null
                val storageParam = Base64.getEncoder().encodeToString(
                    ("{\"path\":\"$uploadPath\",\"option\":{\"contentDisposition\":" +
                        "\"attachment; filename=\\\"$fileName\\\"\"}}")
                        .toByteArray(StandardCharsets.UTF_8),
                )
                val h = mapOf(
                    "Authorization" to "Bearer $uploadToken",
                    "x-storage-param" to storageParam,
                    "Content-Type" to "application/pdf",
                )
                val up = uploadBinary(host.trimEnd('/') + "/api/upload/binary", h, pdf)
                if (up != 200 && up != 201) return null
            }
            if (!reuse) {
                val sub = JsonObject().apply {
                    addProperty("scene", "reader")
                    addProperty("parentId", folderId)
                    addProperty("fileName", fileName)
                    addProperty("md5", md5)
                    addProperty("size", pdf.size)
                    addProperty("mimeType", "pdf")
                    addProperty("url", uploadPath)
                }
                val sr = http.www(
                    "/bohrapi/v1/literature-sage/api/v1/file/submit",
                    token, "POST", sub.toString(),
                )
                if (!sr.isOk) return null
                resourceId = JsonParser.parseString(sr.body).asJsonObject
                    .objOrNull("data")?.str("userResourceId").orEmpty()
                if (resourceId.isEmpty()) return null
            }
            // 建阅读条目
            val entries = JsonObject().apply {
                add("entries", JsonArray().apply {
                    add(JsonObject().apply {
                        add("source", JsonObject().apply {
                            addProperty("kind", "knowledge_base")
                            addProperty("userResourceId", resourceId)
                        })
                    })
                })
            }
            val er = http.sbCloud("/api/v1/scix/reader/entries", token, "POST", entries.toString())
            if (!er.isOk) return null
            val entryId = runCatching {
                JsonParser.parseString(er.body).asJsonObject
                    .objOrNull("data")?.arrayOrNull("results")?.get(0)?.asJsonObject
                    ?.objOrNull("entry")?.str("id").orEmpty()
            }.getOrDefault("")
            if (entryId.isEmpty()) return null
            // 等解析就绪（最多 15 次 × 1.5s）
            for (i in 0 until 15) {
                val poll = http.sbCloud(
                    "/api/v1/scix/reader/entries?entryId=" +
                        java.net.URLEncoder.encode(entryId, "UTF-8") + "&includeCover=true",
                    token, "GET",
                )
                if (poll.isOk) {
                    val status = runCatching {
                        JsonParser.parseString(poll.body).asJsonObject
                            .objOrNull("data")?.arrayOrNull("items")?.get(0)?.asJsonObject
                            ?.objOrNull("preparation")?.str("status").orEmpty()
                    }.getOrDefault("")
                    if (status == "ready") return entryId
                    if (status == "failed") return null
                }
                runCatching { sleep(1500) }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** 上传二进制（PDF）。返回 HTTP 状态码（网络失败 0）。 */
    private fun uploadBinary(url: String, headers: Map<String, String>, bytes: ByteArray): Int {
        return try {
            val conn = dev.aigw.core.util.HttpSupport.open(
                url = url,
                method = "POST",
                headers = headers,
                body = String(bytes, StandardCharsets.ISO_8859_1),
                connectTimeoutMs = BohrConstants.CONNECT_TIMEOUT_MS,
                readTimeoutMs = 60_000,
            )
            val code = conn.responseCode
            runCatching { dev.aigw.core.util.HttpSupport.readBody(conn) }
            runCatching { conn.disconnect() }
            code
        } catch (_: Exception) {
            0
        }
    }

    /** 一份最小的合法 PDF（占位文本，让文献任务有真实内容可解析）。 */
    private fun buildReadingPdf(): ByteArray {
        val content = "%PDF-1.4\n" +
            "1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n" +
            "2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n" +
            "3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]" +
            "/Contents 4 0 R/Resources<</Font<</F1 5 0 R>>>>>>endobj\n" +
            "4 0 obj<</Length 44>>stream\n" +
            "BT /F1 12 Tf 20 100 Td (Bohrium Reading) Tj ET\n" +
            "endstream endobj\n" +
            "5 0 obj<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>endobj\n" +
            "trailer<</Root 1 0 R>>\n" +
            "%%EOF\n"
        return content.toByteArray(StandardCharsets.US_ASCII)
    }

    private fun md5Hex(bytes: ByteArray): String {
        return try {
            val md = java.security.MessageDigest.getInstance("MD5")
            md.digest(bytes).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }

    /** 新手任务 + 领客户端注册光子（尽力而为，失败不抛）。 */
    private fun doNoviceAndPhoton(brmToken: String) {
        runCatching {
            val r = http.platform(BohrConstants.PATH_NOVICE_LIST, brmToken, "GET")
            if (r.isOk) {
                val tasks = runCatching {
                    JsonParser.parseString(r.body).asJsonObject
                        .objOrNull("data")?.arrayOrNull("tasks")
                }.getOrNull()
                if (tasks != null) {
                    for (el in tasks) {
                        val t = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val action = t.str("action")
                        val completed = t.boolOrNull("completed") == true
                        if (action.isNotEmpty() && !completed) {
                            val body = JsonObject().apply {
                                addProperty("action", action)
                                addProperty("scene", "novice_task_membership")
                            }
                            http.platform(
                                BohrConstants.PATH_NOVICE_DONE, brmToken, "POST", body.toString(),
                            )
                        }
                    }
                }
            }
        }
        runCatching {
            http.platform(
                BohrConstants.PATH_RECEIVE_PHOTON, brmToken, "POST",
                "{\"eventSubject\":\"client_register\"}",
            )
        }
    }
}
