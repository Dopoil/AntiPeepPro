package io.github.dopoil.antipeeppro.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.zIndex
import io.github.dopoil.antipeeppro.BuildConfig
import io.github.dopoil.antipeeppro.ui.screens.DiagnosticsTab
import io.github.dopoil.antipeeppro.ui.screens.OverviewTab
import io.github.dopoil.antipeeppro.ui.screens.StrategyTab
import io.github.dopoil.antipeeppro.ui.theme.AntiPeepProTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        XposedServiceManager.ensureRegistered(applicationContext)

        setContent {
            AntiPeepProTheme {
                AntiPeepRootScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        XposedServiceManager.refresh()
    }
}

private enum class HomeDestination(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    OVERVIEW("概览", Icons.Rounded.Shield, Icons.Outlined.Shield),
    STRATEGY("策略", Icons.Rounded.Tune, Icons.Outlined.Tune),
    DIAGNOSTICS("诊断", Icons.Rounded.MonitorHeart, Icons.Outlined.MonitorHeart),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AntiPeepRootScreen() {
    val uiState by XposedServiceManager.state.collectAsState()
    var currentTab by rememberSaveable { mutableStateOf(HomeDestination.OVERVIEW) }
    val snackbarHostState = remember { SnackbarHostState() }

    // Keep each tab's LazyListState alive so switching tabs never resets scroll or re-measures lists.
    val overviewListState = rememberLazyListState()
    val strategyListState = rememberLazyListState()
    val diagnosticsListState = rememberLazyListState()

    // Warm up off-screen tabs 1 frame after first render so cold launch stays fast AND subsequent
    // tab switches perform zero composition / layout work (GPU-only graphicsLayer transitions).
    var offscreenWarmedUp by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos {}
        offscreenWarmedUp = true
    }

    val isCurrentTabScrolled by remember {
        derivedStateOf {
            val activeState: LazyListState = when (currentTab) {
                HomeDestination.OVERVIEW -> overviewListState
                HomeDestination.STRATEGY -> strategyListState
                HomeDestination.DIAGNOSTICS -> diagnosticsListState
            }
            activeState.firstVisibleItemIndex > 0 || activeState.firstVisibleItemScrollOffset > 0
        }
    }

    val topBarColor by animateColorAsState(
        targetValue = if (isCurrentTabScrolled) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        animationSpec = tween(durationMillis = 180),
        label = "topbar_color",
    )

    val jumpToStrategy = remember { { currentTab = HomeDestination.STRATEGY } }

    LaunchedEffect(uiState.statusMessage) {
        val msg = uiState.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            XposedServiceManager.clearStatusMessage()
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "防偷窥隐私保护 Pro",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "v${BuildConfig.VERSION_NAME} · OriginOS 6 / 7",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            XposedServiceManager.refresh()
                            XposedServiceManager.postMessage("已刷新模块运行状态与硬件信息")
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "刷新状态",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = topBarColor,
                ),
            )
        },
        bottomBar = {
            NavigationBar {
                HomeDestination.entries.forEach { dest ->
                    val selected = dest == currentTab
                    NavigationBarItem(
                        selected = selected,
                        onClick = { currentTab = dest },
                        icon = {
                            Icon(
                                imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                contentDescription = dest.label,
                            )
                        },
                        label = { Text(dest.label) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // Pointer shield at zIndex 0.5 prevents touches on empty whitespace of the active tab
            // from bleeding through to keep-alive background tabs at zIndex 0.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(0.5f)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                            }
                        }
                    },
            )
            KeepAliveTabPane(
                visible = currentTab == HomeDestination.OVERVIEW,
                composed = true,
            ) {
                OverviewTab(
                    uiState = uiState,
                    listState = overviewListState,
                    onJumpToStrategy = jumpToStrategy,
                )
            }
            KeepAliveTabPane(
                visible = currentTab == HomeDestination.STRATEGY,
                composed = offscreenWarmedUp || currentTab == HomeDestination.STRATEGY,
            ) {
                StrategyTab(
                    uiState = uiState,
                    listState = strategyListState,
                )
            }
            KeepAliveTabPane(
                visible = currentTab == HomeDestination.DIAGNOSTICS,
                composed = offscreenWarmedUp || currentTab == HomeDestination.DIAGNOSTICS,
            ) {
                DiagnosticsTab(
                    uiState = uiState,
                    listState = diagnosticsListState,
                )
            }
        }
    }
}

/**
 * Keeps tab content composed in memory and switches visibility purely on the GPU render layer
 * ({@code graphicsLayer} reading [State] during draw phase), avoiding composition and layout work
 * on every tab switch.
 */
@Composable
private fun KeepAliveTabPane(
    visible: Boolean,
    composed: Boolean,
    content: @Composable () -> Unit,
) {
    if (!composed) return
    val alphaState: State<Float> = animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
        label = "tab_alpha",
    )
    val baseModifier = Modifier
        .fillMaxSize()
        .zIndex(if (visible) 1f else 0f)
        .graphicsLayer {
            val a = alphaState.value
            alpha = a
            translationY = (1f - a) * 8f
        }
    Box(
        modifier = if (visible) baseModifier else baseModifier.clearAndSetSemantics {},
    ) {
        content()
    }
}
