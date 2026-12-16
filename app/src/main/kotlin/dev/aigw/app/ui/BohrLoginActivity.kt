package dev.aigw.app.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.aigw.app.R
import dev.aigw.app.data.EncryptedKeyValueStore
import dev.aigw.core.provider.bohr.BohrLoginWeb
import dev.aigw.core.provider.bohr.BohrProvider

/**
 * 玻尔·科学空间网页登录（独立 Activity，程序化 UI）。
 *
 * **为什么不用 Compose 页面**：同一设备上 XML/Activity 的 WebView 能正常渲染
 * platform.bohrium.com 的登录页，而放在 Compose 的 AndroidView 容器里一直白屏
 * （智谱清言登录页踩过同一个坑，本类照 [ChatglmLoginActivity] 的模式实现）。
 *
 * 两个真机坑：
 * 1. **进页面先清旧 brmToken**——不清的话一打开就被旧账号 cookie 顶回去
 *    （用户实报：再次点登录没机会登新号）。
 * 2. **重复账号闸门**：拿到的 brmToken 若对应已导入账号（门户查 uid），
 *    不自动收口；右上「已完成登录」是手动强制导入。
 */
class BohrLoginActivity : Activity() {

    companion object {
        const val EXTRA_PAYLOAD = "payload"

        /** 已导入账号的 uid 清单（逗号分隔）：轮询到重复账号时不自动返回。 */
        const val EXTRA_EXISTING_UIDS = "existingUids"

        private const val POLL_INTERVAL_MS = 2_000L
        private const val POLL_FIRST_DELAY_MS = 2_000L
    }

    private lateinit var webView: WebView
    private lateinit var stateView: TextView
    private val handler = Handler(Looper.getMainLooper())
    /** 已导入账号的 uid 集合：命中就不自动返回（本页的使命是**加新账号**）。 */
    private var knownUids: Set<String> = emptySet()
    /** 上次判定为「已存在」的 token，避免每 2 秒重复打门户。 */
    private var lastExisting = ""
    private var validating = false
    private var finishing = false

    private val poll = object : Runnable {
        override fun run() {
            if (finishing || isFinishing || isDestroyed) return
            probe(manual = false)
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        knownUids = intent?.getStringExtra(EXTRA_EXISTING_UIDS)
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            // 目标 SDK 35 起 Android 15 强制 edge-to-edge：不主动消费 insets
            // 标题栏会被状态栏盖住
            fitsSystemWindows = true
        }

        // 标题栏（对齐智谱清言登录页：白底、左箭头、加粗标题、右侧蓝色文字按钮）
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(dp(4), dp(6), dp(16), dp(6))
        }
        bar.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_back_dark)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = "玻尔登录"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF1F2329.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(TextView(this).apply {
            text = "已完成登录"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(themeAccent())
            setPadding(dp(12), dp(8), dp(4), dp(8))
            setOnClickListener { probe(manual = true) }
        })
        root.addView(bar, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        root.addView(View(this).apply {
            setBackgroundColor(0xFFECECF0.toInt())
        }, ViewGroup.LayoutParams.MATCH_PARENT, dp(1))

        stateView = TextView(this).apply {
            text = "正在清除旧登录态…"
            setTextColor(0xFF8A8F99.toInt())
            textSize = 12f
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        root.addView(stateView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        root.addView(View(this).apply {
            setBackgroundColor(0xFFECECF0.toInt())
        }, ViewGroup.LayoutParams.MATCH_PARENT, dp(1))

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    probe(manual = false)
                }
            }
        }
        root.addView(webView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setContentView(root)

        // 入口先清旧 brmToken（保留其它 cookie，不重置设备指纹），再加载登录页
        clearTokenCookies()
        stateView.text = "在页面里登录（手机号/微信/邮箱均可），登录后自动完成导入"
        webView.loadUrl(BohrLoginWeb.LOGIN_URL)

        handler.postDelayed(poll, POLL_FIRST_DELAY_MS)
    }

    /** 清掉旧的 brmToken（各来源域 + 带 Domain 的），其它 cookie 保留。 */
    private fun clearTokenCookies() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        for (src in BohrLoginWeb.COOKIE_SOURCES) {
            runCatching { cm.setCookie(src, "${BohrLoginWeb.TOKEN_COOKIE}=; Max-Age=0; Path=/") }
            runCatching {
                cm.setCookie(src, "${BohrLoginWeb.TOKEN_COOKIE}=; Max-Age=0; Path=/; Domain=.bohrium.com")
            }
            runCatching {
                cm.setCookie(src, "${BohrLoginWeb.TOKEN_COOKIE}=; Max-Age=0; Path=/; Domain=.dp.tech")
            }
        }
        cm.flush()
    }

    /** 从各来源域拼出 brmToken（没有返回空串）。 */
    private fun currentToken(): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        val sb = StringBuilder()
        for (src in BohrLoginWeb.COOKIE_SOURCES) {
            val c = cm.getCookie(src).orEmpty()
            if (c.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("; ")
                sb.append(c)
            }
        }
        return BohrProvider.extractBrmToken(sb.toString())
    }

    /**
     * 探一次：拿到 brmToken 后先去门户查 uid。
     *
     * @param manual 右上「已完成登录」触发：显式动作，跳过重复闸门强制导入。
     */
    private fun probe(manual: Boolean) {
        if (finishing || validating) return
        val token = currentToken()
        if (token.isEmpty()) {
            if (manual) stateView.text = "还没检测到玻尔登录态，请先在页面里完成登录"
            return
        }
        if (manual) {
            finishWithToken(token)
            return
        }
        if (token == lastExisting) return
        validating = true
        stateView.text = "检测到登录态，正在核对账号…"
        Thread {
            val uid = runCatching { BohrProvider.extractUidByPortal(token) }.getOrDefault("")
            handler.post {
                validating = false
                if (finishing || isFinishing || isDestroyed) return@post
                if (uid.isEmpty()) {
                    // 还没登录好 / token 无效：继续等
                    stateView.text = "在页面里登录（手机号/微信/邮箱均可），登录后自动完成导入"
                    return@post
                }
                if (knownUids.contains(uid)) {
                    // 还是已添加的账号：停下并给出出路
                    lastExisting = token
                    stateView.text = "页面里登录的还是已添加的账号（$uid）：要加新账号请退出登录后" +
                        "用新账号登录；确实要导入当前账号，点右上「已完成登录」"
                    return@post
                }
                finishWithToken(token)
            }
        }.start()
    }

    private fun finishWithToken(token: String) {
        if (finishing) return
        finishing = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_PAYLOAD, token))
        finish()
    }

    /** 主题主色（与智谱清言登录页同款：读外观设置的金色，回落 #D4A843）。 */
    private fun themeAccent(): Int {
        val raw = EncryptedKeyValueStore(this).read("settings/appearance.goldStartHex")
            ?.takeIf { it.isNotBlank() && !it.equals("#4A90D9", ignoreCase = true) }
            ?: "#D4A843"
        return runCatching {
            ColorParser.parse(raw)
        }.getOrNull()?.toInt() ?: 0xFFD4A843.toInt()
    }

    private object ColorParser {
        fun parse(raw: String): Long? {
            val hex = raw.trim().removePrefix("#")
            if (hex.length != 6) return null
            val v = hex.toLongOrNull(16) ?: return null
            return 0xFF000000L or v
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else finish()
    }

    override fun onDestroy() {
        finishing = true
        handler.removeCallbacks(poll)
        runCatching {
            webView.stopLoading()
            webView.destroy()
        }
        CookieManager.getInstance().flush()
        super.onDestroy()
    }
}

/** 玻尔登录页的 cookie 读写（保留给其它页面复用）。 */
internal object BohrLoginCookie {

    /** 删掉旧的 brmToken（域 cookie 带 Domain 的也要删）。保留其它 cookie。 */
    fun clearTokenCookies() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        for (src in BohrLoginWeb.COOKIE_SOURCES) {
            runCatching { cm.setCookie(src, "${BohrLoginWeb.TOKEN_COOKIE}=; Max-Age=0; Path=/") }
            runCatching {
                cm.setCookie(src, "${BohrLoginWeb.TOKEN_COOKIE}=; Max-Age=0; Path=/; Domain=.bohrium.com")
            }
            runCatching {
                cm.setCookie(src, "${BohrLoginWeb.TOKEN_COOKIE}=; Max-Age=0; Path=/; Domain=.dp.tech")
            }
        }
        cm.flush()
    }

    /** 从各来源域拼出 brmToken（没有返回空串）。 */
    fun pickToken(): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        val sb = StringBuilder()
        for (src in BohrLoginWeb.COOKIE_SOURCES) {
            val c = cm.getCookie(src).orEmpty()
            if (c.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("; ")
                sb.append(c)
            }
        }
        return BohrProvider.extractBrmToken(sb.toString())
    }
}
