package io.github.dopoil.antipeeppro.xposed.hooks

import android.service.notification.StatusBarNotification
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * {@code com.android.systemui} hooks:
 * 1. Spoofs {@code vendor.vivo.hardware.aon} (1-arg + 2-arg) so {@code ApplicationUtils.mIsSupportAON}
 *    enables native heads-up anti-peep via {@code AonManagerWrapper}.
 * 2. Hooks {@code com.android.systemui.util.AonManagerWrapper.canShowHideHeadsUp(Context, NotificationEntry)}
 *    to enforce live {@code masterEnabled}/{@code headsUpEnabled} toggles and per-app whitelist/blacklist
 *    filtering without touching {@code HeadsUpManagerImpl} polarity.
 */
object SystemUiHooks : ScopeHookHandler {
    private const val AON_WRAPPER_CLASS = "com.android.systemui.util.AonManagerWrapper"

    override val scope: TargetScope = TargetScope.SYSTEM_UI

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        var attempted = 0
        var succeeded = 0
        val failed = mutableListOf<String>()

        val featureRes = AonFeatureHooks.install(
            classLoader = classLoader,
            registry = registry,
            scopeTag = "systemui",
            predicate = {
                val cfg = RemoteConfigClient.current
                cfg.masterEnabled && cfg.backendMode != AonBackendMode.NATIVE_ONLY
            },
        )
        attempted += featureRes.attempted
        succeeded += featureRes.succeeded
        failed += featureRes.failedIds

        // Per-app filter & live heads-up toggle on AonManagerWrapper.canShowHideHeadsUp
        attempted++
        val wrapperClass = registry.findClass(AON_WRAPPER_CLASS, classLoader)
        val canShowMethod = registry.findMethodByArity(wrapperClass, "canShowHideHeadsUp", 2)
        if (registry.hookProtected(
                canShowMethod,
                "SystemUI:AonManagerWrapper.canShowHideHeadsUp",
                XposedInterface.Hooker { chain ->
                    val cfg = RemoteConfigClient.current
                    if (!cfg.masterEnabled || !cfg.headsUpEnabled) {
                        ModuleLog.d("[systemui] heads-up anti-peep disabled by module config")
                        return@Hooker false
                    }
                    val entry = chain.getArg(1)
                    val pkg = extractNotificationPackage(entry, registry)
                    if (!cfg.shouldProtectHeadsUpPackage(pkg)) {
                        ModuleLog.d("[systemui] heads-up anti-peep skipped for pkg=$pkg mode=${cfg.appFilterMode.wireValue}")
                        return@Hooker false
                    }
                    chain.proceed()
                },
            )
        ) {
            succeeded++
        } else {
            failed += "SystemUI:AonManagerWrapper.canShowHideHeadsUp"
        }

        return HookReport(scope, attempted, succeeded, failed)
    }

    private fun extractNotificationPackage(entry: Any?, registry: HookRegistry): String? {
        if (entry == null) return null
        val sbn = runCatching {
            val getter = registry.findMethod(entry.javaClass, "getSbn")
            if (getter != null) {
                getter.invoke(entry) as? StatusBarNotification
            } else {
                registry.getFieldValue(entry, "mSbn") as? StatusBarNotification
            }
        }.getOrNull() ?: (registry.getFieldValue(entry, "mSbn") as? StatusBarNotification)
        return sbn?.packageName
    }
}
