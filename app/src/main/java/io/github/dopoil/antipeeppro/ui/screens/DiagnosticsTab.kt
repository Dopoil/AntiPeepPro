package io.github.dopoil.antipeeppro.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.dopoil.antipeeppro.BuildConfig
import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.ui.ServiceUiState
import io.github.dopoil.antipeeppro.ui.XposedServiceManager
import io.github.dopoil.antipeeppro.ui.components.DiagnosticRow
import io.github.dopoil.antipeeppro.ui.components.SectionCard
import io.github.dopoil.antipeeppro.ui.components.SettingSwitchRow
import io.github.dopoil.antipeeppro.ui.components.StatusPill

private const val GITHUB_REPO_URL = "https://github.com/dopoil/AntiPeepPro"

@Composable
fun DiagnosticsTab(
    uiState: ServiceUiState,
    listState: LazyListState = rememberLazyListState(),
) {
    val context = LocalContext.current
    val diag = uiState.diagnostics
    val cfg = uiState.config
    val editable = uiState.canEditRemotePrefs
    var showResetDialog by remember { mutableStateOf(false) }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "env_diag") {
            SectionCard(
                title = "运行环境与硬件诊断",
                subtitle = "查看设备硬件能力、系统 AON 服务与配置通道状态",
                icon = Icons.Rounded.MonitorHeart,
            ) {
                DiagnosticRow("设备型号", "${diag.model} (${diag.vivoDeviceType})")
                DiagnosticRow("系统版本", "Android ${diag.androidRelease} · SDK ${diag.sdkInt}")
                DiagnosticRow(
                    label = "原生 AON 硬件",
                    value = if (diag.nativeAonHalDeclared) "具备（支持原厂 AON）" else "无（直板机）",
                    valueColor = if (diag.nativeAonHalDeclared) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
                DiagnosticRow(
                    label = "当前识别方案",
                    value = diag.effectiveBackendLabel(cfg.backendMode),
                )
                DiagnosticRow(
                    label = "前摄 ISP 人脸计数",
                    value = if (diag.frontCameraFaceDetectSupported) {
                        "支持（上限 ${diag.frontCameraMaxFaceCount} 人脸）"
                    } else {
                        "不支持"
                    },
                    valueColor = if (diag.frontCameraFaceDetectSupported) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                DiagnosticRow("端侧 AI 检测", "OpenCV YuNet FP16 (MIT)")
                DiagnosticRow(
                    label = "vivo_aon_service",
                    value = when (diag.vivoAonServiceOnline) {
                        true -> "已在线"
                        false -> "未注册（请软重启）"
                        null -> if (uiState.isScopeRunning(TargetScope.SYSTEM)) {
                            "沙盒受限 · 系统框架运行中"
                        } else {
                            "沙盒受限"
                        }
                    },
                    valueColor = when (diag.vivoAonServiceOnline) {
                        true -> MaterialTheme.colorScheme.tertiary
                        false -> MaterialTheme.colorScheme.error
                        null -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                DiagnosticRow(
                    label = "配置同步通道",
                    value = if (uiState.supportsRemotePrefs) "RemotePreferences 就绪" else "未就绪",
                    valueColor = if (uiState.supportsRemotePrefs) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )

                Spacer(Modifier.height(12.dp))

                FilledTonalButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(
                            ClipData.newPlainText("AntiPeepPro Diagnostics", uiState.buildDiagnosticText())
                        )
                        XposedServiceManager.postMessage("已复制诊断报告到剪贴板")
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("复制诊断报告（反馈问题时附上）")
                }
            }
        }

        item(key = "scopes") {
            val enabledCount = TargetScope.entries.count { it.packageName in uiState.enabledScopes }
            val missingCount = TargetScope.entries.size - enabledCount
            SectionCard(
                title = "作用域实时状态",
                subtitle = "共需 ${TargetScope.entries.size} 个系统组件 · 当前运行中 ${uiState.runningScopeCount} 个",
                icon = Icons.Rounded.VerifiedUser,
                trailing = {
                    StatusPill(
                        text = "$enabledCount / ${TargetScope.entries.size}",
                        containerColor = if (missingCount == 0 && uiState.connected) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        contentColor = if (missingCount == 0 && uiState.connected) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                },
            ) {
                TargetScope.entries.forEachIndexed { index, scope ->
                    val enabled = scope.packageName in uiState.enabledScopes
                    val running = uiState.isScopeRunning(scope)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (enabled) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = if (enabled) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.outline
                            },
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = scope.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "${scope.packageName} · ${scope.roleSummary}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        StatusPill(
                            text = when {
                                running -> "运行中"
                                enabled -> "已勾选"
                                else -> "未勾选"
                            },
                            containerColor = when {
                                running -> MaterialTheme.colorScheme.tertiaryContainer
                                enabled -> MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                            contentColor = when {
                                running -> MaterialTheme.colorScheme.onTertiaryContainer
                                enabled -> MaterialTheme.colorScheme.onPrimaryContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    if (index < TargetScope.entries.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    }
                }

                if (uiState.connected && missingCount > 0) {
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(
                        onClick = { XposedServiceManager.requestMissingScopes() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("一键申请缺失作用域 ($missingCount)")
                    }
                }

                Spacer(Modifier.height(12.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        text = "提示：若在 OriginOS 7 遇到分应用白名单未生效，请先确认上方「系统界面」已勾选并重启系统界面；反馈时附上上方诊断报告与 LSPosed 模块日志中的 [systemui] 片段即可快速定位。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        item(key = "advanced") {
            SectionCard(
                title = "调试与维护",
                subtitle = "问题排查日志、快捷开关与默认参数重置",
                icon = Icons.Rounded.BugReport,
            ) {
                SettingSwitchRow(
                    title = "详细调试日志",
                    subtitle = "将识别过程与多人脸统计写入 LSPosed 日志及 logcat (AntiPeepPro)，日常使用建议关闭",
                    icon = Icons.Rounded.BugReport,
                    checked = cfg.debugLog,
                    enabled = editable,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_DEBUG_LOG, it)
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                val nativeAonHandlesMultiFace =
                    diag.nativeAonHalDeclared && cfg.backendMode != AonBackendMode.FORCE_2D_FACE
                SettingSwitchRow(
                    title = "多人脸防偷窥（2D 桥接双检）",
                    subtitle = when {
                        nativeAonHandlesMultiFace ->
                            "本机当前由原生 AON 硬件直接处理多人脸，本 2D 桥接双检开关仅在无 AON 机型或「强制 2D」模式生效"
                        diag.frontCameraFaceDetectSupported ->
                            "已就绪 · 全视野 4:3 前摄 ISP（上限 ${diag.frontCameraMaxFaceCount} 人脸）+ YuNet 端侧 AI 双检，与策略页同步"
                        else ->
                            "当前前摄未声明 Camera2 ISP 硬件人脸检测能力"
                    },
                    icon = Icons.Rounded.Groups,
                    checked = cfg.multiFaceEnabled,
                    enabled = editable && !nativeAonHandlesMultiFace && diag.frontCameraFaceDetectSupported,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_MULTI_FACE_ENABLED, it)
                    },
                )

                Spacer(Modifier.height(14.dp))

                OutlinedButton(
                    onClick = { showResetDialog = true },
                    enabled = editable,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("恢复全部默认配置")
                }
            }
        }

        item(key = "about") {
            SectionCard(
                title = "关于防偷窥隐私保护 Pro",
                subtitle = "开源免费 · 面向 OriginOS 6 / 7 深度重构",
                icon = Icons.Rounded.Info,
            ) {
                DiagnosticRow("版本号", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                DiagnosticRow("模块包名", BuildConfig.APPLICATION_ID)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                DiagnosticRow("重构维护", "酷安 @Aharon")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                DiagnosticRow("GitHub", "@Dopoil")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                DiagnosticRow("原模块作者", "酷安 @小芳数码 · 已授权")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                DiagnosticRow("开源协议", "GNU GPL v3.0")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                DiagnosticRow("框架规范", "libxposed API 101 / 102")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                DiagnosticRow("端侧 AI 模型", "OpenCV YuNet (MIT)")

                Spacer(Modifier.height(14.dp))

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        text = "特别鸣谢原作者 酷安@小芳数码 分享的原始模块创意与思路。本模块已获得原作者授权，由 酷安@Aharon 基于公开规范从零重构，完善 OriginOS 6 适配、自适应 AON/2D 桥接、端侧 YuNet AI 多人脸双检与 Material 3 控制台，遵循 GPL-3.0 协议开源；内置 YuNet 人脸检测模型权重源自 OpenCV Zoo（MIT 协议，详见 THIRD_PARTY_NOTICES.md）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp),
                    )
                }

                Spacer(Modifier.height(12.dp))

                FilledTonalButton(
                    onClick = {
                        runCatching {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }.onFailure {
                            XposedServiceManager.postMessage("无法打开浏览器，请手动访问 $GITHUB_REPO_URL")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "访问 GitHub 开源仓库",
                        maxLines = 1,
                    )
                }
            }
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("恢复默认配置？") },
            text = {
                Text("将重置识别方案、三功能开关、分应用过滤名单以及 2D 桥接参数为推荐默认值。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        XposedServiceManager.resetDefaults()
                    },
                ) {
                    Text("确认重置")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}
