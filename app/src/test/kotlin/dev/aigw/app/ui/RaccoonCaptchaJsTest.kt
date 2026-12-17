package dev.aigw.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 小浣熊验证码注入脚本的语法守护。
 *
 * <p><b>真实事故</b>：加 SLIDING 滑动验证时拼了一句
 * `window.__slideRect=function(){...}` 却没有结尾分号，后面紧跟
 * `function init(…` —— JavaScript 不会在这里自动插分号（叫 ASI hazard），
 * 整段注入脚本 SyntaxError，被 WebView 静默丢弃：
 * 表现就是「jsStart 探针永远收不到 → 验证码拿不到 → 签到报
 * WebView 未完成验证」，所有小浣熊账号全军覆没。</p>
 *
 * <p>这里不建 JS 引擎（Robolectric 里没有），用两条轻量但足以拦住同类事故的检查：
 * 括号/引号平衡 + 「}function」这种必须补分号的紧邻模式。</p>
 */
class RaccoonCaptchaJsTest {

    private val js: String = RaccoonCaptchaRunner.buildJs()

    @Test
    fun `注入脚本以 IIFE 包裹且首行探测在`() {
        assertTrue(js.startsWith("(function(){try{"))
        assertTrue(js.contains("r2('jsStart'"))
        assertTrue(js.trimEnd().endsWith("})();"))
    }

    /**
     * 括号平衡：忽略字符串字面量里的括号（JS 里大量 `[class*=btn]` 这种选择器）。
     * 差值为 0 才说明结构闭合。
     */
    @Test
    fun `括号与引号平衡`() {
        var depth = 0
        var inStr: Char? = null
        var i = 0
        while (i < js.length) {
            val c = js[i]
            if (inStr != null) {
                if (c == '\\') { i += 2; continue }
                if (c == inStr) inStr = null
                i++
                continue
            }
            if (c == '\'' || c == '"') { inStr = c; i++; continue }
            when (c) {
                '(', '{', '[' -> depth++
                ')', '}', ']' -> depth--
            }
            assertTrue("括号在位置 $i 提前闭合：${js.take(i + 1).takeLast(60)}", depth >= 0)
            i++
        }
        assertEquals("括号必须平衡（当前差值 $depth）", 0, depth)
        assertEquals("字符串必须闭合", null, inStr)
    }

    /**
     * ASI 陷阱：`}` 后面紧跟 `function` 且前面是表达式（赋值）时必须补分号。
     *
     * 只拦「函数表达式赋值结束后紧邻 function 关键字」这一种——
     * 正常函数声明之间的 `}function` 是合法的，不该误报。
     */
    @Test
    fun `函数表达式赋值后必须补分号，不能紧邻 function 关键字`() {
        val bad = Regex("""=\s*function\s*\([^)]*\)\s*\{[^;]*}function\s*\w+""")
        val m = bad.find(js)
        assertTrue(
            "发现 ASI 陷阱（函数表达式赋值后没有分号就接 function 声明）：" +
                (m?.value?.take(120) ?: ""),
            m == null,
        )
    }

    @Test
    fun `滑动验证需要的入口都存在`() {
        assertTrue(js.contains("window.__slideRect=function(){"))
        assertTrue(js.contains("SceneId:'1pkmy0x3'"))
        assertTrue(js.contains("prefix:'hk1r5l'"))
        assertTrue(js.contains("captchaVerifyCallback"))
    }
}
