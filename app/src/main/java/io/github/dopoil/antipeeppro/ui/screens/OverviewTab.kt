package io.github.dopoil.antipeeppro.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PauseCircleOutline
import androidx.compose.material.icons.rounded.ScreenLockPortrait
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.LockscreenRevealMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.ui.ServiceUiState
import io.github.dopoil.antipeeppro.ui.XposedServiceManager
import io.github.dopoil.antipeeppro.ui.components.SectionCard
import io.github.dopoil.antipeeppro.ui.components.SettingSwitchRow
import io.github.dopoil.antipeeppro.ui.components.StatusPill

@Composable
fun OverviewTab(
    uiState: ServiceUiState,
    listState: LazyListState = rememberLazyListState(),
    onJumpToStrategy: () -> Unit,
) {
    val cfg = uiState.config
    val editable = uiState.canEditRemotePrefs

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "hero") {
            HeroStatusCard(uiState = uiState)
        }

        if (uiState.connected && uiState.missingScopes.isNotEmpty()) {
            item(key = "missing_scopes") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "还有 ${uiState.missingScopes.size} 个作用域未勾选",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "点击右侧申请授权，补全系统通知、来电与浏览器防偷窥能力",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(onClick = { XposedServiceManager.requestMissingScopes() }) {
                            Text("申请")
                        }
                    }
                }
            }
        }

        item(key = "scenes") {
            val filterLabel = when (cfg.appFilterMode) {
                AppFilterMode.ALL -> "全部应用"
                AppFilterMode.ONLY_SELECTED -> "白名单 ${cfg.filteredPackages.size} 项"
                AppFilterMode.EXCLUDE_SELECTED -> "黑名单 ${cfg.filteredPackages.size} 项"
            }

            SectionCard(
                title = "防护场景开关",
                subtitle = "开关修改后即时生效；前 3 项需确保系统防偷窥开关同步开启，第 4 项由本模块独立控制",
                icon = Icons.Rounded.Security,
                trailing = {
                    TextButton(onClick = onJumpToStrategy) {
                        Icon(
                            imageVector = Icons.Rounded.FilterList,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(filterLabel, style = MaterialTheme.typography.labelLarge)
                    }
                },
            ) {
                val sceneEnabled = editable && cfg.masterEnabled
                SettingSwitchRow(
                    title = "悬浮通知防偷窥",
                    subtitle = "非机主注视屏幕时，自动隐藏悬浮通知正文详情",
                    icon = Icons.Rounded.NotificationsActive,
                    checked = cfg.headsUpEnabled,
                    enabled = sceneEnabled,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_HEADS_UP_ENABLED, it)
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                SettingSwitchRow(
                    title = "悬浮来电防偷窥",
                    subtitle = "非机主查看屏幕时，隐藏悬浮来电卡片中的联系人姓名与号码",
                    icon = Icons.Rounded.Call,
                    checked = cfg.headsCallEnabled,
                    enabled = sceneEnabled,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_HEADS_CALL_ENABLED, it)
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                SettingSwitchRow(
                    title = "vivo 浏览器防偷窥",
                    subtitle = "自动保护书签、历史记录、搜索建议与我的视频不被旁人偷看",
                    icon = Icons.Rounded.Language,
                    checked = cfg.browserEnabled,
                    enabled = sceneEnabled,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_BROWSER_ENABLED, it)
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                SettingSwitchRow(
                    title = "锁屏注视展开通知详情",
                    subtitle = when {
                        uiState.diagnostics.systemFaceUnlockEnabled ->
                            "检测到已开启系统面部解锁，将自动避让防冲突；如需使用请关闭系统面部解锁并保留面部数据"
                        cfg.lockscreenRevealEnabled && cfg.lockscreenRevealMode == LockscreenRevealMode.CONTINUOUS_GUARD ->
                            "持续防偷窥模式 · 锁屏仅展开通知且绝不解锁，移开视线或旁人凑近自动重新隐藏"
                        cfg.lockscreenRevealEnabled ->
                            "省电单次模式 · 锁屏看一眼展开受保护通知且绝不解锁，展开后立即关前摄"
                        else ->
                            "不开系统面部解锁，仅在锁屏注视时展开受保护通知详情（手机保持锁定、联动黑白名单）"
                    },
                    icon = Icons.Rounded.ScreenLockPortrait,
                    checked = cfg.lockscreenRevealEnabled,
                    enabled = sceneEnabled,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_ENABLED, it)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeroStatusCard(uiState: ServiceUiState) {
    val active = uiState.connected && uiState.config.masterEnabled
    val containerColor = when {
        !uiState.connected -> MaterialTheme.colorScheme.errorContainer
        active -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = when {
        !uiState.connected -> MaterialTheme.colorScheme.onErrorContainer
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val icon = when {
        !uiState.connected -> Icons.Rounded.ErrorOutline
        active -> Icons.Rounded.Shield
        else -> Icons.Rounded.PauseCircleOutline
    }
    val headline = when {
        !uiState.connected -> "模块未激活"
        active -> "防偷窥运行中"
        else -> "保护已暂停"
    }
    val subline = when {
        !uiState.connected -> "请在 LSPosed 中启用本模块，勾选全部 7 个作用域并软重启"
        else -> "${uiState.frameworkName} ${uiState.frameworkVersion} · libxposed API ${uiState.apiVersion}"
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 2.dp,
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(contentColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subline,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.85f),
                    )
                }
                if (uiState.connected) {
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = uiState.config.masterEnabled,
                        enabled = uiState.canEditRemotePrefs,
                        onCheckedChange = {
                            XposedServiceManager.updateBool(AntiPeepConfig.KEY_MASTER_ENABLED, it)
                        },
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            val pillBg = contentColor.copy(alpha = 0.12f)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusPill(
                    text = uiState.diagnostics.effectiveBackendLabel(uiState.config.backendMode),
                    containerColor = pillBg,
                    contentColor = contentColor,
                    icon = Icons.Rounded.Memory,
                )
                StatusPill(
                    text = "作用域 ${uiState.enabledScopes.size}/${TargetScope.entries.size} · 运行 ${uiState.runningScopeCount}",
                    containerColor = pillBg,
                    contentColor = contentColor,
                    icon = Icons.Rounded.CheckCircle,
                )
                if (uiState.diagnostics.vivoAonServiceOnline == true) {
                    StatusPill(
                        text = "AON 服务在线",
                        containerColor = pillBg,
                        contentColor = contentColor,
                    )
                }
            }
        }
    }
}
