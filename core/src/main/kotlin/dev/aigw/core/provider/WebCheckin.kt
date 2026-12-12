package dev.aigw.core.provider

/**
 * 需要 WebView 才能完成的签到（如小浣熊的阿里云 TRACELESS 验证码）。
 *
 * <h3>为什么需要这个桥</h3>
 * 小浣熊的签到是两步：`daily-claim/prepare` 拿 `claim_token`，再 `daily-claim`
 * 提交 `{claim_token, captcha_param}`。`captcha_param` 是阿里云无痕验证的产物，
 * 由 `AliyunCaptcha.js` 在页面里采集设备指纹生成，**纯 HTTP 算不出来**——
 * 不带它提交直接 HTTP 400。
 *
 * <p>而 core 模块没有 Android 上下文，启动不了 Activity。所以 provider 通过
 * 这个接口把请求交给 app 层：app 启动一个透明 WebView Activity 跑完验证码，
 * 把 `captcha_param` 回传；provider 再自己发 HTTP 提交。</p>
 *
 * <p><b>务必同步阻塞</b>：调用方（`GatewayEngine.performAction`）本来就在后台线程，
 * 实现方用 CountDownLatch 等到 Activity 返回即可。不要在主线程调用。</p>
 */
fun interface WebCheckinBridge {

    /**
     * 跑一次 WebView 验证码，返回 `captcha_param`。
     *
     * @param providerId 供实现方决定用哪个界面（目前只有 raccoon）
     * @param rootUrl 站点根地址（如 `https://xiaohuanxiong.com`）
     * @param token access_token（Bearer 里那个）
     * @param deviceId 稳定设备 ID，与纯 HTTP 路径用同一个，保证指纹一致
     * @return 成功返回 `captcha_param` 字符串；失败 / 不支持返回 null
     */
    fun solveCaptcha(providerId: String, rootUrl: String, token: String, deviceId: String): String?

    companion object {
        /** 什么都没接的时候用它：始终返回 null，provider 会退回纯 HTTP 并如实报失败。 */
        val NONE = WebCheckinBridge { _, _, _, _ -> null }
    }
}
