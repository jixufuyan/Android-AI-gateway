package dev.aigw.core.provider.dumate

/**
 * 百度搭子（DuMate）网页链路的端点与常量。
 *
 * 这条链路**不需要官方桌面客户端**：用浏览器登录 www.dumate.cn 得到的 cookie
 * 换一枚 1 小时有效期的 bearer token，再拿它直连云端网关的 OpenAI 兼容端点。
 * 桌面客户端那条路（本地 :8980 的 Go 后端 + `%APPDATA%\qianfan-desktop-app\auth.json`）
 * 依赖 Windows 路径，Android 上无法复现，因此这里只实现网页链路。
 */
internal object DumateConstants {

    /**
     * 网页站点（当前官方域）：cookie 换 token、积分/签到等业务接口都挂在它下面。
     *
     * **2026-12 实测：搭子官网已从 www.dumate.cn 整体迁到 dumate.baidu.com**
     * （`GET https://www.dumate.cn/app` 回 301 → `https://dumate.baidu.com/app`，
     * 前端工程 qianfan-desktop-h5 的 `bceConsoleRequest` 就打同源
     * `dumate.baidu.com/api/dumate/…`）。旧域上 `quota_overview` 已被 BFE 拆掉：
     * 回 **HTTP 200 + Content-Length: 0**（就是「额度接口200但响应体为空 /
     * 没有可识别字段」的根因），`loginBonus` 则被 BFE 拦成 403。
     */
    const val WEB_BASE = "https://dumate.baidu.com"

    /** 旧域兜底：token/get、user/info 等鉴权接口旧域仍在（回 401 而不是空体）。 */
    const val WEB_BASE_ALT = "https://www.dumate.cn"

    /** 云端模型网关：OpenAI 兼容的 `/gateway/apis/v1`。 */
    const val GATEWAY_HOST = "dumate-svc.baidu.com"
    const val GATEWAY_PREFIX = "/gateway/apis/v1"

    /** 对话端点（拼在 [GATEWAY_PREFIX] 之后）。 */
    const val PATH_CHAT_COMPLETIONS = "/chat/completions"

    /** cookie → token。 */
    const val PATH_TOKEN = "/api/dumate/app/token/get"

    /** 账号信息（验证 cookie 是否有效、取昵称与 uid）。 */
    const val PATH_USER_INFO = "/api/dumate/user/info"

    /**
     * 积分总览。参数与官方客户端（qianfan-desktop-h5 的 `ep()`）逐字对齐：
     * `?timezone=<tz>&clientType=<platform>&ignoreLoginBonus=true`。
     * `ignoreLoginBonus=true` 是官方固定带的：让读额度**不顺手触发**登录奖励弹窗，
     * 少了它部分网关版本会拒答或回空体。
     */
    const val PATH_QUOTA_OVERVIEW =
        "/api/dumate/points/quota_overview?timezone=Asia%2FShanghai&clientType=desktop&ignoreLoginBonus=true"

    /** 每日签到。 */
    const val PATH_LOGIN_BONUS = "/api/dumate/points/loginBonus"

    /** 签到状态查询（实测 2026-11-15 可用，200）。
     *
     * 返回 `result.{totalTimes, totalPoints, hasIssued, signInDays[]}`——
     * 「今天签没签」看 `hasIssued`，签到发多少分看 `totalPoints`。
     * 注意 `loginBonus/info`、`loginbonusinfo`、`signin/info` 这几个拼法都是 404。
     *
     * 2026-12-20 起 `hasIssued` 是**按端**记的（web/desktop 各查一次、各领一次），
     * `signInDays` / `totalPoints` 是账户共享的。
     */
    const val PATH_LOGIN_BONUS_INFO = "/api/dumate/points/loginBonusInfo"

    /** 双端签到的两个端：web（dumate.baidu.com，200 分）+ desktop（console，300 分）。 */
    const val END_WEB = "web"
    const val END_DESKTOP = "desktop"

    /** 网页端请求必须带这个头，缺了会被当成非浏览器来源拒绝。 */
    const val CLIENT_TYPE_HEADER = "X-Dumate-Client-Type"
    const val CLIENT_TYPE_WEB = "web"
    const val CLIENT_TYPE_DESKTOP = "desktop"

    /**
     * BCE 控制台域：**客户端（PC 端）那一半签到**打的是它。
     *
     * 2026-12-20 起官方签到活动改成「双端领」：网页端（dumate.baidu.com，client-type=web）
     * 200 分 + 客户端（console.bce.baidu.com，client-type=desktop）300 分 = 500 分/天。
     * 服务端按 `X-Dumate-Client-Type` 区分端，`loginBonusInfo.hasIssued` 也是**按端**记的。
     * 只打 web 端那一发时，PC 端那条活动会回业务码 410105
     * 「您当前版本无法参加此活动，请更新成最新版本」。
     */
    const val CONSOLE_BASE = "https://console.bce.baidu.com"

    /** 客户端版本号 / 渠道 / 设备号：PC 端那一发必须带，缺了会被活动版本闸门挡（410105）。 */
    const val CLIENT_VERSION = "1.0.104"
    const val CLIENT_CHANNEL = "1064598n"
    const val VERSION_HEADER = "dumate-version"
    const val CHANNEL_HEADER = "X-Dumate-Channel"
    const val DEVICE_ID_HEADER = "X-Dumate-Device-Id"
    const val CSRF_HEADER = "csrftoken"
    const val XRW_HEADER = "X-Requested-With"

    /** PC 端 UA（官方桌面客户端串，Electron 外壳）。 */
    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "DuMate/$CLIENT_VERSION Chrome/150.0.7871.114 Electron/43.1.1 Safari/537.36"

    /** 业务码：活动要求新版客户端（410105「您当前版本无法参加此活动，请更新成最新版本」）。 */
    const val CODE_ACTIVITY_VERSION = 410105L

    /**
     * 签到写接口（`POST loginBonus`）的请求体：**必须带 `riskContext`**。
     *
     * 2026-12-22 起上游在 PC 端签到的版本校验里**同时检查请求体有没有 riskContext**：
     * 缺它（发 `{}`）照样回 410105「您当前版本无法参加此活动」——与缺版本头是同一个
     * 业务码，表现上看不出来是哪一项。官方桌面端（前端 `claimLoginBonus`）与
     * `dumate-version` 一起固定提交这个对象。
     *
     * 这里给一份合法但最小的形状（字段与官方一致；`jt`/`z`/`oz` 是官方 banti SDK
     * 的反风控令牌，拿不到就留空串——实测空值仍可过）。
     */
    fun riskContextBody(cookie: String, uid: String): String {
        val jar = DumateCookiePick.parse(cookie)
        val baiduid = jar["BAIDUID"].orEmpty().trim().trim('"', '\'')
        val rc = com.google.gson.JsonObject().apply {
            addProperty("app", "universe")
            addProperty("js_env", "h5")
            addProperty("jt", "")
            addProperty("z", "")
            addProperty("oz", "")
            addProperty("ver", CLIENT_VERSION)
            addProperty("ua", DESKTOP_USER_AGENT)
            addProperty("c", deviceHexOf(cookie))
            if (baiduid.isNotEmpty()) addProperty("baiduid", baiduid)
            if (uid.isNotEmpty()) addProperty("a", uid)
        }
        return com.google.gson.JsonObject().apply { add("riskContext", rc) }.toString()
    }

    /**
     * 设备指纹：从 cookie 摘要派生的 64 位 hex（`riskContext.c` 字段要的就是它）。
     *
     * 官方是 `1|windows.<64hex>`；这里没有真实 MachineGuid，用稳定的 cookie 摘要代替
     * ——同一账号每次一致即可（上游只要求形状合法、不要求真值）。
     */
    fun deviceHexOf(cookie: String): String = md5Hex("dumate-device|$cookie") + md5Hex("dumate-device2|$cookie")

    private fun md5Hex(seed: String): String {
        val bytes = java.security.MessageDigest.getInstance("MD5").digest(seed.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 账号域标记：网页链路固定 `global`。 */
    const val ACCOUNT_ID_HEADER = "X-Dumate-Account-Id"
    const val ACCOUNT_ID_GLOBAL = "global"

    /** 云端网关回传的真实后端模型（用于把别名还原成实际模型名）。 */
    const val REAL_MODEL_HEADER = "X-Dumate-Gw-Realmodel"

    /** token 提前刷新的余量：留 5 分钟，避免请求刚好压在过期点上。 */
    const val REFRESH_SKEW_MS = 5 * 60 * 1000L

    /** 上游未给 expired_at 时的兜底有效期（宁可早刷不要晚刷）。 */
    const val FALLBACK_TOKEN_TTL_MS = 50 * 60 * 1000L

    const val CONNECT_TIMEOUT_MS = 20_000
    const val TOKEN_TIMEOUT_MS = 15_000

    /** 对话读超时：长任务可以跑很久，与参考实现一致给 10 分钟。 */
    const val CHAT_READ_TIMEOUT_MS = 600_000

    /** 网页业务接口读超时。 */
    const val WEB_READ_TIMEOUT_MS = 30_000

    /** 浏览器 UA：上游会按 UA 判断来源，用桌面 Chrome 的真实串。 */
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    /** 上游用这两个业务码表示登录态失效。 */
    const val CODE_SESSION_DEAD = 10001L
    const val CODE_SESSION_DEAD_ALT = 10006L
}
