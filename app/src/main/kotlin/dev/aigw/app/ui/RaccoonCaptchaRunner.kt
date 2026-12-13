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
 * ## 为什么用 WindowManager 悬浮窗，而不是 Activity
 * 早期用透明 Activity（`Theme.Translucent.NoTitleBar`）承载 WebView，实测有两个问题：
 * 1. **状态栏与底部导航条变黑**。`Theme.Translucent` 家族的 `windowBackground` 是
 *    半透明**黑**（`#80000000`），即使把 `statusBarColor` / `navigationBarColor` 设成
 *    透明、把 `windowBackground` 设成 transparent，部分 ROM 上系统栏仍会按窗口背景着色，
 *    用户看到的就是上下两条黑边。
 * 2. 全屏 Activity 会接管整个窗口，进入/退出时的过渡在视觉上「闪一下」。
 *
 * 悬浮窗方案不创建 Activity、不改变任何系统栏颜色、不进入任务栈，
 * 屏幕上只有一块 alpha≈0 的 WebView，视觉上完全无感。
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

    /** 本地壳页 baseUrl：决定页面 Origin，必须与官方 App 一致。 */
    private const val LOCAL_ORIGIN = "https://localhost/"

    private val lock = Any()
    private var latch: CountDownLatch? = null
    private var result: String? = null

    /**
     * 同步跑一次验证码，返回 `captcha_param`；失败返回 null。
     *
     * **必须在后台线程调用** —— 它会阻塞到验证码完成或超时。
     */
    fun solve(context: Context, root: String, token: String, deviceId: String): String? {
        val app = context.applicationContext ?: context
        if (token.isEmpty()) {
            Log.w(TAG, "缺少 access_token")
            return null
        }
        val l: CountDownLatch
        synchronized(lock) {
            // 上一个还没收尾：直接放行（它的结果会因 latch 被替换而丢弃）
            latch?.countDown()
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
    ) {
        private val ui = Handler(Looper.getMainLooper())
        private var web: WebView? = null
        private var added = false
        /** 是否走的是 Activity 保底路径（收尾时要 finish 那个 Activity）。 */
        private var attachedInActivity = false

        private var btnCx = -1f
        private var btnCy = -1f
        private var tapCount = 0

        @Volatile
        private var gotParam = false
        private var finished = false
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
            // ★ 先查悬浮窗权限，没有就**直接走不需要权限的保底路径**。
            //
            // TYPE_APPLICATION_OVERLAY（窗口类型 2038）需要「显示在其他应用上层」，
            // 而该权限默认关闭。之前这里没查权限，失败后又用**同一个窗口类型**
            // 降级成 1×1 —— 两条路失败条件完全相同，等于没降级。实测：
            //   permission denied for window type 2038
            // 签到直接不可用。
            if (!canDrawOverlays()) {
                Log.i(TAG, "没有悬浮窗权限，改用 Activity 承载（签到可用，可能有系统栏变色）")
                startInActivity()
                return
            }
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm == null) {
                startInActivity()
                return
            }
            val wv = WebView(context)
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

            // 悬浮窗参数：不抢焦点、不改变系统栏、不参与任务栈。
            //   FLAG_NOT_FOCUSABLE      → 不抢输入焦点，用户能继续操作别处
            //   FLAG_NOT_TOUCHABLE      → 不拦截触摸（触摸由 dispatchTouchEvent 内部注入）
            //   FLAG_LAYOUT_IN_SCREEN   → 允许铺到全屏
            //   FLAG_LAYOUT_NO_LIMITS   → 不受系统栏边界限制
            // 类型用 TYPE_APPLICATION_OVERLAY（API 26+），不需要悬浮窗权限是因为
            // 应用在前台时自身窗口之上无需 SYSTEM_ALERT_WINDOW。
            val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                flags,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // 完全透明：不留任何底色，系统栏不受影响
                dimAmount = 0f
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            try {
                wm.addView(wv, lp)
                added = true
            } catch (t: Throwable) {
                // 权限检查通过但 addView 仍失败（部分 ROM 的额外限制）：
                // 走不需要任何权限的 Activity 保底路径。
                Log.w(TAG, "悬浮窗添加失败（$t），改用 Activity 承载")
                runCatching { wv.destroy() }
                web = null
                startInActivity()
                return
            }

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

        /**
         * 保底路径：用 [RaccoonCaptchaHostActivity] 自己的窗口承载 WebView。
         *
         * <p><b>不需要任何权限</b>，代价是窗口背景可能参与系统栏着色
         * （用户看到状态栏/导航条变色），但签到能正常完成。</p>
         */
        private fun startInActivity() {
            RaccoonCaptchaHostActivity.attach(context) { wv ->
                if (wv == null) {
                    finish(null, "无法创建验证码窗口（Activity 启动失败）")
                    return@attach
                }
                web = wv
                attachedInActivity = true
                configure(wv)
                beginInject(wv)
            }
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

        private fun inject(view: WebView?) {
            if (finished || view == null) return
            runCatching { view.evaluateJavascript(buildJs(), null) }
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
                val b = body.orEmpty()
                if (stages.indexOf(kind.orEmpty()) < 0) {
                    stages.append(kind).append(' ')
                }
                ui.post { handle(kind.orEmpty(), b) }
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
                    // 服务端要求滑动等真人交互时，本机做不了，立刻明说而不是干等
                    if (captchaType.isNotEmpty() && captchaType != "TRACELESS") {
                        finish(null, "服务端要求 $captchaType 验证（需人机交互）")
                    }
                }
                "sdkErr" -> finish(null, "验证码 SDK 脚本加载失败（o.alicdn.com 不可达？）")
                "sdkInitErr", "loadErr", "goErr", "mkErr" ->
                    finish(null, "验证码 SDK 初始化失败：$body")
                "noCapDone" -> finish(
                    null,
                    "18s 未拿到 captcha_param：capType=${captchaType.ifEmpty { "?" }} " +
                        "阶段=[${stages.toString().trim()}] 触摸=$tapCount",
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
    private fun buildJs(): String = buildString(4096) {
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
        append("}catch(e){r2('pokeErr',0,String(e));}}")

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
