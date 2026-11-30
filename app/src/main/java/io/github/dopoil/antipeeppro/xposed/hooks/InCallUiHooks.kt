package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedModule

/**
 * {@code com.android.incallui} hooks:
 * OriginOS 6 InCallUI ({@code com.android.incallui.utils.b}, source {@code AonManagerWrapper.java})
 * queries 2-arg {@code PackageManager.hasSystemFeature("vendor.vivo.hardware.aon", 0)} and natively
 * talks to {@code vivo_aon_service} via {@code com.vivo.aon.core.AonManager}.
 * Per-feature enablement ({@code headsCallEnabled}) is enforced live in {@code AonBridgeEngine}.
 */
object InCallUiHooks : ScopeHookHandler {
    override val scope: TargetScope = TargetScope.INCALL_UI

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        val res = AonFeatureHooks.install(
            classLoader = classLoader,
            registry = registry,
            scopeTag = "incallui",
            predicate = {
                val cfg = RemoteConfigClient.current
                cfg.masterEnabled && cfg.backendMode != AonBackendMode.NATIVE_ONLY
            },
        )
        return HookReport(scope, res.attempted, res.succeeded, res.failedIds)
    }
}
