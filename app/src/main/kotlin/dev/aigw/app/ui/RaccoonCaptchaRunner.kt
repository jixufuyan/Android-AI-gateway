package dev.aigw.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 小浣熊签到的阿里云 TRACELESS 验证码。
 *
 * ## 承载方式：Activity 优先，悬浮窗兜底
 *
 * **当前用 [RaccoonCaptchaHostActivity] 的窗口承载 WebView**（`setContentView`），
 * 与 Java 版（本地网关 1.6.70，实测可签到）保持一致。
 *
 * 曾经优先用 `TYPE_APPLICATION_OVERLAY` 悬浮窗（视觉上更无感：不改变系统栏、
 * 不进任务栈）。但实测**验证码一直拿不到**——两者的差别不只是「窗口挂在哪」，
 * 还包括 WebView 的窗口附属关系与渲染上下文。既然 Activity 方案已被验证可行，
 * 就以可靠性优先，不再为了「视觉无痕」牺牲功能。
 *
 * <p>注意 `Theme.Translucent` 家族的 `windowBackground` 是半透明**黑**
 * （`#80000000`），所以宿主 Activity 的主题必须显式把 windowBackground
 * 和两个系统栏都设成全透明，否则用户会看到上下两条黑边。</p>
 *
 * ## 与官方 App 对齐的三个关键点（缺一不可）
 * 1. **页面 Origin 必须是 `https://localhost`**：官方 App 是内嵌 WebView，服务端 CORS
 *    白名单里只有它。用 [WebView.loadDataWithBaseURL] 加载本地壳页即可拿到。
 * 2. **不能硬编码 UA**：阿里云 SDK 采集设备指纹，UA 与真实 WebView 环境不自洽会被判
 *    可疑设备，`captchaVerifyCallback` 静默不回调。用 [WebSettings.getDefaultUserAgent]。
 * 3. **必须有真实触摸**：纯 WebView 没有真实触摸，SDK 一直等点击。唯一解法是在原生侧
 *    用 [WebView.dispatchTouchEvent] 注入 [MotionEvent]（这样 `isTrusted=true`）；
 *    JS 里的 `click()` / 合成 `MouseEvent` 不可信，SDK 直接忽略。
 */
object RaccoonCaptchaRunner {

    private const val TAG = "RaccoonCaptcha"

    /** 整体超时。TRACELESS 正常 2~5 秒出结果。 */
    private const val TIMEOUT_MS = 60_000L

    /** 注入后多久检查 jsStart 探针；未见即判定脚本解析失败（避免干等 60 秒）。 */
    private const val PARSE_CHECK_MS = 2_500L

    /** 本地壳页 baseUrl：决定页面 Origin，必须与官方 App 一致。 */
    private const val LOCAL_ORIGIN = "https://localhost/"

    private val lock = Any()

    /**
     * 串行闸：同一时刻只跑一个验证码会话。
     *
     * 之前并发进来会互相清空 latch（后到的顶掉先到的，先到的被空结果收口），
     * 一次撞车 = 一轮 WebView 白跑 + 上层重试再跑一轮 —— 批量签到慢就有它一份。
     * 现在后到的排队等前一个跑完再起，每个会话各得其所。
     */
    private val solveGate = Any()
    private var latch: CountDownLatch? = null
    private var result: String? = null

    /**
     * 同步跑一次验证码，返回 `captcha_param`；失败返回 null。
     *
     * **必须在后台线程调用** —— 它会阻塞到验证码完成或超时。
     */
    fun solve(context: Context, root: String, token: String, deviceId: String): String? =
        synchronized(solveGate) { solveLocked(context, root, token, deviceId) }

    private fun solveLocked(context: Context, root: String, token: String, deviceId: String): String? {
        val app = context.applicationContext ?: context
        if (token.isEmpty()) {
            Log.w(TAG, "缺少 access_token")
            return null
        }
        val l: CountDownLatch
        synchronized(lock) {
            result = null
            l = CountDownLatch(1)
            latch = l
        }

        val ui = Handler(Looper.getMainLooper())
        val session = Session(app, root, token, deviceId)
        ui.post { session.start() }

        val ok = l.await(TIMEOUT_MS / 1000 + 15, TimeUnit.SECONDS)
        ui.post { session.stop() }
        synchronized(lock) {
            val r = result
            latch = null
            result = null
            if (!ok) {
                Log.w(TAG, "等待超时（未收到结果）")
                return null
            }
            return r
        }
    }

    private fun deliver(param: String?) {
        synchronized(lock) {
            result = param
            latch?.countDown()
        }
    }

    /** 一次验证码会话：悬浮窗 + WebView + 注入脚本。 */
    private class Session(
        private val context: Context,
        private val root: String,
        private val token: String,
        private val deviceId: String,
        /** 带主题的 Context（Activity）；有它时 WebView 渲染环境才完整。 */
        private val activityContext: Context? = null,
    ) {
        private val ui = Handler(Looper.getMainLooper())
        private var web: WebView? = null
        private var added = false
        /** 是否走的是 Activity 保底路径（收尾时要 finish 那个 Activity）。 */
        private var attachedInActivity = false

        private var btnCx = -1f
        private var btnCy = -1f
        private var tapCount = 0
        private var swipeCount = 0

        @Volatile
        private var gotParam = false
        private var finished = false
        /** 是否已见过 jsStart（脚本成功解析）。 */
        private var jsParsed = false
        private val stages = StringBuilder()
        private var captchaType = ""

        private val timeout = Runnable {
            finish(
                null,
                "超时（60s）：阶段=[${stages.toString().trim()}] " +
                    "capType=${captchaType.ifEmpty { "?" }} 触摸=$tapCount",
            )
        }

        @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
        fun start() {
            // ★ 第一步：先起一个宿主 Activity，拿到**带主题的 Context**。
            //
            // 为什么必须先拿到它：用 Application context 创建 WebView 时，
            // 它没有关联的窗口与主题，部分 ROM 上渲染环境不完整 —— 表现就是
            // 脚本注入成功、但页面里的 JS 跑不起来（验证码 SDK 初始化后
            // captchaVerifyCallback 永不回调），最终拿到 null。
            // Java 版用的是 `new WebView(this)`（Activity），这里对齐。
            RaccoonCaptchaHostActivity.attach(context) { host ->
                if (host == null) {
                    finish(null, "无法创建验证码窗口（Activity 启动失败）")
                    return@attach
                }
                buildAndMount(host)
            }
        }

        /** 用宿主 Activity 的 context 建 WebView，再按权限决定挂哪里。 */
        private fun buildAndMount(host: RaccoonCaptchaHostActivity) {
            val wv = WebView(host)
            // 尺寸给真实值：SDK 会检查挂载点 offsetWidth/offsetHeight，
            // 1×1 在部分版本被判为「不可见」而不初始化验证码。
            wv.layoutParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            // alpha 只影响绘制，不影响 DOM 的 getComputedStyle —— SDK 不会误判不可见。
            // 不能设 0：opacity:0 会被判为不可见而不初始化验证码。
            wv.alpha = 0.01f
            wv.setBackgroundColor(0x00000000)
            wv.setLayerType(View.LAYER_TYPE_NONE, null)
            web = wv
            configure(wv)

            // ★ 承载方式：**悬浮窗优先，Activity 兜底**。
            //
            // 为什么悬浮窗优先：它不占 Activity 窗口、不参与系统栏着色，
            // 用户完全看不到痕迹（本地网关也是这个思路）。
            // 用 Activity 承载会全屏占位，实测会让状态栏变黑一块。
            //
            // 关键前提：WebView 必须用**带主题的 context**（host）创建 ——
            // 之前用 Application context 时脚本跑不起来，这才是拿不到 param 的
            // 真正原因；承载方式本身不是。
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null && canDrawOverlays()) {
                val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    flags,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    dimAmount = 0f
                }
                val ok = runCatching { wm.addView(wv, lp) }.isSuccess
                if (ok) {
                    Log.i(TAG, "用悬浮窗承载 WebView（不改变系统栏）")
                    added = true
                    beginInject(wv)
                    return
                }
                Log.w(TAG, "悬浮窗添加失败，改用 Activity 承载")
            }

            // 兜底：挂到宿主 Activity（没有悬浮窗权限时走这条）
            Log.i(TAG, "用 Activity 承载 WebView（兜底，可能看到系统栏变色）")
            host.setContentView(wv)
            attachedInActivity = true
            beginInject(wv)
        }

        /** WebView 通用配置（两条承载路径共用）。 */
        private fun configure(wv: WebView) {
            with(wv.settings) {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                // 不硬编码 UA：默认 UA 自带 "; wv)" 标记，与 WebView 环境自洽。
                runCatching { userAgentString = WebSettings.getDefaultUserAgent(context) }
            }
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(wv, true)
            }
            wv.addJavascriptInterface(Bridge(), "XHX")
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    inject(view)
                }
            }
        }

        /** 注入脚本 + 加载壳页（两条承载路径共用）。 */
        private fun beginInject(wv: WebView) {
            ui.postDelayed({ inject(wv) }, 3_000L)
            ui.postDelayed({ inject(wv) }, 8_000L)
            ui.postDelayed(timeout, TIMEOUT_MS)
            // 关键：loadDataWithBaseURL 才能拿到 https://localhost 这个 Origin
            wv.loadDataWithBaseURL(LOCAL_ORIGIN, SHELL_HTML, "text/html", "utf-8", null)
        }

        /** 是否已授予「显示在其他应用上层」权限。 */
        private fun canDrawOverlays(): Boolean {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) {
                return true
            }
            return android.provider.Settings.canDrawOverlays(context)
        }

        fun stop() {
            ui.removeCallbacksAndMessages(null)
            val wv = web ?: return
            web = null
            if (added) {
                runCatching {
                    (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(wv)
                }
                added = false
            }
            runCatching { wv.stopLoading() }
            runCatching { wv.destroy() }
            // Activity 保底路径：收尾时把它关掉，否则会残留在任务栈里
            if (attachedInActivity) {
                attachedInActivity = false
                runCatching { RaccoonCaptchaHostActivity.finishHost() }
            }
        }

        /**
         * 注入脚本，并安排一次「是否成功解析」的检查。
         *
         * <p>{@code jsStart} 是脚本第一行，只要 JS 解析成功就必然执行。
         * 2.5 秒内没收到它，基本可以断定是脚本语法错误 —— 立刻收口报错，
         * 而不是干等 60 秒超时（用户感知就是「卡很久」）。</p>
         */
        private fun inject(view: WebView?) {
            if (finished || view == null) return
            runCatching { view.evaluateJavascript(buildJs(), null) }
            ui.postDelayed({
                if (!finished && !jsParsed) {
                    finish(
                        null,
                        "注入脚本解析失败（2.5s 内没收到 jsStart 探针）。" +
                            "通常是 buildJs() 拼出的 JS 语法错误，" +
                            "或 XHX 桥未注册（addJavascriptInterface 没生效）",
                    )
                }
            }, PARSE_CHECK_MS)
        }

        private fun finish(param: String?, detail: String) {
            if (finished) return
            finished = true
            ui.removeCallbacksAndMessages(null)
            if (param != null) {
                Log.i(TAG, "拿到 captcha_param（${param.length} 字符）")
            } else {
                Log.w(TAG, "失败：$detail")
            }
            deliver(param)
        }

        /** JS → 原生回调。 */
        private inner class Bridge {
            @JavascriptInterface
            fun r(kind: String?, status: String?, body: String?) {
                val k = kind.orEmpty()
                val b = body.orEmpty()
                if (stages.indexOf(k) < 0) {
                    stages.append(k).append(' ')
                }
                if (k == "jsStart") {
                    jsParsed = true
                }
                // ★ 每一步都打 logcat：以前只在内存里记阶段，
                // 用户完全看不到「卡在哪」，只能等到超时看到一句笼统的失败。
                // adb logcat -s RaccoonCaptcha 就能看到完整过程。
                Log.i(TAG, "[$k] ${b.take(160)}")
                ui.post { handle(k, b) }
            }
        }

        private fun handle(kind: String, body: String) {
            if (finished) return
            when (kind) {
                "capParam" -> {
                    gotParam = true
                    finish(body, "")
                }
                "btnRect" -> {
                    // JS 回报按钮矩形 → 原生注入可信触摸
                    runCatching {
                        val p = body.split(",")
                        if (p.size >= 4) {
                            val x = p[0].trim().toFloat()
                            val y = p[1].trim().toFloat()
                            val w = p[2].trim().toFloat()
                            val h = p[3].trim().toFloat()
                            btnCx = x + w / 2f
                            btnCy = y + h / 2f
                            startNativeTapping()
                        }
                    }
                }
                "capType" -> {
                    captchaType = body.trim()
                    // TRACELESS 无感回调 / SLIDING 可用原生滑动代打，都不放弃；
                    // 只有明确要「点选图形/短信」这类真人交互的类型才立刻收口。
                    if (captchaType.isNotEmpty() &&
                        captchaType != "TRACELESS" && captchaType != "SLIDING"
                    ) {
                        finish(null, "服务端要求 $captchaType 验证（需人机交互）")
                    } else if (captchaType == "SLIDING") {
                        // 滑动验证：拿滑块位置，原生注入一次真实拖拽
                        requestSlideRect()
                    }
                }
                "slideRect" -> {
                    runCatching {
                        val p = body.split(",")
                        if (p.size >= 5) {
                            val x = p[0].trim().toFloat()
                            val y = p[1].trim().toFloat()
                            val w = p[2].trim().toFloat()
                            val h = p[3].trim().toFloat()
                            val trackW = p[4].trim().toFloat()
                            startNativeSwipe(x, y, w, h, trackW)
                        }
                    }
                }
                "sdkErr" -> finish(null, "验证码 SDK 脚本加载失败（o.alicdn.com 不可达？）")
                "sdkInitErr", "loadErr", "goErr", "mkErr" ->
                    finish(null, "验证码 SDK 初始化失败：$body")
                "noCapDone" -> finish(
                    null,
                    "18s 未拿到 captcha_param：" +
                        when (captchaType) {
                            "SLIDING" -> "服务端下发滑动验证，无感通道未生效（设备指纹未被识别为官方端）"
                            "TRACELESS" -> "服务端已给 TRACELESS，但 SDK 未回调（deviceToken 生成失败或到 captcha-open 不通）"
                            "" -> "InitCaptcha 未发出（原生触摸未生效或挂载元素被判不可见）"
                            else -> "验证类型 $captchaType 未回调 captchaVerifyCallback"
                        } +
                        " 阶段=[${stages.toString().trim()}] 触摸=$tapCount 滑动=$swipeCount",
                )
                // env / sdkReady / sdkLoad / sdkInit / retry / pokeErr / jserr 是中间态
            }
        }

        /**
         * 用 [WebView.dispatchTouchEvent] 注入原生触摸。
         *
         * 这是整个方案的关键：JS 里 `b.click()` 或合成 `MouseEvent` 造出的事件
         * `isTrusted=false`，阿里云 SDK 会直接忽略。只有经过 View 系统分发的事件
         * 才是可信的，SDK 才会认为「用户点了按钮」从而发起 TRACELESS 验证。
         */
        private fun startNativeTapping() {
            if (btnCx < 0f || btnCy < 0f) return
            val task = object : Runnable {
                override fun run() {
                    if (finished || gotParam || tapCount >= 12) return
                    tapCount++
                    tap(btnCx, btnCy)
                    ui.postDelayed(this, 1_200L)
                }
            }
            ui.postDelayed(task, 300L)
        }

        private fun tap(cssX: Float, cssY: Float) {
            val wv = web ?: return
            val density = context.resources.displayMetrics.density
            val x = cssX * density
            val y = cssY * density
            val down = SystemClock.uptimeMillis()
            val mk = { action: Int, t: Long ->
                MotionEvent.obtain(down, t, action, x, y, 0).apply {
                    // 标记为触摸屏来源，SDK 会校验 inputSource
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
            }
            runCatching {
                wv.dispatchTouchEvent(mk(MotionEvent.ACTION_DOWN, down))
                wv.dispatchTouchEvent(mk(MotionEvent.ACTION_UP, down + 60))
            }
        }

        /** 让 JS 回报滑块/滑轨矩形（SLIDING 滑动验证用）。 */
        private fun requestSlideRect() {
            runCatching { web?.evaluateJavascript("window.__slideRect&&window.__slideRect()", null) }
        }

        /**
         * 原生注入一次真实拖拽（滑动验证）。
         *
         * 与 [tap] 同理：只有经 View 系统分发的 MotionEvent 才是 `isTrusted=true`，
         * JS 合成的鼠标/指针事件阿里云 SDK 直接忽略。滑动要的是**一段连续轨迹**：
         * DOWN → 若干 MOVE（时间渐进 + 轻微纵向抖动，前快后慢）→ UP，约 0.7 秒。
         * 服务端校验的是轨迹真实性，不是终点精度，所以目标点取滑轨右端留余量。
         */
        private fun startNativeSwipe(x: Float, y: Float, w: Float, h: Float, trackW: Float) {
            if (finished || gotParam || swipeCount >= 3) return
            swipeCount++
            val wv = web ?: return
            val density = context.resources.displayMetrics.density
            val sx = (x + w / 2f) * density
            val sy = (y + h / 2f) * density
            val ex = (x + trackW - 6f) * density
            val steps = 22
            val downAt = SystemClock.uptimeMillis()
            runCatching {
                wv.dispatchTouchEvent(
                    MotionEvent.obtain(downAt, downAt, MotionEvent.ACTION_DOWN, sx, sy, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    },
                )
            }
            var i = 1
            val moveTask = object : Runnable {
                override fun run() {
                    if (finished || gotParam || i > steps) {
                        if (!finished && !gotParam) {
                            val t = SystemClock.uptimeMillis()
                            runCatching {
                                wv.dispatchTouchEvent(
                                    MotionEvent.obtain(
                                        downAt, t, MotionEvent.ACTION_UP, ex, sy, 0,
                                    ).apply {
                                        source = InputDevice.SOURCE_TOUCHSCREEN
                                    },
                                )
                            }
                        }
                        return
                    }
                    val frac = i.toFloat() / steps
                    // 前快后慢 + 轻微纵向抖动，尽量像真人
                    val eased = if (frac < 0.7f) frac * 1.25f else 0.875f + (frac - 0.7f) * 0.42f
                    val cx = sx + (ex - sx) * eased.coerceIn(0f, 1f)
                    val cy = sy + (if (i % 3 == 0) 1.5f * density else -1f * density)
                    val t = SystemClock.uptimeMillis()
                    runCatching {
                        wv.dispatchTouchEvent(
                            MotionEvent.obtain(downAt, t, MotionEvent.ACTION_MOVE, cx, cy, 0).apply {
                                source = InputDevice.SOURCE_TOUCHSCREEN
                            },
                        )
                    }
                    i++
                    ui.postDelayed(this, 24L + (i % 4) * 9L)
                }
            }
            ui.postDelayed(moveTask, 40L)
        }
    }

    /**
     * 本地壳页：提供 `https://localhost` 这个 Origin，并钩住 XHR/fetch 把
     * `InitCaptcha` 响应里的 `CaptchaType` 抽出来 —— 这是判断「服务端到底有没有
     * 发起验证、给了 TRACELESS 还是 SLIDING」的唯一手段。
     */
    private val SHELL_HTML: String = buildString {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append("<script>")
        append("window.onerror=function(m,s,l,c,e){try{XHX.r('jserr','0',String(m));}catch(x){}};")
        append("(function(){")
        append("function rep(t){try{")
        append("var m=String(t||'').match(/\"CaptchaType\"\\s*:\\s*\"([A-Za-z_]+)\"/);")
        append("if(m){window._capType=m[1];XHX.r('capType','0',m[1]);}")
        append("}catch(e){}}")
        append("var op=XMLHttpRequest.prototype.open,se=XMLHttpRequest.prototype.send;")
        append("XMLHttpRequest.prototype.open=function(m,u){this.__u=u;return op.apply(this,arguments);};")
        append("XMLHttpRequest.prototype.send=function(){")
        append("var x=this;")
        append("x.addEventListener('load',function(){try{")
        append("if(String(x.__u||'').indexOf('captcha-open')>=0){rep(x.responseText);}")
        append("}catch(e){}});")
        append("return se.apply(this,arguments);};")
        append("var of=window.fetch;")
        append("if(of){window.fetch=function(u,o){")
        append("var p=of.apply(this,arguments);")
        append("try{var us=typeof u==='string'?u:((u&&u.url)||'');")
        append("if(String(us).indexOf('captcha-open')>=0){")
        append("p.then(function(r){try{r.clone().text().then(rep);}catch(e){}});")
        append("}}catch(e){}")
        append("return p;};}")
        append("})();")
        append("</script></head><body></body></html>")
    }

    /**
     * 注入脚本。
     *
     * <p>结构：外层 IIFE + try/catch，内部 r2/env/mk/poke/init/go/load 六个函数，
     * 括号必须严格配对（历史上出过一次多一个右花括号导致整段语法错误）。</p>
     */
    internal fun buildJs(): String = buildString(4096) {
        append("(function(){try{")
        append("if(window._cs)return;window._cs=true;")
        append("function r2(k,s,b){try{XHX.r(String(k),String(s),String(b||''));}catch(e){}}")
        append("r2('jsStart',0,'v6');")
        append("var gotP=false;")

        // 环境自检
        append("function env(){try{")
        append("var el=document.getElementById('captcha-element');")
        append("var r=el?el.getBoundingClientRect():null;")
        append("r2('env',0,'w='+(r?Math.round(r.width):-1)+' h='+(r?Math.round(r.height):-1)")
        append("+' sdk='+(typeof window.initAliyunCaptcha)")
        append("+' origin='+String(location.origin)")
        append("+' ua='+(navigator.userAgent.indexOf('wv')>=0?'wv':'nowv'));")
        append("}catch(e){r2('envErr',0,String(e));}}")

        // 每次 init 都重建挂载点，避免上一次的残留干扰
        append("function mk(){try{")
        append("var o1=document.getElementById('captcha-element');")
        append("if(o1&&o1.parentNode)o1.parentNode.removeChild(o1);")
        append("var o2=document.getElementById('sendCodeButton');")
        append("if(o2&&o2.parentNode)o2.parentNode.removeChild(o2);")
        // 窗口可能被缩到 1×1（为了不遮挡界面），但 SDK 会检查挂载点的
        // offsetWidth/offsetHeight。显式给容器固定尺寸，不依赖视口。
        append("var d=document.createElement('div');d.id='captcha-element';")
        append("d.style.cssText='position:fixed;left:0;top:0;width:360px;height:44px;z-index:2147483000;';")
        append("document.body.appendChild(d);")
        append("var b=document.createElement('button');b.id='sendCodeButton';")
        append("b.style.cssText='position:fixed;left:0;top:70px;width:88px;height:44px;z-index:2147483000;';")
        append("b.textContent='v';document.body.appendChild(b);")
        // 把按钮矩形回传原声侧：只有 dispatchTouchEvent 能造出 isTrusted=true
        append("var br=b.getBoundingClientRect();")
        append("r2('btnRect',0,[br.left,br.top,br.width,br.height].join(','));")
        append("}catch(e){r2('mkErr',0,String(e));}}")

        // 合成事件兜底（多数情况 SDK 忽略，但保留无害）
        append("function poke(){try{")
        append("var b=document.getElementById('sendCodeButton');if(!b)return;")
        append("b.tabIndex=0;try{b.focus();}catch(e){}")
        append("try{b.click();}catch(e){}")
        append("try{b.dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,view:window}));}catch(e){}")
        append("try{b.dispatchEvent(new MouseEvent('mousedown',{bubbles:true,cancelable:true,view:window}));}catch(e){}")
        append("try{b.dispatchEvent(new MouseEvent('mouseup',{bubbles:true,cancelable:true,view:window}));}catch(e){}")
        append("try{b.dispatchEvent(new PointerEvent('pointerdown',{bubbles:true}));}catch(e){}")
        append("try{b.dispatchEvent(new PointerEvent('pointerup',{bubbles:true}));}catch(e){}")
        append("}catch(e){r2('pokeErr',0,String(e));}}")

        // 滑动验证：把滑块/滑轨矩形回传原生，由原生注入真实拖拽
        append("window.__slideRect=function(){try{")
        append("var sel=['.nc_iconfont.btn_slide','[class*=btn_slide]','#nc_1_n1z',")
        append("'[id*=nc_][class*=btn]','#aliyunCaptcha_wrapper [class*=drag]','[class*=slider]'];")
        append("var el=null;for(var i=0;i<sel.length;i++){try{el=document.querySelector(sel[i]);if(el&&el.getBoundingClientRect().width>0)break;el=null;}catch(e){}}")
        append("var tr=null;try{tr=document.querySelector('.nc_scale,[class*=track],[class*=scale]');}catch(e){}")
        append("var tc=document.getElementById('captcha-element');")
        append("var er=el?el.getBoundingClientRect():null;")
        append("var rt=tr?tr.getBoundingClientRect():(tc?tc.getBoundingClientRect():null);")
        append("if(!er){r2('slideRect',0,'none');return;}")
        append("r2('slideRect',0,[er.left,er.top,er.width,er.height,(rt?rt.width:300)].join(','));")
        append("}catch(e){r2('slideErr',0,String(e));}};")

        // 初始化 SDK：唯一目的就是拿到 captcha_param
        append("function init(mode,phase){try{")
        append("mk();")
        append("var cfg={SceneId:'1pkmy0x3',prefix:'hk1r5l',mode:mode,")
        append("element:'#captcha-element',button:'#sendCodeButton',language:'cn',")
        append("getInstance:function(){return null;},")
        append("onBizResultCallback:function(){return null;},")
        append("captchaVerifyCallback:function(param){")
        append("if(gotP)return {captchaResult:true,bizResult:true};")
        append("gotP=true;window._pd=true;")
        append("var s='';try{s=typeof param==='string'?param:JSON.stringify(param);}catch(e){s=String(param);}")
        append("r2('capParam',0,s);")
        append("return {captchaResult:true,bizResult:true};}};")
        append("if(mode==='embed'){cfg.slideStyle={width:360,height:44};}")
        append("window.initAliyunCaptcha(cfg);")
        append("r2('sdkInit',0,mode+'/p'+phase);")
        append("var n=0;var t=setInterval(function(){")
        append("if(gotP||window._pd){clearInterval(t);return;}")
        append("n++;poke();")
        append("if(n>=10){clearInterval(t);}")
        append("},600);")
        append("}catch(e){r2('sdkInitErr',0,mode+':'+String(e));}}")

        // 编排：popup 先试，7 秒无回调切 embed（embed 配合原生触摸命中率更高）
        append("function go(){try{")
        append("init('popup',1);env();")
        append("setTimeout(function(){")
        append("if(gotP||window._pd)return;")
        append("r2('retry',0,'popup 无回调，切 embed');")
        append("init('embed',2);")
        append("},7000);")
        append("setTimeout(function(){")
        append("if(gotP||window._pd)return;")
        append("r2('noCapDone',0,'capType='+String(window._capType||'?'));")
        append("},18000);")
        append("}catch(e){r2('goErr',0,String(e));}}")

        // 加载 SDK
        append("function load(){try{")
        append("if(window.initAliyunCaptcha){r2('sdkReady',0,'already');go();return;}")
        append("var s=document.createElement('script');")
        append("s.src='https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js';")
        append("s.onload=function(){r2('sdkLoad',0,'ok');go();};")
        append("s.onerror=function(){r2('sdkErr',0,'script loadfail');};")
        append("document.head.appendChild(s);")
        append("}catch(e){r2('loadErr',0,String(e));}}")

        append("load();")
        append("}catch(e){try{XHX.r('err','0',String(e));}catch(x){}}})();")
    }
}
