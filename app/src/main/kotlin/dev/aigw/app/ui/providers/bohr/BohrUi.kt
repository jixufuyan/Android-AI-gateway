package dev.aigw.app.ui.providers.bohr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import dev.aigw.app.ui.AppTextField
import dev.aigw.app.ui.ChoiceChip
import dev.aigw.app.ui.OutlineActionButton
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus
import dev.aigw.core.provider.ACTION_CHECKIN
import dev.aigw.core.provider.ACTION_TASKS
import dev.aigw.core.provider.bohr.BohrProvider

/**
 * 玻尔·科学空间界面。
 *
 * 登录主路径是应用内网页登录（BohrLoginScreen）：点按钮在应用里打开玻尔登录页，
 * 登录成功后自动拿 brmToken。备用路径「粘贴 Token」。
 *
 * 2026-12 起对话改走 Sigma LLM（Bearer brmToken + 客户端执行上下文头），
 * `cpa_` 模型网关 Key 已降级为 balance_only，不再用于对话。
 */
object BohrUi : ProviderUi {

    override val id: String = BohrProvider.ID

    override fun description(): String = "网页登录 / 粘贴 Token，Sigma LLM 通道，光子=额度"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.Star,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var expanded by remember { mutableStateOf(false) }
        var raw by remember { mutableStateOf("") }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionCard(enterIndex = 0) {
                SectionLabel("登录")
                Text(
                    text = "点下面的按钮在应用内打开玻尔登录页（手机号/微信/邮箱均可），" +
                        "登录后自动拿登录态（brmToken），对话就走 Sigma 通道，不需要手动抄。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { actions.onLoginWebView(id) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (accounts.isEmpty()) "打开玻尔登录页" else "再登录一个账号")
                }

                OutlineActionButton(
                    text = if (expanded) "收起粘贴导入" else "粘贴 Key / Token（备用）",
                ) { expanded = !expanded }
                if (expanded) {
                    Text(
                        text = "可粘贴：登录 token（brmToken，JWT 或含 brmToken 的 cookie 串 / 账号 JSON），" +
                            "能读光子与做任务，也是对话凭证。\n平台已停用 cpa_ 模型网关 Key 对话，粘贴 cpa_ 会报错。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AppTextField(
                        value = raw,
                        onValueChange = { raw = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 8,
                        label = { Text("brmToken / cookie / 账号 JSON") },
                    )
                    val clipboard = LocalClipboardManager.current
                    OutlineActionButton("从剪贴板读取") {
                        clipboard.getText()?.text?.trim()?.let { if (it.isNotEmpty()) raw = it }
                    }
                    Button(
                        onClick = {
                            actions.onImport(id, raw.trim())
                            raw = ""
                        },
                        enabled = raw.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("导入并验证")
                    }
                }
            }
        }
    }

    @Composable
    override fun AccountExtra(status: AccountStatus, actions: ProviderUiActions) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (status.detail.isNotEmpty()) {
                Text(
                    text = status.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("签到", false) {
                    actions.onAction(id, status.uid, ACTION_CHECKIN, JsonObject())
                }
                ChoiceChip("任务", false) {
                    actions.onAction(id, status.uid, ACTION_TASKS, JsonObject())
                }
            }
        }
    }
}
