package io.github.dopoil.antipeeppro.xposed.hooks

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewParent
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.dopoil.antipeeppro.xposed.aon.AonProtocol
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * SystemUI-side controller for Lockscreen Face-Reveal Notifications (without unlocking the device).
 *
 * Bridges OriginOS 6 / 7 (Android 16 / 17) lockscreen notification redaction hooks
 * (`NotificationLockscreenUserManagerImpl` + `ExpandableNotificationRow`) and keyguard/doze
 * lifecycle signals (`StatusBarStateControllerImpl` + `KeyguardStateControllerImpl` +
 * `KeyguardManager` SDK fallback + screen broadcasts) to [LockscreenRevealStateMachine] and
 * vivo's `AonManager`.
 */
object LockscreenNotificationRevealController {
    private val LOCKSCREEN_USER_MGR_CANDIDATES = listOf(
        "com.android.systemui.statusbar.NotificationLockscreenUserManagerImpl",
        "com.vivo.systemui.statusbar.VivoNotificationLockscreenUserManagerImpl",
    )
    private const val EXPANDABLE_ROW_CLASS =
        "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"
    private const val STATUS_BAR_STATE_CTRL_CLASS =
        "com.android.systemui.statusbar.StatusBarStateControllerImpl"
    private const val KEYGUARD_STATE_CTRL_CLASS =
        "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl"
    private val VIVO_AON_MANAGER_CANDIDATES = listOf(
        "com.vivo.aon.core.AonManager",
        "com.vivo.framework.aon.AonManager",
    )
    private const val KEY_FACE_UNLOCK_KEYGUARD_ENABLED = "face_unlock_keyguard_enabled"

    private const val REDACTION_TYPE_PUBLIC = 1
    private const val STATUS_BAR_STATE_KEYGUARD = 1
    private const val STATUS_BAR_STATE_SHADE_LOCKED = 2
    private const val REVEAL_ANIMATION_DURATION_MS = 360L
    private const val ANIMATE_SHOWING_PUBLIC_TIME_FIELD = "animateShowingPublicTime"
    private const val STACK_SCROLL_LAYOUT_SIMPLE_NAME = "NotificationStackScrollLayout"

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val hooksInstalled = AtomicInteger(0)
    private val redactionHooksInstalled = AtomicInteger(0)
    private val rowHooksInstalled = AtomicInteger(0)
    private val stateHooksInstalled = AtomicInteger(0)
    private val configListenerRegistered = AtomicBoolean(false)
    private val screenReceiverRegistered = AtomicBoolean(false)
    private val loggedUnresolvedRowPkg = AtomicBoolean(false)
    private val loggedUnresolvedRedactionPkg = AtomicBoolean(false)
    private val loggedMissingAonManager = AtomicBoolean(false)

    private val callingOwnAuth = ThreadLocal<Boolean>()

    private data class ResolvedAonClient(
        val manager: Any,
        val authMethod: Method,
        val callbackClass: Class<*>,
        val arityKind: AonAuthArity,
    )

    private enum class AonAuthArity {
        SIGNAL_CALLBACK_USER,
        SIGNAL_CALLBACK_HANDLER_USER,
        SIGNAL_CALLBACK,
    }

    @Volatile
    private var appContextRef: WeakReference<Context>? = null

    @Volatile
    private var lockscreenUserManagerRef: WeakReference<Any>? = null

    @Volatile
    private var statusBarStateControllerRef: WeakReference<Any>? = null

    @Volatile
    private var keyguardStateControllerRef: WeakReference<Any>? = null

    @Volatile
    private var cachedClassLoader: ClassLoader? = null

    @Volatile
    private var cachedRegistry: HookRegistry? = null

    private val trackedRows: MutableMap<Any, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    /** Tracks only rows whose lockscreen visibility was actually overridden by this controller. */
    private val managedRows: MutableMap<Any, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    private val activeCancelSignal = AtomicReference<CancellationSignal?>(null)

    @Volatile
    private var cachedAonClient: ResolvedAonClient? = null

    private val authClient = object : LockscreenRevealStateMachine.AuthClient {
        override fun startAuth(
            onResult: (faceCount: Int, result: Int) -> Unit,
            onError: (errorCode: Int) -> Unit,
        ): Boolean {
            return startVivoAonAuth(onResult, onError)
        }

        override fun cancelAuth() {
            cancelVivoAonAuth()
        }
    }

    private val uiBridge = object : LockscreenRevealStateMachine.UiBridge {
        override fun refreshLockscreenNotifications(revealed: Boolean, reason: String) {
            ModuleLog.d("[systemui-lockscreen] refresh notifications revealed=$revealed reason=$reason")
            mainHandler.post {
                applyLockscreenNotificationRefresh(revealed, reason)
            }
        }
    }

    private val timeoutScheduler = object : LockscreenRevealStateMachine.TimeoutScheduler {
        override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
            val canceled = AtomicBoolean(false)
            val runnable = Runnable {
                if (!canceled.get()) {
                    action()
                }
            }
            mainHandler.postDelayed(runnable, delayMs)
            return {
                if (canceled.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(runnable)
                }
            }
        }
    }

    private val stateMachine = LockscreenRevealStateMachine(
        authClient = authClient,
        uiBridge = uiBridge,
        timer = timeoutScheduler,
        authTimeoutMs = AonProtocol.LOCKSCREEN_AUTH_TIMEOUT_MS,
    )

    val installedHookCount: Int
        get() = hooksInstalled.get()

    val hasAllCoreHooks: Boolean
        get() = redactionHooksInstalled.get() > 0 &&
            rowHooksInstalled.get() > 0 &&
            stateHooksInstalled.get() > 0

    fun isCallingAuthOnCurrentThread(): Boolean = callingOwnAuth.get() == true

    /**
     * Thread-agnostic guard used by SystemUI Layer 3 fallback: prevents HeadsUp fallback bypass
     * from ever intercepting lockscreen AON authentication even if a future OS update dispatches
     * `AonManager.authenticate` onto an internal worker Handler thread.
     */
    fun isLockscreenAuthActive(): Boolean = stateMachine.isAuthRunning

    fun install(classLoader: ClassLoader, registry: HookRegistry): Int {
        if (cachedClassLoader == null) {
            cachedClassLoader = classLoader
        }
        cachedRegistry = registry

        if (configListenerRegistered.compareAndSet(false, true)) {
            RemoteConfigClient.addListener { updated ->
                mainHandler.post {
                    stateMachine.onConfigUpdated(updated)
                    syncEnvironment("config_listener", updated)
                }
            }
        }

        val before = hooksInstalled.get()
        installLockscreenUserManagerHooks(classLoader, registry)
        installExpandableRowHooks(classLoader, registry)
        installStatusBarAndKeyguardHooks(classLoader, registry)
        val delta = hooksInstalled.get() - before
        if (delta > 0) {
            ModuleLog.i(
                "[systemui-lockscreen] hooks ready: redaction=${redactionHooksInstalled.get()} " +
                    "row=${rowHooksInstalled.get()} state=${stateHooksInstalled.get()} " +
                    "total=${hooksInstalled.get()}"
            )
        }
        return delta
    }

    fun onNotificationPosted(packageName: String?) {
        if (LockscreenRevealStateMachine.isSystemExemptPackage(packageName)) return
        val cfg = RemoteConfigClient.currentFresh()
        if (!cfg.shouldProtectLockscreenPackage(packageName)) return
        mainHandler.post {
            val env = captureEnvironment(cfg, forceHasProtected = true)
            stateMachine.onEnvironmentChanged(env, cfg)
            stateMachine.onProtectedNotificationPosted(cfg)
        }
    }

    private fun installLockscreenUserManagerHooks(
        classLoader: ClassLoader,
        registry: HookRegistry,
    ) {
        val mgrClass = registry.findClassAny(LOCKSCREEN_USER_MGR_CANDIDATES, classLoader) ?: return

        val redactionMethods = registry.findAllMethodsByName(mgrClass, "getRedactionType")
            .filter { it.returnType == Int::class.javaPrimitiveType }
        if (redactionMethods.isNotEmpty()) {
            for (method in redactionMethods) {
                val alreadyHooked = registry.isHooked(method)
                if (registry.hookProtected(
                        method,
                        "SystemUI:LockscreenUserMgr.getRedactionType/${method.parameterCount}",
                        XposedInterface.Hooker { chain ->
                            captureLockscreenUserManager(chain.thisObject, registry)
                            val cfg = RemoteConfigClient.currentFresh()
                            if (!cfg.masterEnabled || !cfg.lockscreenRevealEnabled) {
                                return@Hooker chain.proceed()
                            }
                            val args = chain.args.toTypedArray()
                            val entry = args.firstOrNull()
                            val isAppLocked = isEntryAppLocked(entry, registry)
                            val isOngoing = isEntryOngoing(entry, registry)
                            val pkg = NotificationPackageExtractor.extractFromArgs(args)
                            if (pkg == null && loggedUnresolvedRedactionPkg.compareAndSet(false, true)) {
                                ModuleLog.w(
                                    "[systemui-lockscreen] getRedactionType pkg=null args=" +
                                        NotificationPackageExtractor.describeArgsForDiagnostics(args)
                                )
                            }
                            val override = stateMachine.evaluateNotificationVisibility(cfg, pkg, isAppLocked, isOngoing)
                            if (LockscreenRevealStateMachine.shouldKeepPublicRedactionBound(override)) {
                                // Keep redactionType stably PUBLIC across FORCE_HIDE <-> FORCE_REVEAL on
                                // lockscreen so NotifUiAdjustmentProvider / RowContentBindStage never rebinds
                                // mid-animation. Visual reveal is driven solely by isShowingPublic + setHideSensitive.
                                REDACTION_TYPE_PUBLIC
                            } else {
                                chain.proceed()
                            }
                        },
                    )
                ) {
                    if (!alreadyHooked) {
                        hooksInstalled.incrementAndGet()
                        redactionHooksInstalled.incrementAndGet()
                    }
                }
            }
        } else {
            // Fallback for older AOSP / ROM variants using boolean needsRedaction(NotificationEntry)
            val legacyMethods = registry.findAllMethodsByName(mgrClass, "needsRedaction")
                .filter { it.returnType == Boolean::class.javaPrimitiveType }
            for (method in legacyMethods) {
                val alreadyHooked = registry.isHooked(method)
                if (registry.hookProtected(
                        method,
                        "SystemUI:LockscreenUserMgr.needsRedaction/${method.parameterCount}",
                        XposedInterface.Hooker { chain ->
                            captureLockscreenUserManager(chain.thisObject, registry)
                            val cfg = RemoteConfigClient.currentFresh()
                            if (!cfg.masterEnabled || !cfg.lockscreenRevealEnabled) {
                                return@Hooker chain.proceed()
                            }
                            val args = chain.args.toTypedArray()
                            val entry = args.firstOrNull()
                            val isAppLocked = isEntryAppLocked(entry, registry)
                            val isOngoing = isEntryOngoing(entry, registry)
                            val pkg = NotificationPackageExtractor.extractFromArgs(args)
                            if (pkg == null && loggedUnresolvedRedactionPkg.compareAndSet(false, true)) {
                                ModuleLog.w(
                                    "[systemui-lockscreen] needsRedaction pkg=null args=" +
                                        NotificationPackageExtractor.describeArgsForDiagnostics(args)
                                )
                            }
                            val override = stateMachine.evaluateNotificationVisibility(cfg, pkg, isAppLocked, isOngoing)
                            if (LockscreenRevealStateMachine.shouldKeepPublicRedactionBound(override)) {
                                true
                            } else {
                                chain.proceed()
                            }
                        },
                    )
                ) {
                    if (!alreadyHooked) {
                        hooksInstalled.incrementAndGet()
                        redactionHooksInstalled.incrementAndGet()
                    }
                }
            }
        }

        for (methodName in listOf("onStateChanged", "updatePublicMode")) {
            for (method in registry.findAllMethodsByName(mgrClass, methodName)) {
                val alreadyHooked = registry.isHooked(method)
                if (registry.hookProtected(
                        method,
                        "SystemUI:LockscreenUserMgr.$methodName/${method.parameterCount}",
                        XposedInterface.Hooker { chain ->
                            captureLockscreenUserManager(chain.thisObject, registry)
                            val res = chain.proceed()
                            syncEnvironmentNow("lockscreen_mgr_$methodName")
                            res
                        },
                    )
                ) {
                    if (!alreadyHooked) {
                        hooksInstalled.incrementAndGet()
                        stateHooksInstalled.incrementAndGet()
                    }
                }
            }
        }
    }

    private fun installExpandableRowHooks(
        classLoader: ClassLoader,
        registry: HookRegistry,
    ) {
        val rowClass = registry.findClass(EXPANDABLE_ROW_CLASS, classLoader) ?: return

        val isShowingPublicMethods = registry.findAllMethodsByName(rowClass, "isShowingPublic")
            .filter { it.parameterCount == 0 && it.returnType == Boolean::class.javaPrimitiveType }
        for (method in isShowingPublicMethods) {
            val alreadyHooked = registry.isHooked(method)
            if (registry.hookProtected(
                    method,
                    "SystemUI:ExpandableNotificationRow.isShowingPublic",
                    XposedInterface.Hooker { chain ->
                        val row = chain.thisObject
                        if (row != null) {
                            trackedRows[row] = true
                            ensureContextFromView(row)
                        }
                        val nativeResult = (chain.proceed() as? Boolean) ?: false
                        val cfg = RemoteConfigClient.currentFresh()
                        if (!cfg.masterEnabled || !cfg.lockscreenRevealEnabled || row == null) {
                            return@Hooker nativeResult
                        }
                        when (evaluateRowVisibility(row, cfg, registry, logUnresolvedPkg = true)) {
                            LockscreenRevealStateMachine.VisibilityOverride.FORCE_REVEAL -> {
                                managedRows[row] = true
                                false
                            }
                            LockscreenRevealStateMachine.VisibilityOverride.FORCE_HIDE -> {
                                managedRows[row] = true
                                true
                            }
                            LockscreenRevealStateMachine.VisibilityOverride.PASS_THROUGH -> nativeResult
                        }
                    },
                )
            ) {
                if (!alreadyHooked) {
                    hooksInstalled.incrementAndGet()
                    rowHooksInstalled.incrementAndGet()
                }
            }
        }

        for (method in registry.findAllMethodsByName(rowClass, "setHideSensitive")) {
            val alreadyHooked = registry.isHooked(method)
            if (registry.hookProtected(
                    method,
                    "SystemUI:ExpandableNotificationRow.setHideSensitive/${method.parameterCount}",
                    XposedInterface.Hooker { chain ->
                        val row = chain.thisObject
                        if (row != null) {
                            trackedRows[row] = true
                            ensureContextFromView(row)
                        }
                        val cfg = RemoteConfigClient.currentFresh()
                        val rawArgs = chain.args
                        if (cfg.masterEnabled &&
                            cfg.lockscreenRevealEnabled &&
                            row != null &&
                            rawArgs.isNotEmpty() &&
                            rawArgs[0] is Boolean
                        ) {
                            val originalHideSensitive = rawArgs[0] as Boolean
                            val override = evaluateRowVisibility(row, cfg, registry)
                            val adjustedHideSensitive =
                                LockscreenRevealStateMachine.resolveHideSensitiveArg(override, originalHideSensitive)
                            if (adjustedHideSensitive != originalHideSensitive) {
                                managedRows[row] = true
                                val modifiedArgs = rawArgs.toTypedArray()
                                modifiedArgs[0] = adjustedHideSensitive
                                return@Hooker chain.proceed(modifiedArgs)
                            }
                        }
                        chain.proceed()
                    },
                )
            ) {
                if (!alreadyHooked) {
                    hooksInstalled.incrementAndGet()
                    rowHooksInstalled.incrementAndGet()
                }
            }
        }

        val setNeedsRedactionMethods = registry.findAllMethodsByName(rowClass, "setNeedsRedaction")
            .filter { it.parameterCount == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType }
        for (method in setNeedsRedactionMethods) {
            val alreadyHooked = registry.isHooked(method)
            if (registry.hookProtected(
                    method,
                    "SystemUI:ExpandableNotificationRow.setNeedsRedaction/1",
                    XposedInterface.Hooker { chain ->
                        val row = chain.thisObject
                        val needsRedactionArg = chain.args.firstOrNull() as? Boolean
                        if (row != null && needsRedactionArg != null) {
                            val cfg = RemoteConfigClient.currentFresh()
                            if (cfg.masterEnabled && cfg.lockscreenRevealEnabled) {
                                val override = evaluateRowVisibility(row, cfg, registry)
                                if (LockscreenRevealStateMachine.shouldBlockRedactionRelease(override, needsRedactionArg)) {
                                    // Keep mPublicLayout bound while protected on lockscreen so re-hiding
                                    // when the owner looks away animates immediately without re-inflation.
                                    return@Hooker null
                                }
                            }
                        }
                        chain.proceed()
                    },
                )
            ) {
                if (!alreadyHooked) {
                    hooksInstalled.incrementAndGet()
                    rowHooksInstalled.incrementAndGet()
                }
            }
        }
    }

    private fun evaluateRowVisibility(
        row: Any,
        cfg: ConfigSnapshot,
        registry: HookRegistry,
        logUnresolvedPkg: Boolean = false,
    ): LockscreenRevealStateMachine.VisibilityOverride {
        // Respect iManager app-lock strictly (computed inside native isShowingPublic)
        if (isRowAppLocked(row, registry)) {
            return LockscreenRevealStateMachine.VisibilityOverride.PASS_THROUGH
        }
        val carrier = resolveRowNotificationCarrier(row, registry)
        val isOngoing = isEntryOngoing(carrier, registry)
        val pkg = extractRowPackage(row, carrier)
        if (pkg == null && logUnresolvedPkg && loggedUnresolvedRowPkg.compareAndSet(false, true)) {
            ModuleLog.w(
                "[systemui-lockscreen] isShowingPublic pkg=null carrier=" +
                    NotificationPackageExtractor.describeArgsForDiagnostics(arrayOf(carrier ?: row))
            )
        }
        return stateMachine.evaluateNotificationVisibility(
            currentConfig = cfg,
            packageName = pkg,
            isAppLocked = false,
            isOngoing = isOngoing,
        )
    }

    private fun installStatusBarAndKeyguardHooks(
        classLoader: ClassLoader,
        registry: HookRegistry,
    ) {
        val sbClass = registry.findClass(STATUS_BAR_STATE_CTRL_CLASS, classLoader)
        if (sbClass != null) {
            for (methodName in listOf("setState", "setIsDozing", "setDozing")) {
                for (method in registry.findAllMethodsByName(sbClass, methodName)) {
                    val alreadyHooked = registry.isHooked(method)
                    if (registry.hookProtected(
                            method,
                            "SystemUI:StatusBarStateController.$methodName/${method.parameterCount}",
                            XposedInterface.Hooker { chain ->
                                chain.thisObject?.let { statusBarStateControllerRef = WeakReference(it) }
                                val res = chain.proceed()
                                syncEnvironmentNow("sb_$methodName")
                                res
                            },
                        )
                    ) {
                        if (!alreadyHooked) {
                            hooksInstalled.incrementAndGet()
                            stateHooksInstalled.incrementAndGet()
                        }
                    }
                }
            }
        }

        val kgClass = registry.findClass(KEYGUARD_STATE_CTRL_CLASS, classLoader)
        if (kgClass != null) {
            for (method in registry.findAllMethodsByName(kgClass, "notifyKeyguardState")) {
                val alreadyHooked = registry.isHooked(method)
                if (registry.hookProtected(
                        method,
                        "SystemUI:KeyguardStateController.notifyKeyguardState/${method.parameterCount}",
                        XposedInterface.Hooker { chain ->
                            chain.thisObject?.let { ctrl ->
                                keyguardStateControllerRef = WeakReference(ctrl)
                                ensureContextFromField(ctrl, "mContext", registry)
                            }
                            val res = chain.proceed()
                            val showing = chain.args.firstOrNull() as? Boolean
                            if (showing == false) {
                                if (Looper.myLooper() == Looper.getMainLooper()) {
                                    stateMachine.onKeyguardDismissed()
                                } else {
                                    mainHandler.post { stateMachine.onKeyguardDismissed() }
                                }
                            } else {
                                syncEnvironmentNow("keyguard_state_changed")
                            }
                            res
                        },
                    )
                ) {
                    if (!alreadyHooked) {
                        hooksInstalled.incrementAndGet()
                        stateHooksInstalled.incrementAndGet()
                    }
                }
            }
        }
    }

    private fun captureLockscreenUserManager(instance: Any?, registry: HookRegistry) {
        if (instance == null) return
        lockscreenUserManagerRef = WeakReference(instance)
        ensureContextFromField(instance, "mContext", registry)
    }

    private fun ensureContextFromField(target: Any, fieldName: String, registry: HookRegistry) {
        if (appContextRef?.get() != null) return
        val ctx = registry.getFieldValue(target, fieldName) as? Context ?: return
        captureContext(ctx)
    }

    private fun ensureContextFromView(row: Any) {
        if (appContextRef?.get() != null) return
        val view = row as? View ?: return
        val ctx = runCatching { view.context }.getOrNull() ?: return
        captureContext(ctx)
    }

    private fun captureContext(ctx: Context) {
        val appCtx = runCatching { ctx.applicationContext }.getOrNull() ?: ctx
        appContextRef = WeakReference(appCtx)
        registerScreenReceiverOnce(appCtx)
    }

    private fun registerScreenReceiverOnce(ctx: Context) {
        if (!screenReceiverRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> stateMachine.onScreenOff()
                    Intent.ACTION_SCREEN_ON -> syncEnvironment("screen_on")
                    Intent.ACTION_USER_PRESENT -> stateMachine.onKeyguardDismissed()
                }
            }
        }
        runCatching {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        }.onFailure {
            runCatching { ctx.registerReceiver(receiver, filter) }
        }
    }

    private fun syncEnvironmentNow(
        reason: String,
        configOverride: ConfigSnapshot? = null,
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            syncEnvironment(reason, configOverride)
        } else {
            mainHandler.post { syncEnvironment(reason, configOverride) }
        }
    }

    private fun syncEnvironment(
        reason: String,
        configOverride: ConfigSnapshot? = null,
    ) {
        val cfg = configOverride ?: RemoteConfigClient.currentFresh()
        val env = captureEnvironment(cfg, forceHasProtected = false)
        ModuleLog.d(
            "[systemui-lockscreen] sync($reason) state=${stateMachine.currentState} " +
                "kg=${env.keyguardShowing} interactive=${env.interactive} dozing=${env.dozing} " +
                "sysFace=${env.systemFaceUnlockEnabled} hasProtected=${env.hasProtectedNotification}"
        )
        stateMachine.onEnvironmentChanged(env, cfg)
    }

    private fun captureEnvironment(
        cfg: ConfigSnapshot,
        forceHasProtected: Boolean,
    ): LockscreenRevealStateMachine.Environment {
        val reg = cachedRegistry
        val keyguardShowing = isKeyguardShowing(reg)
        val interactive = isScreenInteractive()
        val dozing = isDozing(reg)
        val sysFaceUnlock = isSystemFaceUnlockEnabled()
        val hasProtected = forceHasProtected ||
            (keyguardShowing && cfg.masterEnabled && cfg.lockscreenRevealEnabled && hasVisibleProtectedNotification(cfg, reg))

        return LockscreenRevealStateMachine.Environment(
            keyguardShowing = keyguardShowing,
            interactive = interactive,
            dozing = dozing,
            systemFaceUnlockEnabled = sysFaceUnlock,
            hasProtectedNotification = hasProtected,
        )
    }

    private fun isKeyguardShowing(registry: HookRegistry?): Boolean {
        if (registry != null) {
            val kg = keyguardStateControllerRef?.get()
            if (kg != null) {
                val showing = invokeZeroArgBool(kg, "isShowing", registry)
                    ?: (registry.getFieldValue(kg, "mShowing") as? Boolean)
                if (showing != null) return showing
            }
            val sb = statusBarStateControllerRef?.get()
            if (sb != null) {
                val state = invokeZeroArgInt(sb, "getState", registry)
                    ?: (registry.getFieldValue(sb, "mState") as? Int)
                if (state != null) {
                    return state == STATUS_BAR_STATE_KEYGUARD || state == STATUS_BAR_STATE_SHADE_LOCKED
                }
            }
            val mgr = lockscreenUserManagerRef?.get()
            if (mgr != null) {
                val mgrKg = registry.getFieldValue(mgr, "mKeyguardStateController")
                if (mgrKg != null) {
                    val showing = invokeZeroArgBool(mgrKg, "isShowing", registry)
                        ?: (registry.getFieldValue(mgrKg, "mShowing") as? Boolean)
                    if (showing != null) return showing
                }
                val state = invokeZeroArgInt(mgr, "getState", registry)
                    ?: (registry.getFieldValue(mgr, "mState") as? Int)
                if (state != null) {
                    return state == STATUS_BAR_STATE_KEYGUARD || state == STATUS_BAR_STATE_SHADE_LOCKED
                }
                val publicMode = invokeZeroArgBool(mgr, "isAnyLockscreenPublicMode", registry)
                if (publicMode != null) return publicMode
            }
        }
        // Public Android SDK fallback (immune to R8 / Android 17 SystemUI refactors)
        val ctx = appContextRef?.get()
        if (ctx != null) {
            val locked = runCatching {
                (ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked
            }.getOrNull()
            if (locked != null) return locked
        }
        return false
    }

    private fun isDozing(registry: HookRegistry?): Boolean {
        if (registry != null) {
            val sb = statusBarStateControllerRef?.get()
            if (sb != null) {
                val dozing = invokeZeroArgBool(sb, "isDozing", registry)
                    ?: (registry.getFieldValue(sb, "mIsDozing") as? Boolean)
                if (dozing != null) return dozing
            }
        }
        return false
    }

    private fun invokeZeroArgBool(target: Any, methodName: String, registry: HookRegistry): Boolean? {
        return runCatching {
            registry.findMethodByArity(target.javaClass, methodName, 0)?.invoke(target) as? Boolean
        }.getOrNull()
    }

    private fun invokeZeroArgInt(target: Any, methodName: String, registry: HookRegistry): Int? {
        return runCatching {
            (registry.findMethodByArity(target.javaClass, methodName, 0)?.invoke(target) as? Number)?.toInt()
        }.getOrNull()
    }

    private fun isScreenInteractive(): Boolean {
        val ctx = appContextRef?.get() ?: return true
        return runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive ?: true
        }.getOrDefault(true)
    }

    private fun isSystemFaceUnlockEnabled(): Boolean {
        val ctx = appContextRef?.get() ?: return false
        return runCatching {
            Settings.Secure.getInt(ctx.contentResolver, KEY_FACE_UNLOCK_KEYGUARD_ENABLED, 0) != 0
        }.getOrDefault(false)
    }

    private fun hasVisibleProtectedNotification(
        cfg: ConfigSnapshot,
        registry: HookRegistry?,
    ): Boolean {
        if (registry == null) return false

        // 1. Check attached ExpandableNotificationRow instances first (exact lockscreen visibility)
        val rowSnapshot = synchronized(trackedRows) { trackedRows.keys.toList() }
        for (row in rowSnapshot) {
            val view = row as? View ?: continue
            val attached = runCatching { view.isAttachedToWindow && view.visibility != View.GONE }.getOrDefault(false)
            if (!attached) continue
            if (isRowAppLocked(row, registry)) continue
            val carrier = resolveRowNotificationCarrier(row, registry)
            if (isEntryOngoing(carrier, registry)) continue
            val pkg = extractRowPackage(row, carrier)
            if (LockscreenRevealStateMachine.isSystemExemptPackage(pkg)) continue
            if (cfg.shouldProtectLockscreenPackage(pkg)) return true
        }

        // 2. Fallback: inspect NotifCollection via NotificationLockscreenUserManagerImpl
        val mgr = lockscreenUserManagerRef?.get() ?: return false
        val allNotifs = resolveAllNotifsFromManager(mgr, registry) ?: return false

        for (entry in allNotifs) {
            if (entry == null) continue
            if (isEntryAppLocked(entry, registry)) continue
            if (isEntryOngoing(entry, registry)) continue
            val pkg = NotificationPackageExtractor.extractFromObject(entry)
            if (LockscreenRevealStateMachine.isSystemExemptPackage(pkg)) continue
            if (cfg.shouldProtectLockscreenPackage(pkg)) return true
        }
        return false
    }

    private fun resolveAllNotifsFromManager(mgr: Any, registry: HookRegistry): Iterable<*>? {
        fun extractIterable(candidate: Any?): Iterable<*>? {
            if (candidate == null) return null
            val direct = runCatching {
                registry.findMethodByArity(candidate.javaClass, "getAllNotifs", 0)
                    ?.invoke(candidate) as? Iterable<*>
            }.getOrNull()
            if (direct != null) return direct
            val unwrapped = runCatching {
                registry.findMethodByArity(candidate.javaClass, "get", 0)?.invoke(candidate)
            }.getOrNull() ?: return null
            return runCatching {
                registry.findMethodByArity(unwrapped.javaClass, "getAllNotifs", 0)
                    ?.invoke(unwrapped) as? Iterable<*>
            }.getOrNull()
        }

        extractIterable(registry.getFieldValue(mgr, "mCommonNotifCollectionLazy"))?.let { return it }
        val fallbackFieldVal = registry.getFieldValueByPredicate(mgr) { field ->
            val t = field.type.name
            t.contains("CommonNotifCollection") ||
                t.contains("NotifPipeline") ||
                t.contains("NotifCollection") ||
                (t.contains("Lazy") && field.name.contains("Notif", ignoreCase = true))
        }
        return extractIterable(fallbackFieldVal)
    }

    /**
     * Android 16/17 (OriginOS 6/7) resilient carrier lookup on ExpandableNotificationRow:
     * supports both legacy `mEntry` (NotificationEntry) and Android 16/17 `NotificationBundleUi`
     * `mEntryAdapter` / `getEntryAdapter()` / `getEntryLegacy()` variants.
     */
    private fun resolveRowNotificationCarrier(row: Any, registry: HookRegistry): Any? {
        for (fieldName in ROW_ENTRY_FIELD_NAMES) {
            registry.getFieldValue(row, fieldName)?.let { return it }
        }
        for (methodName in ROW_ENTRY_METHOD_NAMES) {
            val res = runCatching {
                registry.findMethodByArity(row.javaClass, methodName, 0)?.invoke(row)
            }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun extractRowPackage(row: Any, carrier: Any?): String? {
        if (carrier != null) {
            NotificationPackageExtractor.extractFromObject(carrier)?.let { return it }
        }
        return NotificationPackageExtractor.extractFromObject(row)
    }

    private fun isRowAppLocked(row: Any, registry: HookRegistry): Boolean {
        val fieldVal = registry.getFieldValue(row, "mAppLocked") as? Boolean
        if (fieldVal != null) return fieldVal
        return invokeZeroArgBool(row, "isAppLocked", registry) == true
    }

    private fun isEntryOngoing(entry: Any?, registry: HookRegistry): Boolean {
        if (entry == null) return false
        // Direct check covers Android 17 EntryAdapter.isOngoing() and StatusBarNotification.isOngoing()
        if (SystemUiAonFallback.isOngoingNotificationArg(arrayOf(entry))) return true
        val sbn = registry.getFieldValue(entry, "mSbn")
            ?: runCatching { registry.findMethodByArity(entry.javaClass, "getSbn", 0)?.invoke(entry) }.getOrNull()
            ?: return false
        return SystemUiAonFallback.isOngoingNotificationArg(arrayOf(sbn))
    }

    private fun isEntryAppLocked(entry: Any?, registry: HookRegistry): Boolean {
        if (entry == null) return false
        val row = registry.getFieldValue(entry, "row")
            ?: registry.getFieldValue(entry, "mRow")
            ?: runCatching { registry.findMethodByArity(entry.javaClass, "getRow", 0)?.invoke(entry) }.getOrNull()
            ?: return false
        return isRowAppLocked(row, registry)
    }

    private fun applyLockscreenNotificationRefresh(revealed: Boolean, reason: String) {
        val reg = cachedRegistry ?: return
        val cfg = RemoteConfigClient.currentFresh()

        val instantReset = LockscreenRevealStateMachine.isInstantHideReason(revealed, reason)
        val nowUptimeMs = if (instantReset) SystemClock.uptimeMillis() else 0L

        // Refresh ONLY protected rows or rows previously overridden by us.
        val rowSnapshot = synchronized(trackedRows) { trackedRows.keys.toList() }
        val targetRows = ArrayList<Pair<Any, View>>()
        for (row in rowSnapshot) {
            val view = row as? View ?: continue
            val attached = runCatching { view.isAttachedToWindow }.getOrDefault(false)
            if (!attached) continue
            if (isRowAppLocked(row, reg)) continue

            val carrier = resolveRowNotificationCarrier(row, reg)
            val isOngoing = isEntryOngoing(carrier, reg)
            val pkg = extractRowPackage(row, carrier)
            val isProtectedNow = !isOngoing &&
                !LockscreenRevealStateMachine.isSystemExemptPackage(pkg) &&
                cfg.shouldProtectLockscreenPackage(pkg)
            val wasManaged = synchronized(managedRows) { managedRows.containsKey(row) }
            if (!isProtectedNow && !wasManaged) continue

            if (isProtectedNow) {
                managedRows[row] = true
            } else {
                managedRows.remove(row)
            }
            targetRows.add(row to view)
        }
        if (targetRows.isEmpty()) return

        if (instantReset) {
            // Security-first instant hide (screen_off / dozing / keyguard_entered):
            // Stamp animateShowingPublicTime = now so vivo's 500ms guard skips the 360ms
            // cross-fade override and snaps immediately to mPublicLayout with 0ms duration.
            val stacksToUpdate = IdentityHashMap<Any, Boolean>()
            for ((row, view) in targetRows) {
                reg.setFieldValue(row, ANIMATE_SHOWING_PUBLIC_TIME_FIELD, nowUptimeMs)
                invokeRowSetHideSensitive(row, reg, animated = false, durationMs = 0L)
                findStackScrollLayout(view, reg)?.let { stacksToUpdate[it] = true }
            }
            for (stack in stacksToUpdate.keys) {
                invokeRequestChildrenUpdate(stack, reg)
            }
            return
        }

        // Native animated reveal / re-hide path (aligns with VivoKeyguardCoordinator.setStayingKeyguard):
        // 1. Do NOT call notifyNotificationStateChanged() so NotifUiAdjustmentProvider /
        //    RowContentBindStage never rebinds views mid-transition.
        // 2. Clear animateShowingPublicTime = 0L so fast sub-500ms wake-to-reveal still enters
        //    vivo's native super.notifyHeightChanged(true) spring height expand + 360ms cross-fade.
        // 3. Call NotificationStackScrollLayout.requestChildrenUpdate() so onPreDraw drives the
        //    synchronized spring height + staggered alpha animation without frame races.
        val rowToStack = ArrayList<Pair<Any, Any?>>(targetRows.size)
        val stackHasVivoAnimField = IdentityHashMap<Any, Boolean>()
        for ((row, view) in targetRows) {
            val clearedVivoCooldown = reg.setFieldValue(row, ANIMATE_SHOWING_PUBLIC_TIME_FIELD, 0L)
            val stack = findStackScrollLayout(view, reg)
            rowToStack.add(row to stack)
            if (stack != null) {
                val prev = stackHasVivoAnimField[stack] ?: true
                stackHasVivoAnimField[stack] = prev && clearedVivoCooldown
            }
        }

        val stackUpdateSucceeded = IdentityHashMap<Any, Boolean>()
        for ((stack, hasVivoAnimField) in stackHasVivoAnimField) {
            if (!hasVivoAnimField) {
                // OriginOS 7 / AOSP fallback when animateShowingPublicTime is absent:
                // arm stack animation flags explicitly before requestChildrenUpdate().
                reg.setFieldValue(stack, "mHideSensitiveNeedsAnimation", true)
                reg.setFieldValue(stack, "mNeedViewResizeAnimation", true)
                reg.setFieldValue(stack, "mNeedsAnimation", true)
            }
            stackUpdateSucceeded[stack] = invokeRequestChildrenUpdate(stack, reg)
        }

        // Direct row fallback only for rows whose NotificationStackScrollLayout could not be updated.
        for ((row, stack) in rowToStack) {
            if (stack == null || stackUpdateSucceeded[stack] != true) {
                invokeRowSetHideSensitive(
                    row = row,
                    reg = reg,
                    animated = true,
                    durationMs = REVEAL_ANIMATION_DURATION_MS,
                )
            }
        }
    }

    private fun findStackScrollLayout(view: View, registry: HookRegistry): Any? {
        var parent: ViewParent? = runCatching { view.parent }.getOrNull()
        while (parent != null) {
            val className = parent.javaClass.name
            if (className.endsWith(STACK_SCROLL_LAYOUT_SIMPLE_NAME) ||
                registry.findMethodByArity(parent.javaClass, "requestChildrenUpdate", 0) != null
            ) {
                return parent
            }
            parent = runCatching { parent.parent }.getOrNull()
        }
        return null
    }

    private fun invokeRequestChildrenUpdate(stack: Any, registry: HookRegistry): Boolean {
        val method = registry.findMethodByArity(stack.javaClass, "requestChildrenUpdate", 0)
            ?: return false
        return runCatching {
            method.invoke(stack)
            true
        }.getOrDefault(false)
    }

    private fun invokeRowSetHideSensitive(
        row: Any,
        reg: HookRegistry,
        animated: Boolean,
        durationMs: Long,
    ) {
        runCatching {
            val setHideSensitive = reg.findMethod(
                row.javaClass,
                "setHideSensitive",
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Long::class.javaPrimitiveType!!,
                Long::class.javaPrimitiveType!!,
            )
            if (setHideSensitive != null) {
                setHideSensitive.invoke(row, false, animated, 0L, durationMs)
            } else {
                reg.findMethodByArity(row.javaClass, "setHideSensitive", 4)
                    ?.invoke(row, false, animated, 0L, durationMs)
            }
        }
    }

    private fun startVivoAonAuth(
        onResult: (faceCount: Int, result: Int) -> Unit,
        onError: (errorCode: Int) -> Unit,
    ): Boolean {
        val ctx = appContextRef?.get() ?: return false
        val cl = cachedClassLoader ?: ctx.classLoader

        return runCatching {
            val client = resolveAonClient(ctx, cl) ?: return@runCatching false
            val signal = CancellationSignal()
            activeCancelSignal.getAndSet(signal)?.let { prev ->
                runCatching { prev.cancel() }
            }

            val callbackProxy = Proxy.newProxyInstance(
                client.callbackClass.classLoader,
                arrayOf(client.callbackClass),
            ) { proxy, method, args ->
                when (method.name) {
                    "onAuthenticateResult", "onAuthentication" -> {
                        val faceCount = (args?.getOrNull(0) as? Number)?.toInt() ?: 0
                        val result = (args?.getOrNull(1) as? Number)?.toInt() ?: AonProtocol.AON_RESULT_NOT_OWNER
                        onResult(faceCount, result)
                        null
                    }
                    "onError" -> {
                        val err = (args?.getOrNull(0) as? Number)?.toInt() ?: AonProtocol.ERROR_HW_NOT_AVAILABLE
                        onError(err)
                        null
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "AntiPeepLockscreenAonCallback"
                    else -> null
                }
            }

            val userId = resolveCurrentUserId()
            callingOwnAuth.set(true)
            try {
                when (client.arityKind) {
                    AonAuthArity.SIGNAL_CALLBACK_USER ->
                        client.authMethod.invoke(client.manager, signal, callbackProxy, userId)
                    AonAuthArity.SIGNAL_CALLBACK_HANDLER_USER ->
                        client.authMethod.invoke(client.manager, signal, callbackProxy, mainHandler, userId)
                    AonAuthArity.SIGNAL_CALLBACK ->
                        client.authMethod.invoke(client.manager, signal, callbackProxy)
                }
            } finally {
                callingOwnAuth.set(false)
            }
            true
        }.onFailure { tr ->
            ModuleLog.w("[systemui-lockscreen] startVivoAonAuth failed: ${tr.message}")
        }.getOrDefault(false)
    }

    private fun cancelVivoAonAuth() {
        val signal = activeCancelSignal.getAndSet(null) ?: return
        runCatching { signal.cancel() }
    }

    private fun resolveAonClient(ctx: Context, classLoader: ClassLoader): ResolvedAonClient? {
        cachedAonClient?.let { return it }
        val reg = cachedRegistry
        val aonClass = reg?.findClassAny(VIVO_AON_MANAGER_CANDIDATES, classLoader)
            ?: VIVO_AON_MANAGER_CANDIDATES.firstNotNullOfOrNull { name ->
                runCatching { Class.forName(name, false, classLoader) }.getOrNull()
            }
        if (aonClass == null) {
            if (loggedMissingAonManager.compareAndSet(false, true)) {
                ModuleLog.w("[systemui-lockscreen] AonManager class not found in $VIVO_AON_MANAGER_CANDIDATES")
            }
            return null
        }

        val instance = runCatching {
            val getInstance = aonClass.getDeclaredMethod("getInstance", Context::class.java).apply {
                isAccessible = true
            }
            getInstance.invoke(null, ctx)
        }.getOrNull() ?: runCatching {
            aonClass.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(ctx)
        }.getOrNull() ?: return null

        val authCandidates = HookRegistry.findAllMethodsByName(aonClass, "authenticate")
        var resolved: ResolvedAonClient? = null
        for (m in authCandidates) {
            val p = m.parameterTypes
            if (p.size == 3 &&
                CancellationSignal::class.java.isAssignableFrom(p[0]) &&
                p[1].isInterface &&
                p[2] == Int::class.javaPrimitiveType
            ) {
                resolved = ResolvedAonClient(instance, m, p[1], AonAuthArity.SIGNAL_CALLBACK_USER)
                break
            }
        }
        if (resolved == null) {
            for (m in authCandidates) {
                val p = m.parameterTypes
                if (p.size == 4 &&
                    CancellationSignal::class.java.isAssignableFrom(p[0]) &&
                    p[1].isInterface &&
                    Handler::class.java.isAssignableFrom(p[2]) &&
                    p[3] == Int::class.javaPrimitiveType
                ) {
                    resolved = ResolvedAonClient(instance, m, p[1], AonAuthArity.SIGNAL_CALLBACK_HANDLER_USER)
                    break
                }
                if (p.size == 2 &&
                    CancellationSignal::class.java.isAssignableFrom(p[0]) &&
                    p[1].isInterface
                ) {
                    resolved = ResolvedAonClient(instance, m, p[1], AonAuthArity.SIGNAL_CALLBACK)
                }
            }
        }
        if (resolved == null) {
            if (loggedMissingAonManager.compareAndSet(false, true)) {
                ModuleLog.w(
                    "[systemui-lockscreen] AonManager.authenticate overload not matched on ${aonClass.name}; " +
                        "declared=${HookRegistry.describeDeclaredMethods(aonClass)}"
                )
            }
            return null
        }

        cachedAonClient = resolved
        return resolved
    }

    private fun resolveCurrentUserId(): Int {
        val reg = cachedRegistry ?: return 0
        val mgr = lockscreenUserManagerRef?.get() ?: return 0
        return (reg.getFieldValue(mgr, "mCurrentUserId") as? Int)
            ?: invokeZeroArgInt(mgr, "getCurrentUserId", reg)
            ?: 0
    }

    private val ROW_ENTRY_FIELD_NAMES = arrayOf(
        "mEntry",
        "mEntryAdapter",
        "entryAdapter",
        "mNotificationEntry",
    )

    private val ROW_ENTRY_METHOD_NAMES = arrayOf(
        "getEntryAdapter",
        "getEntryLegacy",
        "getEntry",
    )
}
