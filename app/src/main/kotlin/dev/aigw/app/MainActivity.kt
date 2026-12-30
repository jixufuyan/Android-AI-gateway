package dev.aigw.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically

import androidx.compose.animation.core.FastOutSlowInEasing

import androidx.compose.animation.core.LinearEasing

import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.aigw.app.data.CrashReporter
import dev.aigw.app.service.GatewayTileService
import dev.aigw.app.ui.pushPopSpec
import dev.aigw.app.ui.tabContentSpec
import dev.aigw.app.ui.LocalBottomContentPadding
import dev.aigw.app.ui.AppUiState
import dev.aigw.app.ui.ApiSettingsScreen
import dev.aigw.app.ui.CrashLogScreen
import dev.aigw.app.ui.DiagnosticsScreen
import dev.aigw.app.ui.AppViewModel
import dev.aigw.app.ui.AppearanceThemeScreen
import dev.aigw.app.ui.ThemeSettingsScreen
import dev.aigw.app.ui.CustomProviderScreen
import dev.aigw.app.ui.CreditCenterScreen
import dev.aigw.app.ui.HomeScreen
import dev.aigw.app.ui.KeepAliveScreen
import dev.aigw.app.ui.LogsScreen
import dev.aigw.app.ui.MeScreen
import dev.aigw.app.ui.ModelsScreen
import dev.aigw.app.ui.ProviderDetailScreen
import dev.aigw.app.ui.ProviderListScreen
import dev.aigw.app.ui.ProviderCreditsScreen
import dev.aigw.app.ui.ProxyScreen
import dev.aigw.app.ui.ResilienceScreen
import dev.aigw.app.ui.SecurityProtectionScreen
import dev.aigw.app.ui.SubPage
import dev.aigw.app.ui.AccountTransferScreen
import dev.aigw.app.ui.ClientKeysScreen
import dev.aigw.app.ui.ModelPricingScreen
import dev.aigw.app.ui.RequestRewriteScreen
import dev.aigw.app.ui.RoutingGroupsScreen
import dev.aigw.app.ui.TaskCenterScreen
import dev.aigw.app.ui.UsageScreen
import dev.aigw.app.ui.formatBytes
import dev.aigw.app.ui.formatSpeed
import dev.aigw.app.ui.UpdateDownload
import dev.aigw.app.ui.providers.ProviderUiRegistry
import dev.aigw.app.ui.theme.AiGatewayTheme
import dev.aigw.app.ui.theme.AppColors
import dev.aigw.app.ui.theme.LocalAppColors
import dev.aigw.app.ui.theme.UiStyle
import top.yukonga.miuix.kmp.basic.NavigationBarDefaults
import top.yukonga.miuix.kmp.basic.NavigationBarItem

class MainActivity : ComponentActivity() {

    private var viewModel: AppViewModel? = null

    private val gatewayToggledReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 磁贴启停后通知界面刷新（磁贴无法直接触达 ViewModel）
            viewModel?.refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        registerGatewayToggledReceiver()
        setContent {
            val vm: AppViewModel = viewModel(factory = appViewModelFactory())
            viewModel = vm
            val state by vm.state.collectAsStateWithLifecycle()
            AiGatewayTheme(
                dynamicColor = state.dynamicColor,
                themeMode = state.themeMode,
                appColors = AppColors(state.goldStart, state.goldEnd),
                backgroundOverride = state.backgroundOverride,
                uiStyle = state.uiStyle,
                md3Seed = state.md3Seed,
                md3Contrast = state.md3Contrast,
                miuixKeyColor = state.miuixKeyColor,
                miuixPaletteStyle = state.miuixPaletteStyle,
                miuixColorSpec = state.miuixColorSpec,
                miuixDynamicColor = state.miuixDynamicColor,
            ) {
                AppRoot(vm, state)
            }
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(gatewayToggledReceiver) }
        viewModel = null
        super.onDestroy()
    }

    private fun registerGatewayToggledReceiver() {
        val filter = IntentFilter(GatewayTileService.ACTION_GATEWAY_TOGGLED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(gatewayToggledReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(gatewayToggledReceiver, filter)
        }
    }

    private fun appViewModelFactory() = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            AppViewModel(application) as T
    }
}

private enum class Tab(val label: String, val icon: ImageVector) {
    Home("首页", Icons.Filled.Home),
    Providers("供应", Icons.Filled.Person),
    Models("模型", Icons.Filled.Storage),
    Logs("记录", Icons.Filled.History),
    Me("我的", Icons.Filled.Settings),
}

@Composable
private fun AppRoot(viewModel: AppViewModel, state: AppUiState) {
    var tab by remember { mutableStateOf(Tab.Home) }
    var subPage by remember { mutableStateOf<SubPage?>(null) }
    // 退出动画期间要保留「正在退出的那一页」：subPage 一旦置 null，
    // 下面的 when 会命中 else -> {}，滑走的只是一个空容器，页面内容瞬间消失。
    // 用 LaunchedEffect 在组合之外同步，避免「组合中写状态」引发额外重组。
    val lastSubPage = remember { mutableStateOf<SubPage?>(null) }
    LaunchedEffect(subPage) {
        if (subPage != null) lastSubPage.value = subPage
    }
    // 上次崩溃过就直接打开崩溃页：用户重进时最想看的就是「为什么崩了」
    var crashChecked by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }
    // 玻璃采样状态：内容层写入，底栏读取
    val hazeState = remember { HazeState() }
    // 拿在组合上下文里，不能在 LaunchedEffect 的挂起体里调 @Composable
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        if (!crashChecked) {
            crashChecked = true
            // 只看「本次启动之前」写过的那一份：崩溃发生在上一进程，应用私有目录里的
            // 最新文件就是它。消费一次后不再自动跳，避免每次启动都堵在崩溃页。
            val latest = CrashReporter.list(context).firstOrNull()
            if (latest != null && CrashReporter.consumeAutoOpen(context, latest)) {
                // 直接落到反馈页：崩溃后用户真正要的是「把现场交给作者」，
                // 反馈页里能看到崩溃堆栈，也一键能打包提交；单看堆栈还要自己找地方发。
                subPage = SubPage.Diagnostics
            }
        }
    }
    LaunchedEffect(state.notice) {
        if (state.notice.isNotEmpty()) {
            snackbarHostState.showSnackbar(state.notice)
            viewModel.consumeNotice()
        }
    }
    LaunchedEffect(state.busy) {
        if (state.busy.isNotEmpty()) snackbarHostState.showSnackbar(state.busy)
    }

    // 系统返回与页内返回按钮同层级：二级页回它的上级，其余回主 tab
    BackHandler(enabled = subPage != null) {
        subPage = when (val page = subPage) {
            is SubPage.ProviderCredits -> SubPage.CreditCenter
            SubPage.AppearanceTheme -> SubPage.ThemeSettings
            is SubPage.CustomProviderEdit ->
                page.key?.let { SubPage.ProviderDetail(ProviderUiRegistry.CUSTOM_PREFIX + it) }
            else -> null
        }
    }

    // 二级页隐藏底栏，但主页面布局必须保持不变：底栏隐藏期间视口变高，
    // 返回时 LazyColumn 像素偏移不变，卡片会被底栏遮半截（真实踩过）。
    // 所以内容 padding 恒按「底栏可见」计算，隐藏期间多出的留白被二级页盖住，不可见。
    val showBottomBar = subPage == null
    // Miuix / MD3 各自有官方底栏，不再叠加悬浮玻璃栏（那套是为黑金风格做的）
    val miuix = state.uiStyle == UiStyle.Miuix
    val md3 = state.uiStyle == UiStyle.Md3
    val floatingNav = state.floatingNavBar && state.uiStyle == UiStyle.Default
    CompositionLocalProvider(LocalBottomContentPadding provides if (floatingNav) 78.dp else 0.dp) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        // 悬浮底栏时让内容铺到屏幕底部，由导航栏自己层叠在上面；
        // 同时给内容区留出底栏高度，避免最后一屏内容被玻璃盖住。
        contentWindowInsets = if (floatingNav) WindowInsets(0) else ScaffoldDefaults.contentWindowInsets,
        bottomBar = {
            // 二级页隐藏底栏：淡出/淡入跟随二级页滑入滑出（不直接移除），
            // 过渡期间不会露出主页面底部的空白；主页面布局已冻结
            // （boxBottom/78dp 恒定），底栏槽位高度变化不影响列表滚动位置。
            //
            // 动效细节（之前只有 200ms 线性淡入淡出，返回时看起来很生硬）：
            //  · 入场：从下方 40% 自身高度滑上来 + 淡入，300ms，时长略长于二级页 280ms 的滑出，
            //    让「页面滑走」先完成、底栏再落位，视线有先后而不是两件事挤在一起。
            //  · 出场：直接淡出 160ms 且不加位移——二级页正在从右侧盖上来，
            //    底栏若同时往下掉会在接缝处闪出一块背景色。
            AnimatedVisibility(
                visible = subPage == null,
                enter = slideInVertically(
                    initialOffsetY = { it * 2 / 5 },
                    animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
                ) + fadeIn(
                    animationSpec = tween(durationMillis = 240, easing = LinearEasing),
                ),
                exit = fadeOut(
                    animationSpec = tween(durationMillis = 160, easing = LinearEasing),
                ),
                label = "bottomBar",
            ) {
                if (floatingNav) {
                    FloatingNavBar(tab, subPage, hazeState, onSelect = { item ->
                        subPage = null
                        tab = item
                        if (item == Tab.Models) viewModel.ensureModelsLoaded()
                    })
                } else if (miuix) {
                    MiuixNavBar(tab, subPage, onSelect = { item ->
                        subPage = null
                        tab = item
                        if (item == Tab.Models) viewModel.ensureModelsLoaded()
                    })
                } else {
                    DockedNavBar(tab, subPage, onSelect = { item ->
                        subPage = null
                        tab = item
                        if (item == Tab.Models) viewModel.ensureModelsLoaded()
                    })
                }
            }
        },
    ) { insets ->
        // 内容区底部留白**必须恒定**，否则列表会被顶上去。
        //
        // 踩过的两个坑（同一个症状：滑到底 → 进二级页 → 返回，最后一项被底栏盖住）：
        //
        // ① 最早直接写 `padding(bottom = insets.calculateBottomPadding())`。
        //    底栏是 AnimatedVisibility 滑入的，动画期间 Scaffold 量到的 bottomBar 高度
        //    从 0 逐渐增长，于是返回瞬间采到的是「只有导航条那一截」的小值。
        //
        // ② 后来改成「只记上一次 > 0 的值」，仍然不对 —— 因为问题的本质不是
        //    「采样时机」，而是 **boxBottom 在 subPage 期间会变**：
        //      subPage != null → 底栏淡出 → bottomBar 槽位高度变 0
        //                       → insets 只剩导航条高度 → boxBottom 变小
        //      subPage == null → 底栏回来 → insets 变成底栏高度 → boxBottom 变大
        //    内容区高度这一涨一落，verticalScroll 会把滚动位置钳制到新的最大偏移，
        //    用户看到的就是「返回后列表整体下移、最后一项被盖住」。
        //
        // 正解：padding 只认「底栏可见时的完整高度」，且**只增不减**。
        // 底栏淡出期间继续按旧值留白（多出的空白被二级页盖住，看不见），
        // 返回时内容区高度一点没变，滚动位置自然不动。
        val insetsBottom = insets.calculateBottomPadding()
        var stableBottom by remember { mutableStateOf(0.dp) }
        // 首次进入时底栏也在做入场动画（从下方滑上来），第一帧量到的高度偏小。
        // 等它落位（320ms > 入场 300ms）再开始采样，之后只增不减。
        var barMeasurable by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(320)
            barMeasurable = true
        }
        // 只在「底栏在 + 已落位」时更新；只增不减，动画中间的小值不会把值拉低
        if (showBottomBar && barMeasurable && insetsBottom > stableBottom) {
            stableBottom = insetsBottom
        }
        // 关键：不再区分 showBottomBar，始终用 stableBottom。
        // 底栏淡出期间多出来的留白被二级页盖住，看不见；
        // 返回时内容区高度没变过，滚动位置就不会被钳制。
        val boxBottom = stableBottom
        // 外层满屏盒：二级页覆盖层画在这里，能盖住主页面底部冻结的留白与导航条区域
        Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                // 悬浮底栏时内容**铺满全屏**，不因 insets 向上抬：
                // 否则底栏背后是一片空白背景，玻璃无像素可采样，看起来就是完全没模糊。
                .then(
                    if (floatingNav) {
                        Modifier.hazeSource(hazeState)
                    } else {
                        Modifier.padding(bottom = boxBottom)
                    },
                ),
        ) {
            // 主 tab 页面常驻组合：二级页用覆盖层盖在上面，返回时列表滚动位置不丢
            // （AnimatedContent 切换会销毁重建页面，LazyColumn 滚动位置跟着丢）
            MainTabs(
                viewModel = viewModel,
                state = state,
                tab = tab,
                onTab = { newTab ->
                    subPage = null
                    tab = newTab
                    if (newTab == Tab.Models) viewModel.ensureModelsLoaded()
                },
                onSubPage = { subPage = it },
            )
        }
        // 二级页覆盖层：填满整个内容区（含主页面底部冻结的留白与导航条区域），
        // 滑入盖在主 tab 上，返回滑出。
        //
        // 时间轴（返回）：二级页 220ms 滑出 → 底栏 300ms 滑入（稍晚落位）。
        // 二级页滑出比底栏入场快一点，视觉上是「先让开、再归位」，不会两件事糊在一起。
        AnimatedVisibility(
                visible = subPage != null,
                enter = slideInHorizontally(
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                ) { it } + fadeIn(animationSpec = tween(durationMillis = 180)),
                exit = slideOutHorizontally(
                    animationSpec = tween(durationMillis = 220, easing = FastOutLinearInEasing),
                ) { it } + fadeOut(animationSpec = tween(durationMillis = 160)),
                label = "subPage",
            ) {
                // 用 lastSubPage 而不是 subPage：subPage 置 null 后这里仍是「刚退出的那一页」，
                // 滑出动画期间内容是完整的，不会先变空白再滑走。
                when (val page = lastSubPage.value) {
                is SubPage.ProviderDetail -> ProviderDetailScreen(
                    providerId = page.providerId,
                    state = state,
                    viewModel = viewModel,
                    onBack = { subPage = null },
                    onEditCustom = { subPage = SubPage.CustomProviderEdit(it.removePrefix("custom:")) },
                )

                is SubPage.CustomProviderEdit -> CustomProviderScreen(
                    existing = state.customProviders.firstOrNull { it.key == page.key },
                    existingKeys = page.key
                        ?.let { key -> state.accountsOf("${ProviderUiRegistry.CUSTOM_PREFIX}$key") }
                        ?.map { viewModel.accountApiKey("${ProviderUiRegistry.CUSTOM_PREFIX}${page.key}", it.uid) }
                        ?.filter { it.isNotEmpty() }
                        .orEmpty(),
                    onSave = {
                        viewModel.saveCustomProvider(it)
                        subPage = SubPage.ProviderDetail(it.providerId)
                    },
                    onDelete = {
                        viewModel.removeCustomProvider(it)
                        subPage = null
                    },
                    onFetchModels = { baseUrl, apiKey, onResult ->
                        viewModel.fetchCustomModels(baseUrl, apiKey, onResult)
                    },
                    onBack = {
                        subPage = page.key?.let { SubPage.ProviderDetail(ProviderUiRegistry.CUSTOM_PREFIX + it) }
                    },
                )

                SubPage.Usage -> UsageScreen(state, viewModel) { subPage = null }
                SubPage.TaskCenter -> TaskCenterScreen(
                    state = state,
                    viewModel = viewModel,
                    onOpenProviders = {
                        // 空态里的「去供应商页」：切回供应商 tab，并关掉这个二级页
                        tab = Tab.Providers
                        subPage = null
                    },
                    onBack = { subPage = null },
                )
                SubPage.CreditCenter -> CreditCenterScreen(
                    state = state,
                    onOpen = { subPage = SubPage.ProviderCredits(it) },
                    onBack = { subPage = null },
                )
                is SubPage.ProviderCredits -> ProviderCreditsScreen(
                    providerId = page.providerId,
                    state = state,
                    viewModel = viewModel,
                    onBack = { subPage = SubPage.CreditCenter },
                )
                SubPage.KeepAlive -> KeepAliveScreen(state, viewModel) { subPage = null }
                SubPage.Proxy -> ProxyScreen(state, viewModel) { subPage = null }
                SubPage.ApiSettings -> ApiSettingsScreen(state, viewModel) { subPage = null }
                SubPage.SecurityProtection -> SecurityProtectionScreen(state, viewModel) { subPage = null }
                SubPage.Resilience -> ResilienceScreen(state, viewModel) { subPage = null }
                SubPage.AppearanceTheme -> AppearanceThemeScreen(state, viewModel) { subPage = SubPage.ThemeSettings }
                SubPage.ThemeSettings -> ThemeSettingsScreen(
                    state = state,
                    viewModel = viewModel,
                    onOpenColors = { subPage = SubPage.AppearanceTheme },
                    onBack = { subPage = null },
                )
                SubPage.AccountTransfer -> AccountTransferScreen(state, viewModel) { subPage = null }
                SubPage.ClientKeys -> ClientKeysScreen(state, viewModel) { subPage = null }
                SubPage.RoutingGroups -> RoutingGroupsScreen(state, viewModel) { subPage = null }
                SubPage.ModelPricing -> ModelPricingScreen(state, viewModel) { subPage = null }
                SubPage.RequestRewrite -> RequestRewriteScreen(state, viewModel) { subPage = null }
                SubPage.CrashLog -> CrashLogScreen { subPage = null }
                SubPage.Diagnostics -> DiagnosticsScreen(viewModel) { subPage = null }
                else -> {}
                }
            }
        }
    }
    }

    // 「稍后」只在本次会话内生效：关掉后仍可用「检查更新」重新拉出更新弹窗
    var updatePromptDismissed by remember(state.updateInfo?.version) { mutableStateOf(false) }
    val download = state.updateDownload
    val updateBusy = download is UpdateDownload.Probing || download is UpdateDownload.Downloading
    // 当前安装包能否自己装 APK（旧版本含 v2.13.1 缺 REQUEST_INSTALL_PACKAGES，必然装不了）
    val canSelfInstall = viewModel.canInstallUpdate()
    state.updateInfo?.takeIf { !updatePromptDismissed }?.let { info ->
        AlertDialog(
            onDismissRequest = { if (!updateBusy) updatePromptDismissed = true },
            title = { Text("发现新版本 ${info.version}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!canSelfInstall) {
                        // 旧版本（含 v2.13.1）缺少 REQUEST_INSTALL_PACKAGES，应用内安装必然失败
                        Text(
                            "已更新至 v2.13.1 版本的用户需点击项目仓库下载更新，因为应用内更新有 bug",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Text(
                        "更新日志",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (info.notes.isEmpty()) {
                        Text(
                            "该版本没有提供更新说明。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = info.notes,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                    // 应用内更新的进度就摆在更新日志下方，不另开页面
                    when (download) {
                        is UpdateDownload.Probing -> Text(
                            "正在测速直连与国内镜像…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        is UpdateDownload.Downloading -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "${download.source} · ${formatBytes(download.downloaded)} / ${formatBytes(download.total)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            LinearProgressIndicator(
                                progress = {
                                    if (download.total <= 0) 0f
                                    else (download.downloaded.toFloat() / download.total).coerceIn(0f, 1f)
                                },
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                            )
                            Text(
                                "${formatSpeed(download.bytesPerSecond)} · ${download.threads} 线程并发",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        is UpdateDownload.Ready -> Text(
                            if (canSelfInstall) {
                                "安装包已就绪（${download.source}），点「安装」完成更新。"
                            } else {
                                "本版本无法应用内安装，请点下方「到仓库下载」手动更新。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        is UpdateDownload.Failed -> Text(
                            "下载失败：${download.reason}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        null -> Unit
                    }
                }
            },
            confirmButton = {
                when (download) {
                    is UpdateDownload.Ready -> TextButton(onClick = {
                        // 自身包装不了时系统安装器根本不会被唤起，直接给用户可行的出路
                        if (canSelfInstall) viewModel.installUpdate() else viewModel.openReleasePage(info.url)
                    }) { Text(if (canSelfInstall) "安装" else "到仓库下载") }
                    is UpdateDownload.Failed, null -> TextButton(onClick = {
                        if (info.apkUrl == null) viewModel.openReleasePage(info.url) else viewModel.downloadUpdate(info)
                    }) { Text(if (info.apkUrl == null) "前往下载" else "应用内更新") }
                    else -> TextButton(onClick = { viewModel.cancelUpdateDownload() }) { Text("取消下载") }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (updateBusy) viewModel.cancelUpdateDownload()
                    updatePromptDismissed = true
                }) { Text("稍后") }
            },
        )
    }
}

/**
 * Miuix 风格的底栏：HyperOS 的图标 + 文字，选中项加粗并换成强调色。
 *
 * 不只换色：HyperOS 底栏带顶部细分隔线、图标更大，选中态用强调色而非金色。
 */
@Composable
private fun MiuixNavBar(tab: Tab, subPage: SubPage?, onSelect: (Tab) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val unselected = MaterialTheme.colorScheme.onSurfaceVariant
    top.yukonga.miuix.kmp.basic.NavigationBar {
        Tab.entries.forEach { item ->
            NavigationBarItem(
                selected = subPage == null && tab == item,
                onClick = { onSelect(item) },
                icon = item.icon,
                label = item.label,
                colors = NavigationBarDefaults.navigationBarItemColors(
                    unselectedContentColor = unselected,
                    selectedContentColor = primary,
                ),
            )
        }
    }
}

/**
 * MD3 风格的底栏：按 Material 3 Navigation Bar 官方令牌渲染。
 *
 * 容器取 surfaceContainer，选中项用 secondaryContainer 指示器 + onSecondaryContainer 图标 +
onSurface 文字，未选中为 onSurfaceVariant（均为 M3 默认色）。
 */
@Composable
private fun Md3NavBar(tab: Tab, subPage: SubPage?, onSelect: (Tab) -> Unit) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Tab.entries.forEach { item ->
            NavigationBarItem(
                selected = subPage == null && tab == item,
                onClick = { onSelect(item) },
                icon = { Icon(item.icon, contentDescription = item.label) },
                label = { Text(item.label) },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                    indicatorColor = MaterialTheme.colorScheme.secondaryContainer,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            )
        }
    }
}

/** 贴边底栏（默认）。 */
@Composable
private fun DockedNavBar(tab: Tab, subPage: SubPage?, onSelect: (Tab) -> Unit) {
    val selectedGold = LocalAppColors.current.goldStart
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        Tab.entries.forEach { item ->
            NavigationBarItem(
                selected = subPage == null && tab == item,
                onClick = { onSelect(item) },
                icon = { Icon(item.icon, contentDescription = item.label) },
                label = { Text(item.label) },
                colors = NavigationBarItemDefaults.colors(
                    indicatorColor = Color.Transparent,
                    selectedIconColor = selectedGold,
                    selectedTextColor = selectedGold,
                    unselectedIconColor = Color(0xFF777777),
                    unselectedTextColor = Color(0xFF777777),
                ),
            )
        }
    }
}
/**
 * 悬浮底栏：iOS 26 液态玻璃胶囊。
 *
 * 形状是**胶囊**（Pill）：圆角半径 = 高度的一半，所以不写固定 dp，而是用 [CircleShape]；
 * 宽度也不铺满，而是按内容收缩后居中——iOS 的悬浮栏就是一条“分频团”，
 * 铺满整屏再加圆角矩形看起来完全不是那个东西。
 */
@Composable
private fun FloatingNavBar(tab: Tab, subPage: SubPage?, haze: HazeState, onSelect: (Tab) -> Unit) {
    val selectedGold = LocalAppColors.current.goldStart
    val isLight = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val tintAlpha = if (isLight) 0.18f else 0.14f
    val surfaceColor = MaterialTheme.colorScheme.surface
    // 2.x 的 Style 按引用比较，每次重组新建会反复替换节点，必须 remember。
    val glassStyle = remember(surfaceColor, tintAlpha) {
        HazeBlurStyle {
            backgroundColor(Color.Transparent)
            blurRadius(40.dp)
            noiseFactor(0.04f)
            colorEffects(
                listOf(
                    HazeColorEffect.tint(surfaceColor.copy(alpha = tintAlpha)),
                ),
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .width(IntrinsicSize.Max)
                .shadow(
                    elevation = 16.dp,
                    shape = CircleShape,
                    ambientColor = Color.Black.copy(alpha = 0.30f),
                    spotColor = Color.Black.copy(alpha = 0.40f),
                )
                .clip(CircleShape)
                // 玻璃本体：模糊背景 + 极浅色调。不透明度必须低，
                // 否则实色会把模糊盖住，看上去就是一块普通半透明底。
                .hazeBlur(
                    input = HazeInput.Sources(haze),
                    style = glassStyle,
                )
                .drawWithContent {
                    drawContent()
                    // 胶囊内描边：玻璃边缘的一圈亮线
                    val border = 1.dp.toPx()
                    drawRoundRect(
                        color = Color.White.copy(alpha = if (isLight) 0.60f else 0.20f),
                        topLeft = Offset(border / 2f, border / 2f),
                        size = Size(size.width - border, size.height - border),
                        cornerRadius = CornerRadius(size.height / 2f),
                        style = Stroke(width = border),
                    )
                    // 顶部高光：胶囊上半部分被照亮，且只在水平方向也渐变，不糊满整条
                    val highlightHeight = size.height * 0.55f
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = if (isLight) 0.55f else 0.18f),
                                Color.Transparent,
                            ),
                            startY = 0f,
                            endY = highlightHeight,
                        ),
                        size = Size(size.width, highlightHeight),
                    )
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Tab.entries.forEach { item ->
                    val selected = subPage == null && tab == item
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            // 选中项用一层极淡的亮色“胶囊内胶囊”，而不是改文字颜色
                            .background(
                                if (selected) {
                                    LocalAppColors.current.goldStart.copy(alpha = if (isLight) 0.16f else 0.20f)
                                } else {
                                    Color.Transparent
                                },
                            )
                            .clickable { onSelect(item) }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                            tint = if (selected) selectedGold else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                        // 只给选中项显示文字，未选中只留图标：这才是 iOS 胶囊栏的形态
                        if (selected) {
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = selectedGold,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 主 Tab 页面：切换时按索引方向做小幅滑移 + 淡入淡出。 */
@Composable
private fun MainTabs(
    viewModel: AppViewModel,
    state: AppUiState,
    tab: Tab,
    onTab: (Tab) -> Unit,
    onSubPage: (SubPage?) -> Unit,
) {
    AnimatedContent(
        targetState = tab,
        transitionSpec = { tabContentSpec { it.ordinal } },
        label = "tab",
    ) { page ->
        when (page) {
            Tab.Home -> HomeScreen(
                state = state,
                viewModel = viewModel,
                openTaskCenter = { onSubPage(SubPage.TaskCenter) },
                openLogs = { onTab(Tab.Logs) },
                openUsage = { onSubPage(SubPage.Usage) },
            )
            Tab.Providers -> ProviderListScreen(
                state = state,
                onOpen = { onSubPage(SubPage.ProviderDetail(it)) },
                onAddCustom = { onSubPage(SubPage.CustomProviderEdit(null)) },
            )
            Tab.Models -> ModelsScreen(state, viewModel)
            Tab.Logs -> LogsScreen(state, viewModel)
            Tab.Me -> MeScreen(state, viewModel, open = { onSubPage(it) })
        }
    }
}
