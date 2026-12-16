package dev.aigw.app.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.app.ui.providers.ProviderUiRegistry
/**
 * 供应商详情：登录入口 + 账号列表 + 专属设置。
 *
 * 账号卡片里的「专属信息区」由该供应商自己的 UI 组件渲染（[ProviderUiRegistry]），
 * 所以这里不需要认识设备指纹、签到、兑换码这些概念。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProviderDetailScreen(
    providerId: String,
    state: AppUiState,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onEditCustom: (String) -> Unit,
) {
    val ui = remember(providerId) { ProviderUiRegistry.require(providerId) }
    val info = state.providerOf(providerId)
    val accounts = state.accountsOf(providerId)

    // 缓存回调集合：30+ 个 lambda 每次重组重建会让账号卡片永远无法跳过重组。
    // creditPacks/taskLists 随 state 变化，用 rememberUpdatedState 读取最新值。
    val creditPacks = rememberUpdatedState(state.creditPacks)
    val taskLists = rememberUpdatedState(state.taskLists)
    val pointsBills = rememberUpdatedState(state.pointsBills)
    // 应用内网页登录的当前供应商（非空时整页被登录页覆盖，目前只有百度搭子）
    val activeLogin = remember { mutableStateOf("") }
    // 智谱清言：独立 Activity（Compose 容器里 agentmore 渲染白屏，Activity 模式已验证可用）
    val context = LocalContext.current
    val chatglmLoginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val payload = result.data?.getStringExtra(ChatglmLoginActivity.EXTRA_PAYLOAD).orEmpty()
        if (payload.isNotEmpty()) {
            viewModel.completeCookieLogin("chatglm", payload)
        }
    }
    // 玻尔：独立 Activity（Compose AndroidView 里 WebView 白屏，Activity 模式与智谱清言同款）
    val bohrLoginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val payload = result.data?.getStringExtra(BohrLoginActivity.EXTRA_PAYLOAD).orEmpty()
        if (payload.isNotEmpty()) {
            viewModel.completeCookieLogin("bohr", payload)
        }
    }
    // 小浣熊：内置 WebView 登录页，返回的回调链接走与粘贴导入同一条换取链路
    val raccoonLoginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val payload = result.data?.getStringExtra(RaccoonLoginActivity.EXTRA_PAYLOAD).orEmpty()
        if (payload.isNotEmpty()) {
            viewModel.importCredentials("raccoon", payload)
        }
    }
    val actions = remember(viewModel, providerId) {
        ProviderUiActions(
            // 登录一律交给系统浏览器：本机 WebView 渲染异常（整页缩放错乱、输入框文字镜像），
            // 网关会在本地临时监听回调端口接住登录结果。
            onWebLogin = { id, region -> viewModel.beginBrowserLogin(id, region) },
            onDeviceLogin = { id, region -> viewModel.beginDeviceLogin(id, region) },
            onSmsLogin = { id, phone, code, ccode, onResult ->
                if (code.isEmpty()) {
                    viewModel.sendSmsCode(id, phone, ccode, onResult)
                } else {
                    viewModel.smsLogin(id, phone, code, ccode, onResult)
                }
            },
            onLoginWebView = {
                id ->
                if (id == "chatglm") {
                    // 智谱清言：独立 Activity 自己清旧登录态，不走 cookie 罐预清。
                    // 把已导入账号的 uid 一起带过去：轮询到的还是旧账号时不自动返回，
                    // 否则一打开就被旧登录态顶回去（重复导入同一账号），永远加不了新账号
                    val intent = Intent(context, ChatglmLoginActivity::class.java)
                    intent.putExtra(
                        ChatglmLoginActivity.EXTRA_EXISTING_UIDS,
                        accounts.joinToString(",") { it.uid },
                    )
                    chatglmLoginLauncher.launch(intent)
                } else if (id == "raccoon") {
                    // 小浣熊：内置 WebView（系统浏览器接不住 127.0.0.1 回环回调）
                    raccoonLoginLauncher.launch(Intent(context, RaccoonLoginActivity::class.java))
                } else if (id == "dumate") {
                    // 先清 cookie 罐再进登录页：罐里旧登录态会让新登录拿到
                    // 对不上设备指纹的凭证，表现为「登录成功却换不到 token」
                    DumateLoginWebView.clearJar()
                    activeLogin.value = id
                } else if (id == "bohr") {
                    // 玻尔：独立 Activity（同智谱清言——Compose AndroidView 里 WebView 白屏）
                    val intent = Intent(context, BohrLoginActivity::class.java)
                    intent.putExtra(
                        BohrLoginActivity.EXTRA_EXISTING_UIDS,
                        accounts.joinToString(",") { it.uid },
                    )
                    bohrLoginLauncher.launch(intent)
                } else {
                    viewModel.notice("该供应商不支持网页登录")
                }
            },
            onImport = { id, raw -> viewModel.importCredentials(id, raw) },
            onAddCustomAccount = { id, nickname, apiKey, models -> viewModel.addCustomAccount(id, nickname, apiKey, models) },
            onRenameAccount = { id, uid, nickname -> viewModel.renameAccount(id, uid, nickname) },
            accountApiKeyOf = { id, uid -> viewModel.accountApiKey(id, uid) },
            customModelsOf = { id -> viewModel.customModels(id) },
            customBaseUrlOf = { id -> viewModel.customBaseUrl(id) },
            onFetchCustomModels = { baseUrl, apiKey, onResult ->
                viewModel.fetchCustomModels(baseUrl, apiKey, onResult)
            },
            onRefreshCredits = { id, uid -> viewModel.refreshCredits(id, uid) },
            onAction = { id, uid, action, payload -> viewModel.performAction(id, uid, action, payload) },
            onToggleAccount = { id, uid, enabled -> viewModel.setAccountEnabled(id, uid, enabled) },
            onRemoveAccount = { id, uid -> viewModel.removeAccount(id, uid) },
            onUpdateSecret = { id, uid, secret, notice ->
                viewModel.updateAccountSecret(id, uid, secret)
                viewModel.notice(notice)
            },
            deviceIdOf = { id, uid -> viewModel.deviceIdOf(id, uid) },
            regionOf = { id, uid -> viewModel.accountRegion(id, uid) },
            providerOptionOf = { id, key, fallback -> viewModel.providerOption(id, key, fallback) },
            onUpdateProviderOption = { id, key, value -> viewModel.updateProviderOption(id, key, value) },
            creditPacksOf = { id, uid ->
                creditPacks.value["$id/$uid"].orEmpty()
            },
            onLoadCreditPacks = { id, uid -> viewModel.loadCreditPacks(id, uid) },
            taskListOf = { id, uid -> taskLists.value["$id/$uid"] },
            onLoadTaskList = { id, uid -> viewModel.loadTaskList(id, uid) },
            pointsBillsOf = { id, uid -> pointsBills.value["$id/$uid"] },
            onLoadPointsBills = { id, uid -> viewModel.loadPointsBills(id, uid) },
            onRegenerateDeviceId = { id, uid -> viewModel.regenerateDeviceId(id, uid) },
            onSetDeviceId = { id, uid, value -> viewModel.setDeviceId(id, uid, value) },
            onNotice = { viewModel.notice(it) },
            onMoveAccountPriority = { id, uid, up -> viewModel.moveAccountPriority(id, uid, up) },
        )
    }

    // 供应商级设置（启停/默认模型）：engine 侧带缓存，读它不会每帧打盘
    val providerSettings = viewModel.providerSettings(providerId)
    var defaultModel by remember(providerSettings.defaultModel) {
        mutableStateOf(providerSettings.defaultModel)
    }
    val providerModels = remember(state.models, providerId) {
        state.models.filter { it.providerId == providerId }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    PageScaffold(
        title = info?.displayName ?: providerId,
        subtitle = "${accounts.size} 个账号 · 可用 ${accounts.count { it.usable }}",
        leading = {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "返回",
                tint = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier
                    .clickable(onClick = onBack)
                    .padding(6.dp),
            )
        },
        actions = {
            if (providerId.startsWith(ProviderUiRegistry.CUSTOM_PREFIX)) {
                Icon(
                    Icons.Filled.Edit,
                    contentDescription = "编辑供应商",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { onEditCustom(providerId) }
                        .padding(6.dp),
                )
            }
        },
    ) {
        // LoginEntry 自带卡片，这里不再包一层，避免双层卡片
        ui.LoginEntry(accounts, actions)

        // 账号列表由供应商组件自管（如 WorkBuddy 按国内外分区）时，不再重复渲染通用账号卡
        if (accounts.isNotEmpty() && !ui.managesOwnAccounts) {
            SectionCard(enterIndex = 0) {
                SectionLabel("账号")
                PagedAccountList(accounts, keyOf = { it.uid }) { pageIndex, account ->
                    AccountRow(account, ui, actions, index = pageIndex)
                }
                OutlineActionButton("刷新额度") { actions.onRefreshCredits(providerId, null) }
            }
        }

        // 供应商级设置：启停与默认模型。与页面末尾的「供应商专属设置」区分开，
        // 后者由各家 ProviderUi 按需实现（默认实现为空，7 家目前都没用上）。
        SectionCard {
            SectionLabel("供应商设置")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("启用该供应商")
                    Text(
                        text = "停用后不参与模型目录与路由（账号与登录状态保留）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                AppSwitch(
                    checked = providerSettings.enabled,
                    onCheckedChange = { enabled ->
                        viewModel.updateProviderSettings(providerId, providerSettings.copy(enabled = enabled))
                    },
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            AppTextField(
                value = defaultModel,
                onValueChange = { defaultModel = it },
                label = { Text("默认模型") },
                supportingText = { Text("模型名不带 provider/ 前缀时用它；留空沿用供应商自己的默认") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (providerModels.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    providerModels.forEach { routed ->
                        ChoiceChip(
                            text = routed.model.id,
                            selected = defaultModel == routed.model.id,
                            onClick = { defaultModel = routed.model.id },
                        )
                    }
                }
            } else {
                Text(
                    text = "先到「模型」页刷新目录，就能从这里点选该供应商的模型。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlineActionButton("保存默认模型") {
                viewModel.updateProviderSettings(
                    providerId,
                    providerSettings.copy(defaultModel = defaultModel.trim()),
                )
                viewModel.notice("已保存默认模型")
            }
        }

        ui.SettingsSection(providerSettings) { updated ->
            viewModel.updateProviderSettings(providerId, updated)
        }

    }

    // 应用内网页登录：覆盖在外层 Box 之上（不能放进 PageScaffold 的可滚动内容——
    // 那会被当成普通 item 追加在页面末尾滚出视野，表现为「点按钮没反应」）。
    // 登录成功/取消都会销毁这个 WebView。
    if (activeLogin.value.isNotEmpty()) {
        val loginProvider = activeLogin.value
        DumateLoginScreen(
            onDone = { cookie ->
                activeLogin.value = ""
                viewModel.completeCookieLogin(loginProvider, cookie)
            },
            onCancel = { activeLogin.value = "" },
        )
    }
    }
}

@Composable
private fun AccountRow(
    account: dev.aigw.core.pool.AccountStatus,
    ui: dev.aigw.app.ui.providers.ProviderUi,
    actions: ProviderUiActions,
    index: Int,
) {
    AccountCardShell(
        account = account,
        providerId = account.providerId,
        actions = actions,
        modifier = Modifier.fillMaxWidth().staggeredAppear(index),
        extra = { ui.AccountExtra(account, actions) },
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                var confirm by remember { mutableStateOf(false) }
                LinkText("删除账号") { confirm = true }
                if (confirm) {
                    ConfirmDestructiveDialog(
                        title = "删除这个账号？",
                        body = "本地保存的凭证会被清除，之后要重新登录才能再用。此操作不可撤销。",
                        onConfirm = { actions.onRemoveAccount(account.providerId, account.uid) },
                        onDismiss = { confirm = false },
                    )
                }
            }
        },
    )
}

@Composable
private fun LinkText(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clickable(onClick = onClick),
    )
}
