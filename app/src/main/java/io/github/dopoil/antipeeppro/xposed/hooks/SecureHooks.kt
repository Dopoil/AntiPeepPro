package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedModule

/**
 * {@code com.iqoo.secure} hooks:
 * Unhides the "防偷窥隐私保护" preference and search index entry inside
 * {@code SmartPrivacyProtectionActivity} by spoofing {@code vendor.vivo.hardware.aon}.
 */
object SecureHooks : ScopeHookHandler {
    override val scope: TargetScope = TargetScope.IQOO_SECURE

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        val res = AonFeatureHooks.install(
            classLoader = classLoader,
            registry = registry,
            scopeTag = "iqoo_secure",
            predicate = {
                val cfg = RemoteConfigClient.current
                cfg.masterEnabled && cfg.backendMode != AonBackendMode.NATIVE_ONLY
            },
        )
        return HookReport(scope, res.attempted, res.succeeded, res.failedIds)
    }
}
