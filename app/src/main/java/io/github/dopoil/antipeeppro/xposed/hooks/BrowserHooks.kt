package io.github.dopoil.antipeeppro.xposed.hooks

import android.os.CancellationSignal
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field

/**
 * {@code com.vivo.browser} hooks (clean native AON path, zero global {@code View.setVisibility}
 * hooks, zero hardcoded view resource IDs, zero obfuscated class names):
 * 1. Spoofs {@code vendor.vivo.hardware.aon} (1-arg + 2-arg) via [AonFeatureHooks].
 * 2. Hooks unobfuscated {@code com.vivo.browser.utils.FaceAuthenticateUtils}:
 *    - {@code isAonSupport(Context)} & {@code isAonHardwareSupport(Context)}: bypasses vivo's
 *      hardcoded foldable model whitelist ({@code PD2337}/{@code PD2303}/{@code PD2436}) and
 *      static caches so vivo Browser runs its own native continuous anti-peep UI across
 *      Bookmarks, History, Search, and Video on all supported models.
 *    - {@code getBrowserHistoryState(Context)}: enforces live {@code browserEnabled} toggle.
 * 3. Structurally locates {@code FaceAuthenticateUtils}'s 500ms timeout {@code Runnable}
 *    ({@code FaceAuthenticateUtils$3} on OriginOS 6) and suppresses premature 500ms {@code onError(0)}
 *    while 2D {@code FaceManager} auth is actively in flight (bounded by {@code AonBridgeEngine}'s
 *    configurable {@code initialTimeoutMs} watchdog).
 */
object BrowserHooks : ScopeHookHandler {
    private const val FACE_AUTH_UTILS_CLASS = "com.vivo.browser.utils.FaceAuthenticateUtils"

    override val scope: TargetScope = TargetScope.BROWSER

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
            scopeTag = "browser",
            predicate = {
                val cfg = RemoteConfigClient.current
                cfg.masterEnabled && cfg.browserEnabled && cfg.backendMode != AonBackendMode.NATIVE_ONLY
            },
        )
        attempted += featureRes.attempted
        succeeded += featureRes.succeeded
        failed += featureRes.failedIds

        val utilsClass = registry.findClass(FACE_AUTH_UTILS_CLASS, classLoader)
        if (utilsClass == null) {
            ModuleLog.w("[browser] FaceAuthenticateUtils not found: $FACE_AUTH_UTILS_CLASS")
            failed += "Browser:FaceAuthenticateUtils_missing"
            return HookReport(scope, attempted + 1, succeeded, failed)
        }

        // isAonSupport(Context)
        attempted++
        val isAonSupportMethod = registry.findMethodByArity(utilsClass, "isAonSupport", 1)
        if (registry.hookProtected(
                isAonSupportMethod,
                "Browser:FaceAuthenticateUtils.isAonSupport",
                XposedInterface.Hooker { chain ->
                    val cfg = RemoteConfigClient.current
                    if (!cfg.masterEnabled || cfg.backendMode == AonBackendMode.NATIVE_ONLY) {
                        return@Hooker chain.proceed()
                    }
                    cfg.browserEnabled
                },
            )
        ) {
            succeeded++
        } else {
            failed += "Browser:FaceAuthenticateUtils.isAonSupport"
        }

        // isAonHardwareSupport(Context): unlocks native continuous AON UI on non-foldable models
        attempted++
        val isAonHwMethod = registry.findMethodByArity(utilsClass, "isAonHardwareSupport", 1)
        if (registry.hookProtected(
                isAonHwMethod,
                "Browser:FaceAuthenticateUtils.isAonHardwareSupport",
                XposedInterface.Hooker { chain ->
                    val cfg = RemoteConfigClient.current
                    if (!cfg.masterEnabled || cfg.backendMode == AonBackendMode.NATIVE_ONLY) {
                        return@Hooker chain.proceed()
                    }
                    cfg.browserEnabled
                },
            )
        ) {
            succeeded++
        } else {
            failed += "Browser:FaceAuthenticateUtils.isAonHardwareSupport"
        }

        // getBrowserHistoryState(Context): allows live disabling of browser anti-peep
        attempted++
        val historyStateMethod = registry.findMethodByArity(utilsClass, "getBrowserHistoryState", 1)
        if (registry.hookProtected(
                historyStateMethod,
                "Browser:FaceAuthenticateUtils.getBrowserHistoryState",
                XposedInterface.Hooker { chain ->
                    val cfg = RemoteConfigClient.current
                    if (cfg.masterEnabled && !cfg.browserEnabled) {
                        return@Hooker 0
                    }
                    chain.proceed()
                },
            )
        ) {
            succeeded++
        } else {
            failed += "Browser:FaceAuthenticateUtils.getBrowserHistoryState"
        }

        // Structural lookup for 500ms timeout Runnable (FaceAuthenticateUtils$3 on OriginOS 6)
        attempted++
        val timeoutTarget = findTimeoutRunnable(utilsClass, classLoader, registry)
        if (timeoutTarget == null) {
            ModuleLog.w("[browser] FaceAuthenticateUtils timeout Runnable not found")
            failed += "Browser:FaceAuthenticateUtils.timeoutRunnable"
        } else {
            val (runnableClass, outerField) = timeoutTarget
            val runMethod = registry.findMethodByArity(runnableClass, "run", 0)
            val sCancelSignalField = registry.findField(utilsClass, "sCancelSignal")
            val mDistinguishSuccessField = registry.findField(utilsClass, "mDistinguishSuccess")

            if (registry.hookProtected(
                    runMethod,
                    "Browser:${runnableClass.simpleName}.run",
                    XposedInterface.Hooker { chain ->
                        val cfg = RemoteConfigClient.current
                        if (!cfg.masterEnabled || !cfg.browserEnabled ||
                            cfg.backendMode == AonBackendMode.NATIVE_ONLY
                        ) {
                            return@Hooker chain.proceed()
                        }
                        val outer = runCatching { outerField.get(chain.thisObject) }.getOrNull()
                            ?: return@Hooker chain.proceed()
                        val distinguished = runCatching {
                            (mDistinguishSuccessField?.get(outer) as? Boolean) == true
                        }.getOrDefault(false)
                        val signal = runCatching {
                            sCancelSignalField?.get(null) as? CancellationSignal
                        }.getOrNull()

                        if (!distinguished && signal != null && !signal.isCanceled) {
                            ModuleLog.d("[browser] suppressed premature 500ms AON timeout while 2D auth is in flight")
                            return@Hooker null
                        }
                        chain.proceed()
                    },
                )
            ) {
                succeeded++
            } else {
                failed += "Browser:${runnableClass.simpleName}.run"
            }
        }

        return HookReport(scope, attempted, succeeded, failed)
    }

    /**
     * Structurally finds the inner {@link Runnable} of {@code FaceAuthenticateUtils} that holds
     * solely a reference to the enclosing {@code FaceAuthenticateUtils} instance (checking {@code $3}
     * first as fast path, then {@code $1..$10}).
     */
    private fun findTimeoutRunnable(
        utilsClass: Class<*>,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): Pair<Class<*>, Field>? {
        val candidateOrder = listOf(3, 1, 2, 4, 5, 6, 7, 8, 9, 10)
        for (idx in candidateOrder) {
            val inner = registry.findClass("${FACE_AUTH_UTILS_CLASS}\$$idx", classLoader) ?: continue
            if (!Runnable::class.java.isAssignableFrom(inner)) continue
            val fields = runCatching { inner.declaredFields }.getOrNull() ?: continue
            val outerFields = fields.filter { it.type == utilsClass }
            if (fields.size == 1 && outerFields.size == 1) {
                val field = outerFields.first().apply { isAccessible = true }
                return inner to field
            }
        }
        return null
    }
}
