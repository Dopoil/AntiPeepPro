package io.github.dopoil.antipeeppro.xposed.hooks

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.dopoil.antipeeppro.xposed.aon.AndroidFaceAuthBackend
import io.github.dopoil.antipeeppro.xposed.aon.AonBridgeEngine
import io.github.dopoil.antipeeppro.xposed.aon.AonProtocol
import io.github.dopoil.antipeeppro.xposed.aon.BinderAonClientCallback
import io.github.dopoil.antipeeppro.xposed.aon.Camera2MultiFaceProbe
import io.github.dopoil.antipeeppro.xposed.aon.HandlerBridgeScheduler
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * {@code system_server} hooks:
 * 1. Spoofs {@code vendor.vivo.hardware.aon} on both 1-arg and 2-arg {@code hasSystemFeature}
 *    so {@code VivoBinderServiceImpl.addVivoBinderService} registers {@code vivo_aon_service}
 *    and {@code AonProvider} initializes cleanly.
 * 2. Dynamically detects whether the device actually ships native hardware AON HAL
 *    ({@code vendor.vivo.hardware.aon.IAonSensor}, e.g. vivo X Fold series) vs. no AON HAL
 *    (most vivo/iQOO slab phones) and routes authentication according to [AonBackendMode]:
 *    - AUTO (default): native AON HAL pass-through when present; unified 2D FaceManager bridge otherwise.
 *    - FORCE_2D_FACE: always use unified 2D FaceManager bridge.
 *    - NATIVE_ONLY: never intercept AonService authentication.
 * 3. Safely stubs non-auth HAL calls (enroll/remove/sendCommand/gaze/gesture/preview) when
 *    routing via 2D bridge so {@code VivoFaceServiceImpl} 2D face enrollment/removal never
 *    hits a missing HAL.
 */
object SystemServerHooks : ScopeHookHandler {
    private const val AON_SERVICE_CLASS = "com.android.server.biometrics.sensors.aon.AonService"
    private const val AON_HAL_DESCRIPTOR = "vendor.vivo.hardware.aon.IAonSensor"

    override val scope: TargetScope = TargetScope.SYSTEM

    private enum class HardwareHalState {
        UNKNOWN,
        PRESENT,
        ABSENT,
    }

    @Volatile
    private var engine: AonBridgeEngine? = null

    @Volatile
    private var halState: HardwareHalState = HardwareHalState.UNKNOWN

    @Volatile
    private var loggedProbeSummary: Boolean = false

    @Volatile
    private var cachedRegistry: HookRegistry? = null

    private val engineLock = Any()

    private val safeNoOpStubs: List<Pair<String, Int>> = listOf(
        "enroll" to 4,
        "cancelAonEnroll" to 2,
        "remove" to 5,
        "sendCommand" to 4,
        "sendHandle" to 1,
        "setActiveUser" to 1,
        "startGazeDetect" to 3,
        "cancelGazeDetect" to 1,
        "recognizeGesture" to 4,
        "stopRecognizeGesture" to 1,
        "startPreview" to 3,
        "cancelPreview" to 1,
    )

    override fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        registry: HookRegistry,
    ): HookReport {
        cachedRegistry = registry
        var attempted = 0
        var succeeded = 0
        val failed = mutableListOf<String>()

        // 1. Spoof vendor.vivo.hardware.aon on 1-arg and 2-arg hasSystemFeature
        val featureResult = AonFeatureHooks.install(
            classLoader = classLoader,
            registry = registry,
            scopeTag = "system_server",
            predicate = {
                val cfg = RemoteConfigClient.current
                cfg.masterEnabled && cfg.backendMode != AonBackendMode.NATIVE_ONLY
            },
        )
        attempted += featureResult.attempted
        succeeded += featureResult.succeeded
        failed += featureResult.failedIds

        // 2. Hook vivo AonService in vivo-services.jar
        val aonServiceClass = registry.findClass(AON_SERVICE_CLASS, classLoader)
        if (aonServiceClass == null) {
            ModuleLog.w("AonService class not found in system_server: $AON_SERVICE_CLASS")
            failed += "AonService:class_missing"
            return HookReport(scope, attempted + 1, succeeded, failed)
        }

        // isHardwareDetected()
        attempted++
        val isHwMethod = registry.findMethodByArity(aonServiceClass, "isHardwareDetected", 0)
        if (registry.hookProtected(isHwMethod, "AonService:isHardwareDetected", XposedInterface.Hooker { chain ->
                if (!shouldUse2dBridge(chain.thisObject)) {
                    return@Hooker chain.proceed()
                }
                true
            })) {
            succeeded++
        } else {
            failed += "AonService:isHardwareDetected"
        }

        // hasEnrolledFaces(int userId)
        attempted++
        val hasFacesMethod = registry.findMethodByArity(aonServiceClass, "hasEnrolledFaces", 1)
        if (registry.hookProtected(hasFacesMethod, "AonService:hasEnrolledFaces", XposedInterface.Hooker { chain ->
                if (!shouldUse2dBridge(chain.thisObject)) {
                    return@Hooker chain.proceed()
                }
                val userId = (chain.getArg(0) as? Int) ?: 0
                val bridge = ensureEngine(chain.thisObject) ?: return@Hooker chain.proceed()
                bridge.hasEnrolledFaces(userId)
            })) {
            succeeded++
        } else {
            failed += "AonService:hasEnrolledFaces"
        }

        // aonAuthenticate(IBinder token, IAonServiceCallback callback, int userId, String opPackageName)
        attempted++
        val authMethod = registry.findMethodByArity(aonServiceClass, "aonAuthenticate", 4)
        if (registry.hookProtected(authMethod, "AonService:aonAuthenticate", XposedInterface.Hooker { chain ->
                if (!shouldUse2dBridge(chain.thisObject)) {
                    return@Hooker chain.proceed()
                }
                val token = chain.getArg(0) as? IBinder ?: return@Hooker null
                val rawCallback = chain.getArg(1) ?: return@Hooker null
                val userId = (chain.getArg(2) as? Int) ?: 0
                val opPackageName = chain.getArg(3) as? String

                val clientCallback = BinderAonClientCallback(token, rawCallback)
                val bridge = ensureEngine(chain.thisObject)
                if (bridge == null) {
                    ModuleLog.w("AonBridgeEngine unavailable (missing AonService.mContext)")
                    clientCallback.onError(AonProtocol.ERROR_HW_NOT_AVAILABLE, AonProtocol.AON_WORK_FACE)
                    return@Hooker null
                }

                bridge.startSession(token, clientCallback, userId, opPackageName)
                null
            })) {
            succeeded++
        } else {
            failed += "AonService:aonAuthenticate"
        }

        // cancelAonAuthenticate(IBinder token, String opPackageName)
        attempted++
        val cancelAuthMethod = registry.findMethodByArity(aonServiceClass, "cancelAonAuthenticate", 2)
        if (registry.hookProtected(cancelAuthMethod, "AonService:cancelAonAuthenticate", XposedInterface.Hooker { chain ->
                if (!shouldUse2dBridge(chain.thisObject)) {
                    return@Hooker chain.proceed()
                }
                val token = chain.getArg(0) as? IBinder ?: return@Hooker null
                val opPackageName = chain.getArg(1) as? String
                engine?.cancelSession(token, opPackageName)
                null
            })) {
            succeeded++
        } else {
            failed += "AonService:cancelAonAuthenticate"
        }

        // 3. Safe no-op stubs for non-auth HAL calls when hardware AON HAL is absent
        val noOpHooker = XposedInterface.Hooker { chain ->
            if (!shouldStubNonAuthHal(chain.thisObject)) {
                return@Hooker chain.proceed()
            }
            ModuleLog.d("AonService stubbed no-op: ${chain.executable.name}")
            null
        }

        for ((methodName, arity) in safeNoOpStubs) {
            attempted++
            val method = registry.findMethodByArity(aonServiceClass, methodName, arity)
            val id = "AonService:$methodName/$arity"
            if (registry.hookProtected(method, id, noOpHooker)) {
                succeeded++
            } else {
                failed += id
            }
        }

        return HookReport(
            scope = scope,
            attempted = attempted,
            succeeded = succeeded,
            failedIds = failed,
        )
    }

    /**
     * Decides whether AON face authentication should be handled by our 2D FaceManager bridge
     * versus passed through to native hardware AON.
     */
    private fun shouldUse2dBridge(aonService: Any?): Boolean {
        val cfg = RemoteConfigClient.current
        if (!cfg.masterEnabled) return false
        return when (cfg.backendMode) {
            AonBackendMode.FORCE_2D_FACE -> true
            AonBackendMode.NATIVE_ONLY -> false
            AonBackendMode.AUTO -> probeHardwareAonHal(aonService) != HardwareHalState.PRESENT
        }
    }

    /**
     * Non-auth AON HAL calls (enroll/remove/sendCommand/gaze/gesture/preview) should be safely
     * stubbed whenever no real hardware AON HAL exists, even if the user later toggles master off,
     * so VivoFaceServiceImpl never hits a missing HAL on slab phones.
     */
    private fun shouldStubNonAuthHal(aonService: Any?): Boolean {
        return probeHardwareAonHal(aonService) != HardwareHalState.PRESENT
    }

    /**
     * Race-free dynamic AON hardware probe:
     * 1. Queries {@code ServiceManager.getDeclaredInstances("vendor.vivo.hardware.aon.IAonSensor")}.
     *    If empty, the device's VINTF manifest permanently lacks an AON HAL (most vivo slab phones)
     *    -> caches [HardwareHalState.ABSENT].
     * 2. If declared (e.g. vivo X Fold series), queries unhooked {@code AonProvider.isHardwareDetected()}.
     *    If true -> caches [HardwareHalState.PRESENT]. If false (e.g. HAL still starting), stays
     *    [HardwareHalState.UNKNOWN] and re-checks on the next call instead of permanently misclassifying.
     */
    private fun probeHardwareAonHal(aonService: Any?): HardwareHalState {
        val cached = halState
        if (cached != HardwareHalState.UNKNOWN) return cached

        val reg = cachedRegistry ?: return HardwareHalState.ABSENT
        val identity = Binder.clearCallingIdentity()
        return try {
            val declaredInstances = queryDeclaredAonHalInstances()
            val providerPresent = if (aonService != null) {
                runCatching {
                    val provider = reg.getFieldValue(aonService, "mAonProvider") ?: return@runCatching false
                    val method = reg.findMethodByArity(provider.javaClass, "isHardwareDetected", 0)
                        ?: return@runCatching false
                    (method.invoke(provider) as? Boolean) == true
                }.getOrDefault(false)
            } else {
                false
            }

            val resolved = when {
                providerPresent -> {
                    halState = HardwareHalState.PRESENT
                    HardwareHalState.PRESENT
                }
                declaredInstances != null && declaredInstances.isEmpty() -> {
                    halState = HardwareHalState.ABSENT
                    HardwareHalState.ABSENT
                }
                declaredInstances == null -> {
                    // ServiceManager reflection unavailable; trust AonProvider result.
                    halState = HardwareHalState.ABSENT
                    HardwareHalState.ABSENT
                }
                else -> {
                    // Declared in VINTF but checkService currently false (early boot or disabled SKU).
                    HardwareHalState.UNKNOWN
                }
            }

            if (!loggedProbeSummary) {
                loggedProbeSummary = true
                val deviceType = readSystemProp("ro.vivo.device.type", "unknown")
                ModuleLog.i(
                    "Hardware AON probe: model=${Build.MODEL} deviceType=$deviceType " +
                        "declaredHal=${declaredInstances?.size ?: -1} providerDetected=$providerPresent " +
                        "state=$resolved mode=${RemoteConfigClient.current.backendMode.wireValue}"
                )
            }
            resolved
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun queryDeclaredAonHalInstances(): Array<String>? {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val method = smClass.getDeclaredMethod("getDeclaredInstances", String::class.java).apply {
                isAccessible = true
            }
            @Suppress("UNCHECKED_CAST")
            (method.invoke(null, AON_HAL_DESCRIPTOR) as? Array<String>) ?: emptyArray()
        }.getOrNull()
    }

    private fun readSystemProp(key: String, defaultValue: String): String {
        return runCatching {
            val spClass = Class.forName("android.os.SystemProperties")
            val method = spClass.getDeclaredMethod("get", String::class.java, String::class.java)
            (method.invoke(null, key, defaultValue) as? String)?.ifBlank { defaultValue } ?: defaultValue
        }.getOrDefault(defaultValue)
    }

    private fun ensureEngine(aonService: Any?): AonBridgeEngine? {
        engine?.let { return it }
        if (aonService == null) return null
        val reg = cachedRegistry ?: return null
        val context = reg.getFieldValue(aonService, "mContext") as? Context ?: return null

        synchronized(engineLock) {
            engine?.let { return it }
            val thread = HandlerThread("AntiPeepAonBridge", Process.THREAD_PRIORITY_BACKGROUND).apply {
                isDaemon = true
                start()
            }
            val handler = Handler(thread.looper)
            val backend = AndroidFaceAuthBackend(context, handler)
            val multiFaceProbe = Camera2MultiFaceProbe(context, handler)
            val scheduler = HandlerBridgeScheduler(handler)
            val created = AonBridgeEngine(
                backend = backend,
                scheduler = scheduler,
                configProvider = { RemoteConfigClient.currentFresh() },
                multiFaceProbe = multiFaceProbe,
            )
            RemoteConfigClient.addListener { updated ->
                created.onConfigChanged(updated)
            }
            engine = created
            ModuleLog.i("AonBridgeEngine initialized inside system_server")
            return created
        }
    }
}
