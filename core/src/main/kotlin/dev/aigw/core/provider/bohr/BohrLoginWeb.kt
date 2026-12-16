package dev.aigw.core.provider.bohr

/**
 * 玻尔登录页（app 层用）：登录入口 URL、cookie 来源域、cookie 名。
 *
 * 与 [BohrConstants] 分开是因为 Constants 是 internal（core 内部用），
 * 而 WebView 登录页在 app 层需要这几个值 —— 与 DumateLoginWeb 同款做法。
 */
object BohrLoginWeb {

    /** 玻尔桌面端登录页（手机号验证码/微信/邮箱/EDU 均可登）。 */
    const val LOGIN_URL: String =
        "https://platform.bohrium.com/login?business=Bohrium&channel=scix-desktop" +
            "&parent_origin=http://tauri.localhost&redirect=" +
            "https%3A%2F%2Fwww.bohrium.com%2F" +
            "&client_capabilities=edu_org_login,carsi_login"

    /** 登录 cookie 来源域（按顺序抓 brmToken）。 */
    val COOKIE_SOURCES: List<String> = listOf(
        "https://platform.bohrium.com/",
        "https://token.bohrium.com/",
        "https://open.bohrium.com/",
        "https://www.bohrium.com/",
        "https://club.bohrium.com/",
    )

    /** 登录 cookie 名：JWT 形态，门户/平台/社区共用。 */
    const val TOKEN_COOKIE: String = "brmToken"
}
