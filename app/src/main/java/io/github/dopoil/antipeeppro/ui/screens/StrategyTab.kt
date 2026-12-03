package io.github.dopoil.antipeeppro.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.ScreenLockPortrait
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.LockscreenRevealMode
import io.github.dopoil.antipeeppro.config.MultiFaceStrategy
import io.github.dopoil.antipeeppro.ui.AppListRepository
import io.github.dopoil.antipeeppro.ui.ServiceUiState
import io.github.dopoil.antipeeppro.ui.TuningPreset
import io.github.dopoil.antipeeppro.ui.XposedServiceManager
import io.github.dopoil.antipeeppro.ui.components.AppPickerBottomSheet
import io.github.dopoil.antipeeppro.ui.components.SectionCard
import io.github.dopoil.antipeeppro.ui.components.SettingSliderRow
import io.github.dopoil.antipeeppro.ui.components.SettingSwitchRow
import io.github.dopoil.antipeeppro.ui.components.StatusPill

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun StrategyTab(
    uiState: ServiceUiState,
    listState: LazyListState = rememberLazyListState(),
) {
    val context = LocalContext.current
    val cfg = uiState.config
    val diag = uiState.diagnostics
    val editable = uiState.canEditRemotePrefs
    var showAppPicker by remember { mutableStateOf(false) }
    var appLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    LaunchedEffect(cfg.filteredPackages) {
        if (cfg.filteredPackages.isNotEmpty()) {
            appLabels = AppListRepository.resolveAppLabels(context, cfg.filteredPackages)
        } else {
            appLabels = emptyMap()
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "backend_mode") {
            SectionCard(
                title = "识别方案自适应",
                subtitle = "按设备硬件能力自动分配原生 AON 或系统 2D 人脸识别",
                icon = Icons.Rounded.Memory,
            ) {
                val modes = listOf(
                    AonBackendMode.AUTO to "自动识别",
                    AonBackendMode.FORCE_2D_FACE to "强制 2D",
                    AonBackendMode.NATIVE_ONLY to "仅原生",
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { index, (mode, label) ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                            selected = cfg.backendMode == mode,
                            enabled = editable,
                            onClick = { XposedServiceManager.updateBackendMode(mode) },
                            label = { Text(label, maxLines = 1) },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = when (cfg.backendMode) {
                                AonBackendMode.AUTO ->
                                    "推荐默认项：带有原生 AON 硬件（如部分 V 系折叠屏）的机型自动走原厂低功耗硬件；无 AON 硬件的直板机自动切至 2D 人脸桥接引擎。"
                                AonBackendMode.FORCE_2D_FACE ->
                                    "跳过硬件探测，一律由本模块的 2D 人脸桥接引擎接管全部防偷窥认证。"
                                AonBackendMode.NATIVE_ONLY ->
                                    "关闭模块桥接与特性伪装，仅保留系统原厂行为（无 AON 硬件机型将不生效）。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "本机：${diag.model} · 原生 AON 硬件：${if (diag.nativeAonHalDeclared) "具备" else "无"} · ${diag.effectiveBackendLabel(cfg.backendMode)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        item(key = "multi_face") {
            val nativeAonHandlesMultiFace =
                diag.nativeAonHalDeclared && cfg.backendMode != AonBackendMode.FORCE_2D_FACE
            SectionCard(
                title = "多人脸防偷窥",
                subtitle = if (nativeAonHandlesMultiFace) {
                    "本机具备原生 AON 硬件，自动/原生模式下由硬件直接完成低功耗多人脸防偷窥，无需额外开启"
                } else {
                    "仅 2D 桥接生效 · 确认机主后调用前摄全视野画面进行 ISP + YuNet 端侧 AI 双检，精准识别侧脸、暗光与远距旁人"
                },
                icon = Icons.Rounded.Groups,
                trailing = {
                    StatusPill(
                        text = when {
                            nativeAonHandlesMultiFace -> "原生 AON 已内置"
                            diag.frontCameraFaceDetectSupported -> "ISP + YuNet AI"
                            else -> "前摄不支持"
                        },
                        containerColor = if (nativeAonHandlesMultiFace || diag.frontCameraFaceDetectSupported) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = if (nativeAonHandlesMultiFace || diag.frontCameraFaceDetectSupported) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
            ) {
                SettingSwitchRow(
                    title = "旁人同框立即隐藏",
                    subtitle = if (nativeAonHandlesMultiFace) {
                        "当前处于原生硬件 AON 直通模式，如需体验本桥接双检请将上方策略切换为「强制 2D」"
                    } else {
                        "发现画面中有 2 人及以上时跳过等待立即隐藏详情；若正在视频通话或拍照会自动回退单人模式，不抢占相机"
                    },
                    icon = Icons.Rounded.Groups,
                    checked = cfg.multiFaceEnabled,
                    enabled = editable && !nativeAonHandlesMultiFace && diag.frontCameraFaceDetectSupported,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_MULTI_FACE_ENABLED, it)
                    },
                )

                AnimatedVisibility(
                    visible = cfg.multiFaceEnabled && !nativeAonHandlesMultiFace && diag.frontCameraFaceDetectSupported,
                ) {
                    Column {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 10.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                        )
                        Text(
                            text = "响应策略",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(8.dp))
                        val strategies = listOf(
                            MultiFaceStrategy.STRICT to "严格防泄露",
                            MultiFaceStrategy.FAST_OPTIMISTIC to "极速优先",
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            strategies.forEachIndexed { index, (strategy, label) ->
                                SegmentedButton(
                                    shape = SegmentedButtonDefaults.itemShape(index = index, count = strategies.size),
                                    selected = cfg.multiFaceStrategy == strategy,
                                    enabled = editable,
                                    onClick = { XposedServiceManager.updateMultiFaceStrategy(strategy) },
                                    label = { Text(label, maxLines = 1) },
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                text = when (cfg.multiFaceStrategy) {
                                    MultiFaceStrategy.STRICT ->
                                        "推荐默认项（先查后显）：确认机主后先完成 YuNet 端侧 AI 与 ISP 双检确认无旁人再解锁正文，杜绝瞬时闪漏（总耗时约 0.55~0.75 秒）。"
                                    MultiFaceStrategy.FAST_OPTIMISTIC ->
                                        "先显后复核：2D 认出机主后立刻解锁显示（与单人同速），后台无缝运行 YuNet 复核，检出旁人零宽限期瞬间隐藏；刚发现旁人后的 3 秒内自动切回先查后显防止连发闪漏。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            }
        }

        item(key = "lockscreen_reveal") {
            SectionCard(
                title = "锁屏注视展开通知",
                subtitle = "不解锁手机，仅靠面部识别展开锁屏通知详情 · 自动联动下方分应用过滤名单，严格避开应用锁",
                icon = Icons.Rounded.ScreenLockPortrait,
                trailing = {
                    StatusPill(
                        text = when {
                            diag.systemFaceUnlockEnabled -> "已自动避让"
                            cfg.lockscreenRevealEnabled -> "已开启"
                            else -> "未开启"
                        },
                        containerColor = when {
                            diag.systemFaceUnlockEnabled -> MaterialTheme.colorScheme.secondaryContainer
                            cfg.lockscreenRevealEnabled -> MaterialTheme.colorScheme.tertiaryContainer
                            else -> MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = when {
                            diag.systemFaceUnlockEnabled -> MaterialTheme.colorScheme.onSecondaryContainer
                            cfg.lockscreenRevealEnabled -> MaterialTheme.colorScheme.onTertiaryContainer
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                },
            ) {
                SettingSwitchRow(
                    title = "启用锁屏注视展开",
                    subtitle = "空锁屏 0 唤醒 · 息屏立即隐藏 · 5 秒未见机主自动休眠释放前摄",
                    icon = Icons.Rounded.ScreenLockPortrait,
                    checked = cfg.lockscreenRevealEnabled,
                    enabled = editable && cfg.masterEnabled,
                    onCheckedChange = {
                        XposedServiceManager.updateBool(AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_ENABLED, it)
                    },
                )

                if (diag.systemFaceUnlockEnabled) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Text(
                            text = "检测到系统已开启「面部用于解锁」，为防止与系统锁屏抢占前摄，本功能将自动避让。如需仅展开通知而不解锁手机，请在系统「指纹、面部与密码 → 面部」中关闭「用于解锁」并保留已录入面部数据。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                AnimatedVisibility(visible = cfg.lockscreenRevealEnabled) {
                    Column {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 10.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                        )
                        Text(
                            text = "展开保持模式",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(8.dp))
                        val revealModes = listOf(
                            LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF to "省电单次",
                            LockscreenRevealMode.CONTINUOUS_GUARD to "持续防偷窥",
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            revealModes.forEachIndexed { index, (mode, label) ->
                                SegmentedButton(
                                    shape = SegmentedButtonDefaults.itemShape(index = index, count = revealModes.size),
                                    selected = cfg.lockscreenRevealMode == mode,
                                    enabled = editable,
                                    onClick = { XposedServiceManager.updateLockscreenRevealMode(mode) },
                                    label = { Text(label, maxLines = 1) },
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                text = when (cfg.lockscreenRevealMode) {
                                    LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF ->
                                        "推荐默认项：亮屏识别到机主后立刻展开通知详情并马上关闭前摄，保持展开直至息屏或解锁，几乎零额外功耗。"
                                    LockscreenRevealMode.CONTINUOUS_GUARD ->
                                        "展开后持续低频复检（可叠加多人脸双检）：机主移开视线或旁人凑近立刻重新隐藏，离开 5 秒后自动休眠释放前摄。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            }
        }

        item(key = "app_filter") {
            SectionCard(
                title = "通知分应用过滤（悬浮 + 锁屏）",
                subtitle = "同时作用于悬浮通知防偷窥与锁屏注视展开；未受保护应用在锁屏下遵循系统原厂详情设置",
                icon = Icons.Rounded.FilterAlt,
            ) {
                val filterModes = listOf(
                    AppFilterMode.ALL to "全部应用",
                    AppFilterMode.ONLY_SELECTED to "白名单",
                    AppFilterMode.EXCLUDE_SELECTED to "黑名单",
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    filterModes.forEachIndexed { index, (mode, label) ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = filterModes.size),
                            selected = cfg.appFilterMode == mode,
                            enabled = editable,
                            onClick = { XposedServiceManager.updateAppFilterMode(mode) },
                            label = { Text(label, maxLines = 1) },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text(
                    text = when (cfg.appFilterMode) {
                        AppFilterMode.ALL -> "所有应用的悬浮通知与锁屏通知都会受防偷窥保护（推送频繁时前摄唤醒会略多）。"
                        AppFilterMode.ONLY_SELECTED -> "仅对勾选的敏感应用（如微信、QQ、短信、银行）启用防偷窥与锁屏注视展开，兼顾隐私与续航。"
                        AppFilterMode.EXCLUDE_SELECTED -> "除勾选应用外，其余所有应用的悬浮通知与锁屏通知都会受防偷窥保护。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                AnimatedVisibility(visible = cfg.appFilterMode != AppFilterMode.ALL) {
                    Column(modifier = Modifier.padding(top = 12.dp)) {
                        if (cfg.filteredPackages.isNotEmpty()) {
                            val preview = remember(cfg.filteredPackages, appLabels) {
                                cfg.filteredPackages
                                    .map { pkg ->
                                        val label = appLabels[pkg]
                                            ?: AppListRepository.getCachedLabel(pkg)
                                            ?: pkg
                                        pkg to label
                                    }
                                    .sortedBy { it.second.lowercase() }
                                    .take(8)
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                preview.forEach { (pkg, displayLabel) ->
                                    InputChip(
                                        selected = true,
                                        enabled = editable,
                                        onClick = { XposedServiceManager.toggleFilteredPackage(pkg) },
                                        label = {
                                            Text(
                                                text = displayLabel,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        trailingIcon = {
                                            Icon(
                                                imageVector = Icons.Rounded.Close,
                                                contentDescription = "移除 $displayLabel",
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                    )
                                }
                                if (cfg.filteredPackages.size > preview.size) {
                                    InputChip(
                                        selected = false,
                                        onClick = { showAppPicker = true },
                                        label = { Text("等共 ${cfg.filteredPackages.size} 项") },
                                    )
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                        }

                        FilledTonalButton(
                            onClick = { showAppPicker = true },
                            enabled = editable,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Apps,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("选择应用名单（当前 ${cfg.filteredPackages.size} 个）")
                        }
                    }
                }
            }
        }

        item(key = "bridge_tuning") {
            SectionCard(
                title = "2D 人脸桥接调优",
                subtitle = "自由平衡识别响应速度、防闪烁体验与前摄功耗",
                icon = Icons.Rounded.Speed,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TuningPreset.entries.forEach { preset ->
                        val matched = cfg.recheckIntervalMs == preset.recheckMs &&
                            cfg.backoffMaxMs == preset.backoffMaxMs &&
                            cfg.hideGraceMs == preset.hideGraceMs &&
                            cfg.initialTimeoutMs == preset.initialTimeoutMs
                        FilterChip(
                            selected = matched,
                            enabled = editable,
                            onClick = { XposedServiceManager.applyPreset(preset) },
                            label = {
                                Text(
                                    text = preset.label,
                                    maxLines = 1,
                                )
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                SettingSliderRow(
                    title = "在场复检间隔",
                    subtitle = "确认机主后隔多久再次复检（调大更省电，常看浏览器隐私页建议 ≥ 1000 ms）",
                    valueMs = cfg.recheckIntervalMs,
                    range = AntiPeepConfig.RECHECK_RANGE,
                    stepMs = 50,
                    enabled = editable,
                    onValueChangeFinished = {
                        XposedServiceManager.updateInt(AntiPeepConfig.KEY_RECHECK_INTERVAL_MS, it)
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                SettingSliderRow(
                    title = "未识别退避上限",
                    subtitle = "一直未检测到机主时的最大重试间隔，防止持续唤醒前摄导致发热或人脸锁定",
                    valueMs = cfg.backoffMaxMs,
                    range = AntiPeepConfig.BACKOFF_MAX_RANGE,
                    stepMs = 100,
                    enabled = editable,
                    onValueChangeFinished = {
                        val coerced = maxOf(it, cfg.recheckIntervalMs)
                        XposedServiceManager.updateInt(AntiPeepConfig.KEY_BACKOFF_MAX_MS, coerced)
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                SettingSliderRow(
                    title = "防闪烁宽限期",
                    subtitle = "机主短暂眨眼或轻微侧头时保持不立刻隐藏的缓冲时间，减少画面来回闪烁",
                    valueMs = cfg.hideGraceMs,
                    range = AntiPeepConfig.HIDE_GRACE_RANGE,
                    stepMs = 100,
                    enabled = editable,
                    onValueChangeFinished = {
                        XposedServiceManager.updateInt(AntiPeepConfig.KEY_HIDE_GRACE_MS, it)
                    },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 10.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                )
                SettingSliderRow(
                    title = "单次识别超时",
                    subtitle = "单轮 2D 人脸核验的最长等待时间，超时将按未识别处理以防卡死",
                    valueMs = cfg.initialTimeoutMs,
                    range = AntiPeepConfig.INITIAL_TIMEOUT_RANGE,
                    stepMs = 100,
                    enabled = editable,
                    onValueChangeFinished = {
                        XposedServiceManager.updateInt(AntiPeepConfig.KEY_INITIAL_TIMEOUT_MS, it)
                    },
                )
            }
        }
    }

    if (showAppPicker) {
        AppPickerBottomSheet(
            mode = cfg.appFilterMode,
            selectedPackages = cfg.filteredPackages,
            onTogglePackage = { XposedServiceManager.toggleFilteredPackage(it) },
            onAddManualPackage = { pkg ->
                XposedServiceManager.updateFilteredPackages(cfg.filteredPackages + pkg)
            },
            onClearAll = { XposedServiceManager.updateFilteredPackages(emptySet()) },
            onDismiss = { showAppPicker = false },
        )
    }
}
