package dev.aigw.core.provider.bohr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.util.long
import dev.aigw.core.util.str

/**
 * 一个玻尔·科学空间账号。
 *
 * 两个凭据：
 * - [accessKey]：模型网关 Key（`cpa_...`），对话用（OpenAI 兼容网关 Bearer）；
 * - [brmToken]：门户/平台/社区的登录 token（JWT）。没有它就读不到光子余额与每日任务
 *   （纯 API Key 登录的限制，与 magpie/sudojia 插件一致）。
 *
 * 两者都由网页登录（拿 brmToken 再通过门户自动创建/复用 Key）或粘贴导入得到。
 */
data class BohrAccount(
    val uid: String,
    /** 模型网关 Key（cpa_...）；空串表示还没拿到。 */
    val accessKey: String = "",
    /** 网页登录 token（brmToken，JWT）；纯 Key 登录时为空串。 */
    val brmToken: String = "",
    val nickname: String = "",
    val createdAtMillis: Long = 0L,
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("uid", uid)
        addProperty("accessKey", accessKey)
        addProperty("brmToken", brmToken)
        addProperty("nickname", nickname)
        addProperty("createdAt", createdAtMillis)
    }

    fun toSecret(): String = toJson().toString()

    /** 是否有可对话的凭证。 */
    fun hasKey(): Boolean = accessKey.isNotEmpty()

    /** 是否有网页登录态（能读余额/做任务）。 */
    fun hasSession(): Boolean = brmToken.isNotEmpty()

    companion object {
        fun parse(raw: String): BohrAccount {
            return fromJson(JsonParser.parseString(raw).asJsonObject)
        }

        fun fromJson(obj: JsonObject): BohrAccount = BohrAccount(
            uid = obj.str("uid"),
            accessKey = obj.str("accessKey"),
            brmToken = obj.str("brmToken"),
            nickname = obj.str("nickname"),
            createdAtMillis = obj.long("createdAt"),
        )
    }
}
