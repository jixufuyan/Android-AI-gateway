package dev.aigw.app.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout

/**
 * 小浣熊验证码的**保底承载**：一个几乎透明的 Activity。
 *
 * <h3>为什么需要它</h3>
 * 首选方案是把 WebView 挂 {@code TYPE_APPLICATION_OVERLAY} 悬浮窗（不改变系统栏、
 * 不进任务栈，视觉上完全无感）。但那个窗口类型需要「显示在其他应用上层」权限，
 * 而该权限**默认关闭**，要用户手动去系统设置开。
 *
 * <p>没有权限时如果还硬用同一个窗口类型，两条路会一起失败——实测：
 * {@code permission denied for window type 2038}，签到直接不可用。</p>
 *
 * <p>所以这条保底路径改用 <b>Activity 自己的窗口</b>，它<b>不需要任何权限</b>。
 * 代价是窗口背景可能参与系统栏着色（用户看到状态栏/导航条变色），
 * 但签到能正常完成。想完全无痕请去设置页开悬浮窗权限。</p>
 */
class RaccoonCaptchaHostActivity : Activity() {

    companion object {
        private const val EXTRA_ROOT = "root"
        private const val EXTRA_TOKEN = "token"
        private const val EXTRA_DEVICE = "device"

        /**
         * 启动并等待 Activity 就绪，返回挂好的 WebView。
         *
         * 由 [RaccoonCaptchaRunner] 在**没有悬浮窗权限**时调用。
         * 调用方负责之后的一切（加载页面、注入脚本、收尾）。
         */
        /**
         * 启动宿主 Activity，交出**它自己**（带主题的 Context）。
         *
         * <p>为什么要交出 Activity 而不是 Application：用 Application context 创建
         * WebView 时，它没有关联的窗口与主题，部分 ROM 上渲染环境不完整 ——
         * 表现为脚本注入成功但页面 JS 跑不起来，验证码永远拿不到。</p>
         *
         * <p>调用方拿到这个 Context 后自己决定把 WebView 挂悬浮窗还是挂这里。</p>
         */
        fun attach(context: Context, onReady: (RaccoonCaptchaHostActivity?) -> Unit) {
            val app = context.applicationContext ?: context
            pending = onReady
            try {
                app.startActivity(
                    Intent(app, RaccoonCaptchaHostActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (t: Throwable) {
                pending = null
                onReady(null)
            }
        }

        /** 待交付的回调（同一时刻只跑一个签到）。 */
        private var pending: ((RaccoonCaptchaHostActivity?) -> Unit)? = null

        /** 收尾：让 Activity 自己结束。 */
        fun finishHost() {
            current?.finish()
            current = null
        }

        private var current: RaccoonCaptchaHostActivity? = null
    }

    private var web: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 窗口铺满 + 全透明：让 SDK 看到一个正常尺寸的可见容器，
        // 同时对用户几乎不可见。alpha 不能是 0（opacity:0 会被判不可见，
        // 验证码组件因此不初始化）。
        window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0x00000000))
            setDimAmount(0f)
            statusBarColor = android.graphics.Color.TRANSPARENT
            navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                isStatusBarContrastEnforced = false
                isNavigationBarContrastEnforced = false
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                setDecorFitsSystemWindows(false)
            }
            addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // ★ 关键：窗口必须**不拦截触摸**。
            //
            // 这是一个全屏窗口，如果可触摸，它会把主界面（含批量签到结果弹窗）
            // 的所有点击都吃掉 —— 用户看到弹窗出现了，但「知道了」点不动。
            // 实测就是这个现象。
            //
            // FLAG_NOT_TOUCHABLE 让触摸事件穿透到下层窗口，
            // 验证码需要的触摸由 WebView.dispatchTouchEvent 内部注入，不依赖系统分发。
            addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }

        // 窗口保持**全屏**（不缩成 1×1）：
        // WebView 需要一个真实尺寸的渲染表面，1×1 会让它不绘制，
        // 验证码 SDK 也就不会初始化。全屏 + 完全透明 + NOT_TOUCHABLE，
        // 视觉上看不见、触摸也穿透到下层界面。
        //
        // 之所以不缩窗口，是因为「不可见」和「不渲染」是两件事：
        // alpha/透明只是画不出来，尺寸为 0 则根本不创建渲染表面。

        // 这里**不**自己建 WebView：只把自己（带主题的 Context）交给调用方，
        // 由它决定挂悬浮窗还是挂在这个 Activity 上。
        setContentView(FrameLayout(this))
        current = this
        val cb = pending
        pending = null
        cb?.invoke(this)
    }

    override fun onResume() {
        super.onResume()
        runCatching { overridePendingTransition(0, 0) }
    }

    override fun onDestroy() {
        // 只解引用，不 destroy：SDK 可能还在跑，销毁 WebView 会把它打断。
        // 真正的回收交给 RaccoonCaptchaRunner 的收尾逻辑。
        web = null
        if (current === this) {
            current = null
        }
        super.onDestroy()
    }
}
