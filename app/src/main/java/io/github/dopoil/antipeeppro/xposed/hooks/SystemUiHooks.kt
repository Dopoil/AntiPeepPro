package io.github.dopoil.antipeeppro.xposed.hooks

import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * {@code com.android.systemui} hooks with 4-layer OriginOS 6 / 7 whitelist protection:
 * 1. Spoofs {@code vendor.vivo.hardware.aon} via [AonFeatureHooks].
 * 2. Hooks all overloads of {@code AonManagerWrapper.canShowHideHeadsUp} (plus fallback
 *    {@code *HideHeadsUp*} boolean methods) across known package variants, extracting the app
 *    package from any parameter position/type via [NotificationPackageExtractor] and preventing
 *    cross-notification privacy bleed.
 * 3. Passively tracks {@code HeadsUpManager*} / {@code NotificationListener.onNotificationPosted}
 *    in [HeadsUpFilterTracker] and intercepts {@code IAonService$Stub$Proxy.aonAuthenticate} when
 *    an OS update bypasses Layer 2, asynchronously returning {@code AON_RESULT_VERIFIED} via
 *    [SystemUiAonFallback] for unprotected apps.
 * 4. Emits one-shot structural / stack diagnostics without leaking notification content and
 *    supports supplemental plugin {@code ClassLoader} installation (e.g. {@code com.vivo.systemuiplugin}).
 */
object SystemUiHooks : ScopeHookHandler {
    private val AON_WRAPPER_CANDIDATES = listOf(
        "com.android.systemui.util.AonManagerWrapper",
        "com.vivo.systemui.util.AonManagerWrapper",
        "com.vivo.systemui.aon.AonManagerWrapper",
    )

    private const val AON_PROXY_CLASS = "com.vivo.framework.aon.IAonService\$Stub\$Proxy"

    private val HEADS_UP_MANAGER_CANDIDATES = listOf(
        "com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl",
        "com.android.systemui.statusbar.phone.HeadsUpManagerPhone",
        "com.android.systemui.statusbar.policy.HeadsUpManager",
        "com.android.systemui.statusbar.policy.BaseHeadsUpManager",
    )

    private val HEADS_UP_TRACKER_METHODS = listOf(
        "showNotification",
        "onAlertEntryAdded",
        "updateEntry",
        "addEntry",
    )

    private val NOTIFICATION_LISTENER_CANDIDATES = listOf(
        "com.android.systemui.statusbar.NotificationListener",
        "com.android.systemui.statusbar.phone.NotificationListenerWithPlugins",
    )

    override val scope: TargetScope = TargetScope.SYSTEM_UI

    @Volatile
    private var headsUpManagerRef: WeakReference<Any>? = null

    @Volatile
    private var cachedWrapperClass: Class<*>? = null

    private val tracker = HeadsUpFilterTracker()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val gateHooksInstalled = AtomicInteger(0)
    private val fallbackHooksInstalled = AtomicInteger(0)
    private val trackerHooksInstalled = AtomicInteger(0)

    private val loggedMissingGateMethods = AtomicBoolean(false)
    private val loggedUnresolvedGateArgs = AtomicBoolean(false)
    private val loggedFallbackStackProbe = AtomicBoolean(false)

    private data class LayerResult(
        val attempted: Int = 0,
        val succeeded: Int = 0,
        val failedIds: List<String> = emptyList(),
    )

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        val featureRes = AonFeatureHooks.install(
            classLoader = classLoader,
            registry = registry,
            scopeTag = "systemui",
            predicate = {
                val cfg = RemoteConfigClient.current
                cfg.masterEnabled && cfg.backendMode != AonBackendMode.NATIVE_ONLY
            },
        )
        var attempted = featureRes.attempted
        var succeeded = featureRes.succeeded
        val failed = featureRes.failedIds.toMutableList()

        val wrapperRes = installWrapperHooks(classLoader, registry)
        attempted += wrapperRes.attempted
        succeeded += wrapperRes.succeeded
        failed += wrapperRes.failedIds

        installTrackerHooks(classLoader, registry)

        val fallbackRes = installFallbackProxyHooks(classLoader, registry)
        attempted += fallbackRes.attempted
        succeeded += fallbackRes.succeeded

        LockscreenNotificationRevealController.install(classLoader, registry)

        if (gateHooksInstalled.get() == 0 && fallbackHooksInstalled.get() == 0) {
            if (wrapperRes.attempted == 0 && fallbackRes.attempted == 0) {
                attempted++
            }
            failed += "SystemUI:AonProtectionMissing"
        }

        ModuleLog.i(
            "[systemui] ready: ${RemoteConfigClient.diagnosticSummary()} " +
                "gateHooks=${gateHooksInstalled.get()} " +
                "fallbackHooks=${fallbackHooksInstalled.get()} " +
                "trackerHooks=${trackerHooksInstalled.get()} " +
                "lockscreenHooks=${LockscreenNotificationRevealController.installedHookCount}"
        )

        return HookReport(scope, attempted, succeeded, failed)
    }

    fun installSupplemental(
        module: XposedModule,
        packageName: String,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ) {
        if (gateHooksInstalled.get() > 0 &&
            trackerHooksInstalled.get() > 0 &&
            fallbackHooksInstalled.get() > 0 &&
            LockscreenNotificationRevealController.hasAllCoreHooks
        ) {
            return
        }
        val beforeGate = gateHooksInstalled.get()
        val beforeFallback = fallbackHooksInstalled.get()
        val beforeTracker = trackerHooksInstalled.get()
        val beforeLockscreen = LockscreenNotificationRevealController.installedHookCount

        if (beforeGate == 0) {
            installWrapperHooks(classLoader, registry)
        }
        if (beforeTracker == 0) {
            installTrackerHooks(classLoader, registry)
        }
        if (beforeFallback == 0) {
            installFallbackProxyHooks(classLoader, registry)
        }
        if (!LockscreenNotificationRevealController.hasAllCoreHooks) {
            LockscreenNotificationRevealController.install(classLoader, registry)
        }

        if (gateHooksInstalled.get() != beforeGate ||
            fallbackHooksInstalled.get() != beforeFallback ||
            trackerHooksInstalled.get() != beforeTracker ||
            LockscreenNotificationRevealController.installedHookCount != beforeLockscreen
        ) {
            ModuleLog.i(
                "[systemui] supplemental pkg=$packageName: " +
                    "gateHooks=${gateHooksInstalled.get()} " +
                    "fallbackHooks=${fallbackHooksInstalled.get()} " +
                    "trackerHooks=${trackerHooksInstalled.get()} " +
                    "lockscreenHooks=${LockscreenNotificationRevealController.installedHookCount}"
            )
        }
    }

    private fun installWrapperHooks(
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): LayerResult {
        val wrapperClass = registry.findClassAny(AON_WRAPPER_CANDIDATES, classLoader)?.also {
            cachedWrapperClass = it
        } ?: cachedWrapperClass

        var attempted = 0
        var succeeded = 0
        val failedIds = mutableListOf<String>()

        val startAuthMethods = registry.findAllMethodsByName(wrapperClass, "startAonAuthenticate")
        for (method in startAuthMethods) {
            val alreadyHooked = registry.isHooked(method)
            attempted++
            if (registry.hookProtected(
                    method,
                    "SystemUI:AonManagerWrapper.startAonAuthenticate/${method.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        captureHeadsUpManagerFromArgs(chain.args, registry)
                        chain.proceed()
                    },
                )
            ) {
                if (!alreadyHooked || attempted > 0) {
                    succeeded++
                }
            } else {
                failedIds += "SystemUI:AonManagerWrapper.startAonAuthenticate/${method.parameterCount}"
            }
        }

        val exactGateMethods = registry.findAllMethodsByName(wrapperClass, "canShowHideHeadsUp")
            .filter(::isBooleanReturn)
        val gateMethods = if (exactGateMethods.isNotEmpty() || wrapperClass == null) {
            exactGateMethods
        } else {
            registry.findMethodsMatching(wrapperClass) { method ->
                isBooleanReturn(method) && method.name.contains("HideHeadsUp", ignoreCase = true)
            }
        }

        if (gateMethods.isEmpty()) {
            if (loggedMissingGateMethods.compareAndSet(false, true)) {
                if (wrapperClass != null) {
                    ModuleLog.w(
                        "[systemui] Layer2 gate missing on ${wrapperClass.name}; " +
                            "declared=${registry.describeDeclaredMethods(wrapperClass)}"
                    )
                } else {
                    ModuleLog.w(
                        "[systemui] Layer2 AonManagerWrapper not found in " +
                            "${classLoader.javaClass.simpleName}; relying on Layer3 fallback"
                    )
                }
            }
        } else {
            for (method in gateMethods) {
                val alreadyHooked = registry.isHooked(method)
                attempted++
                val hookId = "SystemUI:${wrapperClass?.simpleName ?: "AonManagerWrapper"}.${method.name}/${method.parameterCount}"
                if (registry.hookProtected(
                        method,
                        hookId,
                        XposedInterface.Hooker { chain ->
                            val cfg = RemoteConfigClient.currentFresh()
                            val args = chain.args.toTypedArray()
                            val pkg = NotificationPackageExtractor.extractFromArgs(args)

                            if (!cfg.masterEnabled || !cfg.headsUpEnabled) {
                                tracker.recordGateEvaluation(pkg, shouldProtect = false)
                                ModuleLog.d("[systemui] heads-up anti-peep disabled by module config")
                                clearStaleProtectionIfActiveEntry(wrapperClass, args, registry)
                                return@Hooker false
                            }

                            if (pkg == null && loggedUnresolvedGateArgs.compareAndSet(false, true)) {
                                ModuleLog.w(
                                    "[systemui] canShowHideHeadsUp pkg=null args=" +
                                        NotificationPackageExtractor.describeArgsForDiagnostics(args)
                                )
                            }

                            val shouldProtect = cfg.shouldProtectHeadsUpPackage(pkg)
                            tracker.recordGateEvaluation(pkg, shouldProtect)
                            if (pkg != null) {
                                tracker.recordNotification(pkg, HeadsUpFilterTracker.Source.HEADS_UP_MANAGER)
                            }

                            if (!shouldProtect) {
                                ModuleLog.d(
                                    "[systemui] heads-up filter SKIP pkg=$pkg mode=${cfg.appFilterMode.wireValue} " +
                                        "listSize=${cfg.filteredPackages.size}"
                                )
                                clearStaleProtectionIfActiveEntry(wrapperClass, args, registry)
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
                    if (!alreadyHooked) {
                        gateHooksInstalled.incrementAndGet()
                    }
                }
            }
        }

        return LayerResult(attempted, succeeded, failedIds)
    }

    private fun installTrackerHooks(
        classLoader: ClassLoader,
        registry: HookRegistry,
    ) {
        for (candidate in HEADS_UP_MANAGER_CANDIDATES) {
            val clazz = registry.findClass(candidate, classLoader) ?: continue
            var hookedForManager = 0
            for (methodName in HEADS_UP_TRACKER_METHODS) {
                for (method in registry.findAllMethodsByName(clazz, methodName)) {
                    val alreadyHooked = registry.isHooked(method)
                    val hookId = "SystemUI:${clazz.simpleName}.$methodName/${method.parameterCount}"
                    if (registry.hookProtected(
                            method,
                            hookId,
                            XposedInterface.Hooker { chain ->
                                chain.thisObject?.let { headsUpManagerRef = WeakReference(it) }
                                val args = chain.args.toTypedArray()
                                NotificationPackageExtractor.extractFromArgs(args)?.let { pkg ->
                                    tracker.recordNotification(pkg, HeadsUpFilterTracker.Source.HEADS_UP_MANAGER)
                                }
                                chain.proceed()
                            },
                        )
                    ) {
                        hookedForManager++
                        if (!alreadyHooked) {
                            trackerHooksInstalled.incrementAndGet()
                        }
                    }
                }
            }
            if (hookedForManager > 0) break
        }

        for (candidate in NOTIFICATION_LISTENER_CANDIDATES) {
            val clazz = registry.findClass(candidate, classLoader) ?: continue
            var hookedForListener = 0
            for (method in registry.findAllMethodsByName(clazz, "onNotificationPosted")) {
                val alreadyHooked = registry.isHooked(method)
                val hookId = "SystemUI:${clazz.simpleName}.onNotificationPosted/${method.parameterCount}"
                if (registry.hookProtected(
                        method,
                        hookId,
                        XposedInterface.Hooker { chain ->
                            val args = chain.args.toTypedArray()
                            if (!SystemUiAonFallback.isOngoingNotificationArg(args)) {
                                NotificationPackageExtractor.extractFromArgs(args)?.let { pkg ->
                                    tracker.recordNotification(pkg, HeadsUpFilterTracker.Source.NOTIFICATION_POSTED)
                                    LockscreenNotificationRevealController.onNotificationPosted(pkg)
                                }
                            }
                            chain.proceed()
                        },
                    )
                ) {
                    hookedForListener++
                    if (!alreadyHooked) {
                        trackerHooksInstalled.incrementAndGet()
                    }
                }
            }
            if (hookedForListener > 0) break
        }
    }

    private fun installFallbackProxyHooks(
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): LayerResult {
        val proxyClass = registry.findClass(AON_PROXY_CLASS, classLoader)
            ?: return LayerResult()
        val authMethods = registry.findAllMethodsByName(proxyClass, "aonAuthenticate")
        var attempted = 0
        var succeeded = 0

        for (method in authMethods) {
            val alreadyHooked = registry.isHooked(method)
            attempted++
            val hookId = "SystemUI:IAonServiceProxy.aonAuthenticate/${method.parameterCount}"
            if (registry.hookProtected(
                    method,
                    hookId,
                    XposedInterface.Hooker { chain ->
                        if (LockscreenNotificationRevealController.isCallingAuthOnCurrentThread() ||
                            LockscreenNotificationRevealController.isLockscreenAuthActive()
                        ) {
                            return@Hooker chain.proceed()
                        }
                        val args = chain.args.toTypedArray()
                        val cfg = RemoteConfigClient.currentFresh()
                        val activeMgrPkg = resolveActiveHeadsUpManagerPackage(registry)
                        val decision = tracker.evaluateAonFallback(
                            config = cfg,
                            activeManagerPackage = activeMgrPkg,
                        )

                        if (gateHooksInstalled.get() == 0 &&
                            loggedFallbackStackProbe.compareAndSet(false, true)
                        ) {
                            ModuleLog.i(
                                "[systemui] Layer3 first AON probe (gateMissing) " +
                                    "action=${decision.action} pkg=${decision.packageName} " +
                                    "src=${decision.source} reason=${decision.reason} " +
                                    "stack=${SystemUiAonFallback.formatCallerStack(Throwable().stackTrace)}"
                            )
                        }

                        if (decision.action == HeadsUpFilterTracker.FallbackAction.BYPASS_AS_VERIFIED) {
                            val rawCallback = SystemUiAonFallback.findAonCallbackArg(args)
                            if (rawCallback != null) {
                                if (loggedFallbackStackProbe.compareAndSet(false, true)) {
                                    ModuleLog.i(
                                        "[systemui] Layer3 fallback bypass triggered " +
                                            "pkg=${decision.packageName} src=${decision.source} " +
                                            "reason=${decision.reason} " +
                                            "stack=${SystemUiAonFallback.formatCallerStack(Throwable().stackTrace)}"
                                    )
                                }
                                ModuleLog.d(
                                    "[systemui] Layer3 BYPASS_AS_VERIFIED pkg=${decision.packageName} " +
                                        "src=${decision.source} reason=${decision.reason}"
                                )
                                clearActiveEntryHidePrivacy(registry)
                                mainHandler.post {
                                    SystemUiAonFallback.deliverVerifiedResult(rawCallback)
                                }
                                return@Hooker null
                            }
                            ModuleLog.w(
                                "[systemui] Layer3 bypass skipped (callback arg missing) args=" +
                                    NotificationPackageExtractor.describeArgsForDiagnostics(args)
                            )
                        }

                        chain.proceed()
                    },
                )
            ) {
                succeeded++
                if (!alreadyHooked) {
                    fallbackHooksInstalled.incrementAndGet()
                }
            }
        }

        return LayerResult(attempted = attempted, succeeded = succeeded)
    }

    private fun captureHeadsUpManagerFromArgs(args: List<Any?>, registry: HookRegistry) {
        for (arg in args) {
            if (arg == null) continue
            val directOuter = registry.getFieldValue(arg, "this$0")
                ?: registry.getFieldValueByPredicate(arg) { field ->
                    field.name.startsWith("this$") || field.type.name.contains("HeadsUp")
                }
            if (directOuter != null) {
                headsUpManagerRef = WeakReference(directOuter)
                return
            }
        }
    }

    private fun resolveActiveHeadsUpManagerPackage(registry: HookRegistry): String? {
        val activeEntry = resolveActiveEntry(registry) ?: return null
        return NotificationPackageExtractor.extractFromObject(activeEntry)
    }

    private fun resolveActiveEntry(registry: HookRegistry): Any? {
        val manager = headsUpManagerRef?.get() ?: return null
        return registry.getFieldValue(manager, "mEntry")
            ?: registry.getFieldValueByPredicate(manager) { field ->
                val typeName = field.type.name
                typeName.contains("NotificationEntry") ||
                    typeName.contains("EntryAdapter") ||
                    typeName.contains("HeadsUpEntry")
            }
    }

    private fun clearActiveEntryHidePrivacy(registry: HookRegistry) {
        val activeEntry = resolveActiveEntry(registry) ?: return
        registry.setFieldValue(activeEntry, "hidePrivacy", false)
        cancelStaticAonSignal(cachedWrapperClass, registry)
    }

    /**
     * In OriginOS HeadsUpManagerImpl, mEntry is updated to the newly arriving notification BEFORE
     * canShowHideHeadsUp is evaluated. If an earlier protected notification left an AON session
     * running, cancel its stale signal and clear entry.hidePrivacy when this entry is active.
     */
    private fun clearStaleProtectionIfActiveEntry(
        wrapperClass: Class<*>?,
        args: Array<Any?>,
        registry: HookRegistry,
    ) {
        val activeEntry = resolveActiveEntry(registry) ?: return
        val matchesActive = args.any { it === activeEntry } || run {
            val argPkg = NotificationPackageExtractor.extractFromArgs(args)
            val activePkg = NotificationPackageExtractor.extractFromObject(activeEntry)
            argPkg != null && argPkg == activePkg
        }
        if (!matchesActive) return

        registry.setFieldValue(activeEntry, "hidePrivacy", false)
        cancelStaticAonSignal(wrapperClass, registry)
    }

    private fun cancelStaticAonSignal(wrapperClass: Class<*>?, registry: HookRegistry) {
        val targetClass = wrapperClass ?: cachedWrapperClass ?: return
        runCatching {
            val signalField = registry.findField(targetClass, "mCancelSignal")
                ?: registry.findFieldByPredicate(targetClass) { field ->
                    Modifier.isStatic(field.modifiers) &&
                        CancellationSignal::class.java.isAssignableFrom(field.type)
                }
                ?: return
            val signal = signalField.get(null) as? CancellationSignal ?: return
            signal.cancel()
            signalField.set(null, null)
        }
    }

    private fun isBooleanReturn(method: Method): Boolean {
        return method.returnType == Boolean::class.javaPrimitiveType ||
            method.returnType == java.lang.Boolean::class.java
    }
}
