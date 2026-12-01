package io.github.dopoil.antipeeppro.xposed.hooks

import android.os.CancellationSignal
import android.service.notification.StatusBarNotification
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

/**
 * {@code com.android.systemui} hooks:
 * 1. Spoofs {@code vendor.vivo.hardware.aon} (1-arg + 2-arg) so {@code ApplicationUtils.mIsSupportAON}
 *    enables native heads-up anti-peep via {@code AonManagerWrapper}.
 * 2. Hooks {@code com.android.systemui.util.AonManagerWrapper.canShowHideHeadsUp(Context, NotificationEntry)}
 *    to enforce live {@code masterEnabled}/{@code headsUpEnabled} toggles and per-app whitelist/blacklist
 *    filtering using fresh RemotePreferences reads.
 * 3. Guards against cross-notification privacy bleed: when an unprotected notification replaces
 *    {@code HeadsUpManagerImpl.mEntry} while a previous protected notification's AON session is still
 *    running, cancels the stale {@code mCancelSignal} and clears {@code entry.hidePrivacy}.
 */
object SystemUiHooks : ScopeHookHandler {
    private const val AON_WRAPPER_CLASS = "com.android.systemui.util.AonManagerWrapper"

    override val scope: TargetScope = TargetScope.SYSTEM_UI

    @Volatile
    private var headsUpManagerRef: WeakReference<Any>? = null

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

        val wrapperClass = registry.findClass(AON_WRAPPER_CLASS, classLoader)

        // Capture HeadsUpManagerImpl reference cleanly from FaceAonCallback.this$0 on AON start
        val startAuthMethod = registry.findMethodByArity(wrapperClass, "startAonAuthenticate", 2)
        if (startAuthMethod != null) {
            attempted++
            if (registry.hookProtected(
                    startAuthMethod,
                    "SystemUI:AonManagerWrapper.startAonAuthenticate",
                    XposedInterface.Hooker { chain ->
                        val cb = chain.getArg(0)
                        if (cb != null) {
                            val outer = registry.getFieldValue(cb, "this$0")
                            if (outer != null) {
                                headsUpManagerRef = WeakReference(outer)
                            }
                        }
                        chain.proceed()
                    },
                )
            ) {
                succeeded++
            } else {
                failed += "SystemUI:AonManagerWrapper.startAonAuthenticate"
            }
        }

        // Per-app filter & live heads-up toggle on AonManagerWrapper.canShowHideHeadsUp
        attempted++
        val canShowMethod = registry.findMethodByArity(wrapperClass, "canShowHideHeadsUp", 2)
        if (registry.hookProtected(
                canShowMethod,
                "SystemUI:AonManagerWrapper.canShowHideHeadsUp",
                XposedInterface.Hooker { chain ->
                    val cfg = RemoteConfigClient.currentFresh()
                    val entry = chain.getArg(1)
                    if (!cfg.masterEnabled || !cfg.headsUpEnabled) {
                        ModuleLog.d("[systemui] heads-up anti-peep disabled by module config")
                        clearStaleProtectionIfActiveEntry(wrapperClass, entry, registry)
                        return@Hooker false
                    }
                    val pkg = extractNotificationPackage(entry, registry)
                    val shouldProtect = cfg.shouldProtectHeadsUpPackage(pkg)
                    if (!shouldProtect) {
                        ModuleLog.d(
                            "[systemui] heads-up filter SKIP pkg=$pkg mode=${cfg.appFilterMode.wireValue} " +
                                "listSize=${cfg.filteredPackages.size}"
                        )
                        clearStaleProtectionIfActiveEntry(wrapperClass, entry, registry)
                        return@Hooker false
                    }
                    ModuleLog.d(
                        "[systemui] heads-up filter PROTECT pkg=$pkg mode=${cfg.appFilterMode.wireValue} " +
                            "listSize=${cfg.filteredPackages.size}"
                    )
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

    /**
     * In OriginOS HeadsUpManagerImpl, mEntry is updated to the newly arriving notification BEFORE
     * canShowHideHeadsUp(ctx, entry) is evaluated. If an earlier protected notification left an AON
     * session running, its delayed callback would otherwise set hidePrivacy=true on this unprotected
     * notification. Cancel the stale AON signal only when this exact entry is the active mEntry.
     */
    private fun clearStaleProtectionIfActiveEntry(
        wrapperClass: Class<*>?,
        entry: Any?,
        registry: HookRegistry,
    ) {
        if (entry == null) return
        val manager = headsUpManagerRef?.get() ?: return
        val activeEntry = registry.getFieldValue(manager, "mEntry")
        if (activeEntry !== entry) return

        registry.setFieldValue(entry, "hidePrivacy", false)
        if (wrapperClass != null) {
            runCatching {
                val signalField = registry.findField(wrapperClass, "mCancelSignal")
                val signal = signalField?.get(null) as? CancellationSignal
                if (signal != null) {
                    signal.cancel()
                    signalField.set(null, null)
                }
            }
        }
    }

    private fun extractNotificationPackage(entry: Any?, registry: HookRegistry): String? {
        if (entry == null) return null
        val directSbn = registry.getFieldValue(entry, "mSbn") as? StatusBarNotification
        if (directSbn != null) {
            return directSbn.packageName
        }
        val methodSbn = runCatching {
            registry.findMethod(entry.javaClass, "getSbn")?.invoke(entry) as? StatusBarNotification
        }.getOrNull()
        if (methodSbn != null) {
            return methodSbn.packageName
        }
        // Fallback: NotificationEntry.mKey format is "userId|packageName|id|tag|uid"
        val key = registry.getFieldValue(entry, "mKey") as? String
        if (!key.isNullOrBlank()) {
            val parts = key.split('|')
            if (parts.size >= 2 && parts[1].isNotBlank()) {
                return parts[1]
            }
        }
        return null
    }
}
