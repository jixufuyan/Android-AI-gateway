package dev.aigw.core.provider.bohr

/**
 * 玻尔·科学空间（Bohrium）端点与常量。
 *
 * 协议事实来自 magpie-bohr（baijiu666/magpie-bohr）与 sudojia/magpie-plugin-bohrium
 * 两个开源插件 + 官方站点核对，不是推断：
 *
 * - 模型网关 [GATEWAY_BASE]：**标准 OpenAI 兼容**（/models /chat/completions…），
 *   认证 `Authorization: Bearer cpa_...`（模型网关 Key，前缀 `cpa_`）；
 * - 门户 [PORTAL_BASE]：读账户、列/建/揭示 API Key；请求头是
 *   `x-bohrium-token: <brmToken>`（JWT，**不是** Bearer）；
 * - 平台 [PLATFORM_BASE]：光子余额/会员/新手任务/领取光子/邀请；
 *   请求头 `Authorization: Bearer <brmToken>` + `x-bohrium-platform: web`；
 * - 社区 [CLUB_BASE]：每日任务（这是玻尔的「签到」）；
 *   请求头 `Cookie: brmToken=...` + `x-plaza-daily-task-gateway: production`；
 * - sb-cloud [SB_CLOUD]：每日任务的「真实体验」链路（对话 + 查询事件上报）；
 * - sigma 模型目录 [SIGMA_MODELS]：`presentation.usageMultiplier` 是 App 显示的倍率。
 *
 * 凭据模型（对齐 magpie 的 auth 结构）：
 * - 网关 Key（cpa_）→ 账号的 accessKey，用于对话（OpenAI 兼容网关）；
 * - brmToken（JWT）→ 门户/平台/社区全要它，没有它就读不到余额与任务
 *   （纯 API Key 登录的限制，与 magpie 一致）。
 */
internal object BohrConstants {

    /**
     * 2026-12 起对话**不再**走 open.bohrium.com 的模型网关（`cpa_` Key 被降级成
     * `balance_only`，余额 0 直接 402）；统一改成 Sigma LLM 原生通道，
     * 认证是 **brmToken**（Bearer），并强制带客户端执行上下文头（见 [BohrSigma]）。
     */
    const val GATEWAY_BASE = "https://open.bohrium.com/openapi/model-gateway/v1"

    /** Sigma LLM：模型目录 + 对话（唯一可用通道）。 */
    const val SIGMA_LLM_BASE = "https://www.bohrium.com/bohrapi/v1/sigma-search/api/v1/scix/llm"
    const val SIGMA_TAG = "shrimp-brain-v2"
    const val PORTAL_BASE = "https://token.bohrium.com"
    const val PLATFORM_BASE = "https://www.bohrium.com"
    const val CLUB_BASE = "https://club.bohrium.com"
    const val SB_CLOUD = "https://sb-cloud.dp.tech"
    const val WEBSITE = "https://www.bohrium.com"

    /**
     * 登录页：玻尔桌面端登录页（手机号验证码/微信/邮箱/EDU 均可登），
     * 登录后 brmToken cookie 落在 platform.bohrium.com 等域。
     */
    const val LOGIN_URL =
        "https://platform.bohrium.com/login?business=Bohrium&channel=scix-desktop" +
            "&parent_origin=http://tauri.localhost&redirect=" +
            "https%3A%2F%2Fwww.bohrium.com%2F" +
            "&client_capabilities=edu_org_login,carsi_login"

    /** 登录 cookie 来源域：按顺序抓 brmToken（顺序无关，只是为了拼一份全的）。 */
    val COOKIE_SOURCES = listOf(
        "https://platform.bohrium.com/",
        "https://token.bohrium.com/",
        "https://open.bohrium.com/",
        "https://www.bohrium.com/",
        "https://club.bohrium.com/",
    )

    /** 登录 cookie 名：JWT 形态，门户/平台/社区共用。 */
    const val TOKEN_COOKIE = "brmToken"

    /** 网关 Key 前缀。 */
    const val KEY_PREFIX = "cpa_"

    /** 门户里在本应用创建的 Key 名（与 magpie 一致，便于复用同一把）。 */
    const val KEY_NAME = "magpie"

    // ---- 门户 ----
    const val PATH_OVERVIEW = "/portal-api/overview"
    const val PATH_KEYS = "/portal-api/api-keys"
    const val PATH_PORTAL_CONFIG = "/portal-config"

    // ---- 平台 ----
    const val PATH_QUOTA = "/platform-gateway/v1/benefits/quota/info"
    const val PATH_MEMBERSHIP = "/platform-gateway/v1/membership/info"
    const val PATH_INVITE_DETAIL = "/platform-gateway/v1/activity/invite/detail?activityId=2"
    const val PATH_NOVICE_LIST = "/platform-gateway/v1/novice_task/list?scene=novice_task_membership"
    const val PATH_NOVICE_DONE = "/platform-gateway/v1/novice_task/done"
    const val PATH_RECEIVE_PHOTON = "/platform-gateway/v1/membership/receive_photon"

    // ---- 社区（每日任务 = 签到） ----
    const val PATH_DAILY_TASKS = "/api/plaza/tasks"
    const val PATH_DAILY_CLAIM = "/api/plaza/tasks/claim"
    const val DAILY_PUBLISHER = "bohrium-user-community"

    // ---- sb-cloud（真实体验链路） ----
    const val PATH_SB_CHAT = "/api/v1/chat?historyCapabilities=sessionForkHistoryV1"
    const val PATH_SB_QUERY_EVENTS = "/api/v1/query-events"

    // ---- 玻尔站点（积分、文献、sigma 目录） ----
    const val PATH_INTEGRAL = "/bohrapi/v1/account/user/integral"
    const val PATH_SIGMA_MODELS =
        "/bohrapi/v1/sigma-search/api/v1/scix/llm/models?tag=shrimp-brain-v2"

    /** 每日任务 taskKey（5 类，对齐 sudojia 的 DAILY_TASK_KEYS）。 */
    val DAILY_TASK_KEYS = mapOf(
        "web" to "bohrium_science_space_web",
        "client" to "bohrium_science_space_client",
        "literature" to "bohrium_literature_reading",
        "writing" to "bohrium_academic_writing",
        "app" to "bohrium_science_space_app",
    )

    /** 每日任务中文展示名。 */
    val DAILY_TASK_LABELS = mapOf(
        "bohrium_science_space_web" to "Web 端体验",
        "bohrium_science_space_client" to "客户端体验",
        "bohrium_literature_reading" to "文献阅读",
        "bohrium_academic_writing" to "学术写作",
        "bohrium_science_space_app" to "App 端体验",
    )

    // ---- 鉴权/错误 ----
    /** 登录态失效的业务码（401x 段 / 4100403）。 */
    const val CODE_SIGNIN_4100403 = 4100403L

    // ---- 超时 ----
    const val CONNECT_TIMEOUT_MS = 20_000
    const val WEB_TIMEOUT_MS = 30_000
    const val CHAT_READ_TIMEOUT_MS = 600_000

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** 默认模型（会话里不给 model 时用网关能识别的第一个条目）。 */
    const val FALLBACK_MODEL = "dsflash-high"
}
