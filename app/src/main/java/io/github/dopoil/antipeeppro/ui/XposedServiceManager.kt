package io.github.dopoil.antipeeppro.ui

import android.content.Context
import android.content.SharedPreferences
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Immutable
import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.config.LockscreenRevealMode
import io.github.dopoil.antipeeppro.config.MultiFaceStrategy
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class DeviceDiagnostics(
    val model: String = Build.MODEL.orEmpty(),
    val androidRelease: String = Build.VERSION.RELEASE.orEmpty(),
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val vivoDeviceType: String = "unknown",
    val vivoAonServiceOnline: Boolean? = null,
    val nativeAonHalDeclared: Boolean = false,
    val frontCameraFaceDetectSupported: Boolean = false,
    val frontCameraMaxFaceCount: Int = 0,
    val systemFaceUnlockEnabled: Boolean = false,
) {
    fun effectiveBackendLabel(mode: AonBackendMode): String {
        return when (mode) {
            AonBackendMode.AUTO -> if (nativeAonHalDeclared) {
                "自动适配 · 原生 AON 硬件"
            } else {
                "自动适配 · 2D 人脸桥接"
            }
            AonBackendMode.FORCE_2D_FACE -> "强制 2D 人脸桥接"
            AonBackendMode.NATIVE_ONLY -> "仅原生 AON 硬件"
        }
    }
}

enum class TuningPreset(
    val label: String,
    val recheckMs: Int,
    val backoffMaxMs: Int,
    val hideGraceMs: Int,
    val initialTimeoutMs: Int,
) {
    FAST("疾速响应", 300, 600, 700, 1600),
    BALANCED("均衡推荐", 600, 1000, 1200, 2500),
    BATTERY("省电舒缓", 1000, 1800, 1600, 3000),
}

@Immutable
data class ServiceUiState(
    val connected: Boolean = false,
    val frameworkName: String = "",
    val frameworkVersion: String = "",
    val apiVersion: Int = 0,
    val supportsRemotePrefs: Boolean = false,
    val enabledScopes: Set<String> = emptySet(),
    val runningTargetProcesses: Set<String> = emptySet(),
    val config: ConfigSnapshot = ConfigSnapshot(),
    val diagnostics: DeviceDiagnostics = DeviceDiagnostics(),
    val statusMessage: String? = null,
) {
    val missingScopes: List<String>
        get() = TargetScope.ALL_PACKAGE_NAMES.filter { it !in enabledScopes }

    val canEditRemotePrefs: Boolean
        get() = connected && supportsRemotePrefs

    val runningScopeCount: Int
        get() = TargetScope.entries.count { isScopeRunning(it) }

    fun isScopeRunning(scope: TargetScope): Boolean {
        return when (scope) {
            TargetScope.SYSTEM ->
                "system" in runningTargetProcesses ||
                    "android" in runningTargetProcesses ||
                    "system_server" in runningTargetProcesses
            else -> scope.packageName in runningTargetProcesses
        }
    }

    fun buildDiagnosticText(): String {
        val cfg = config
        val diag = diagnostics
        return buildString {
            appendLine("=== AntiPeepPro 诊断报告 ===")
            appendLine("设备型号: ${diag.model} (deviceType=${diag.vivoDeviceType})")
            appendLine("系统版本: Android ${diag.androidRelease} (SDK ${diag.sdkInt})")
            appendLine("LSPosed: ${if (connected) "$frameworkName $frameworkVersion (API $apiVersion)" else "未连接"}")
            appendLine("RemotePreferences: ${if (supportsRemotePrefs) "已就绪" else "不可用"}")
            val svcStatus = when (diag.vivoAonServiceOnline) {
                true -> "已注册"
                false -> "未找到（需启用系统框架并软重启）"
                null -> "应用沙盒受限（以系统框架运行状态为准）"
            }
            appendLine("vivo_aon_service: $svcStatus")
            appendLine("原生 AON HAL 声明: ${if (diag.nativeAonHalDeclared) "存在" else "无（直板机）"}")
            appendLine(
                "前摄 ISP 硬件人脸检测: ${if (diag.frontCameraFaceDetectSupported) "支持 (maxFaceCount=${diag.frontCameraMaxFaceCount})" else "不支持"}"
            )
            appendLine("后端模式: ${cfg.backendMode.wireValue} (${diag.effectiveBackendLabel(cfg.backendMode)})")
            appendLine("多人脸防偷窥 (ISP + YuNet AI): enabled=${cfg.multiFaceEnabled}, strategy=${cfg.multiFaceStrategy.wireValue}")
            appendLine("锁屏注视展开: enabled=${cfg.lockscreenRevealEnabled}, mode=${cfg.lockscreenRevealMode.wireValue}, sysFaceUnlock=${diag.systemFaceUnlockEnabled}")
            appendLine("模块开关: master=${cfg.masterEnabled}, headsUp=${cfg.headsUpEnabled}, headsCall=${cfg.headsCallEnabled}, browser=${cfg.browserEnabled}")
            appendLine("应用过滤: mode=${cfg.appFilterMode.wireValue}, count=${cfg.filteredPackages.size}")
            appendLine("桥接参数: recheck=${cfg.recheckIntervalMs}ms, backoffMax=${cfg.backoffMaxMs}ms, hideGrace=${cfg.hideGraceMs}ms, initTimeout=${cfg.initialTimeoutMs}ms")
            appendLine("作用域状态 (${enabledScopes.size}/${TargetScope.entries.size}, 运行中 $runningScopeCount):")
            for (scope in TargetScope.entries) {
                val st = when {
                    isScopeRunning(scope) -> "运行中"
                    scope.packageName in enabledScopes -> "已勾选"
                    else -> "未勾选"
                }
                appendLine("  - ${scope.packageName}: $st")
            }
        }
    }
}

object XposedServiceManager {
    private const val AON_SERVICE_NAME = "vivo_aon_service"

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(ServiceUiState())
    val state: StateFlow<ServiceUiState> = _state.asStateFlow()

    @Volatile
    private var serviceRef: XposedService? = null

    @Volatile
    private var prefsRef: SharedPreferences? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var registered = false

    fun ensureRegistered(context: Context) {
        appContext = context.applicationContext
        refreshDiagnosticsAsync()
        if (registered) return
        synchronized(this) {
            if (registered) return
            registered = true
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(service: XposedService) {
                    serviceRef = service
                    ioScope.launch {
                        val prefs = runCatching {
                            service.getRemotePreferences(AntiPeepConfig.PREFS_GROUP)
                        }.getOrNull()
                        prefsRef = prefs
                        syncFromServiceOnIo(service, prefs)
                    }
                }

                override fun onServiceDied(service: XposedService) {
                    if (serviceRef === service) {
                        serviceRef = null
                        prefsRef = null
                        ioScope.launch {
                            val diag = collectDiagnostics(appContext)
                            _state.value = ServiceUiState(connected = false, diagnostics = diag)
                        }
                    }
                }
            })
        }
    }

    fun refresh() {
        ioScope.launch {
            val service = serviceRef
            if (service == null) {
                val diag = collectDiagnostics(appContext)
                _state.update { it.copy(diagnostics = diag) }
                return@launch
            }
            val prefs = prefsRef ?: runCatching {
                service.getRemotePreferences(AntiPeepConfig.PREFS_GROUP)
            }.getOrNull()?.also { prefsRef = it }
            syncFromServiceOnIo(service, prefs)
        }
    }

    private fun refreshDiagnosticsAsync() {
        ioScope.launch {
            val diag = collectDiagnostics(appContext)
            _state.update { it.copy(diagnostics = diag) }
        }
    }

    fun updateBool(key: String, value: Boolean) {
        updateOptimisticAndPersist(
            transform = { cfg ->
                when (key) {
                    AntiPeepConfig.KEY_MASTER_ENABLED -> cfg.copy(masterEnabled = value)
                    AntiPeepConfig.KEY_HEADS_UP_ENABLED -> cfg.copy(headsUpEnabled = value)
                    AntiPeepConfig.KEY_HEADS_CALL_ENABLED -> cfg.copy(headsCallEnabled = value)
                    AntiPeepConfig.KEY_BROWSER_ENABLED -> cfg.copy(browserEnabled = value)
                    AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_ENABLED -> cfg.copy(lockscreenRevealEnabled = value)
                    AntiPeepConfig.KEY_MULTI_FACE_ENABLED -> cfg.copy(multiFaceEnabled = value)
                    AntiPeepConfig.KEY_DEBUG_LOG -> cfg.copy(debugLog = value)
                    else -> cfg
                }
            },
            persist = { putBoolean(key, value) },
        )
    }

    fun updateInt(key: String, value: Int) {
        updateOptimisticAndPersist(
            transform = { cfg ->
                when (key) {
                    AntiPeepConfig.KEY_RECHECK_INTERVAL_MS -> cfg.copy(
                        recheckIntervalMs = value,
                        backoffMaxMs = maxOf(cfg.backoffMaxMs, value),
                    )
                    AntiPeepConfig.KEY_BACKOFF_MAX_MS -> cfg.copy(
                        backoffMaxMs = maxOf(value, cfg.recheckIntervalMs),
                    )
                    AntiPeepConfig.KEY_HIDE_GRACE_MS -> cfg.copy(hideGraceMs = value)
                    AntiPeepConfig.KEY_INITIAL_TIMEOUT_MS -> cfg.copy(initialTimeoutMs = value)
                    else -> cfg
                }
            },
            persist = {
                putInt(key, value)
                if (key == AntiPeepConfig.KEY_RECHECK_INTERVAL_MS) {
                    val curBackoff = _state.value.config.backoffMaxMs
                    if (curBackoff < value) {
                        putInt(AntiPeepConfig.KEY_BACKOFF_MAX_MS, value)
                    }
                }
            },
        )
    }

    fun updateBackendMode(mode: AonBackendMode) {
        updateOptimisticAndPersist(
            transform = { it.copy(backendMode = mode) },
            persist = { putString(AntiPeepConfig.KEY_BACKEND_MODE, mode.wireValue) },
        )
    }

    fun updateMultiFaceStrategy(strategy: MultiFaceStrategy) {
        updateOptimisticAndPersist(
            transform = { it.copy(multiFaceStrategy = strategy) },
            persist = { putString(AntiPeepConfig.KEY_MULTI_FACE_STRATEGY, strategy.wireValue) },
        )
    }

    fun updateLockscreenRevealMode(mode: LockscreenRevealMode) {
        updateOptimisticAndPersist(
            transform = { it.copy(lockscreenRevealMode = mode) },
            persist = { putString(AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_MODE, mode.wireValue) },
        )
    }

    fun updateAppFilterMode(mode: AppFilterMode) {
        val currentPkgs = _state.value.config.filteredPackages
        updateOptimisticAndPersist(
            transform = { it.copy(appFilterMode = mode) },
            persist = {
                putString(AntiPeepConfig.KEY_APP_FILTER_MODE, mode.wireValue)
                putString(
                    AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV,
                    AntiPeepConfig.encodePackageListCsv(currentPkgs),
                )
                remove(AntiPeepConfig.KEY_FILTERED_PACKAGES_LEGACY)
            },
        )
    }

    fun updateFilteredPackages(packages: Set<String>) {
        val cleaned = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val encoded = AntiPeepConfig.encodePackageListCsv(cleaned)
        updateOptimisticAndPersist(
            transform = { it.copy(filteredPackages = cleaned) },
            persist = {
                putString(AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV, encoded)
                remove(AntiPeepConfig.KEY_FILTERED_PACKAGES_LEGACY)
            },
        )
    }

    fun toggleFilteredPackage(packageName: String) {
        val current = _state.value.config.filteredPackages
        val next = if (packageName in current) current - packageName else current + packageName
        updateFilteredPackages(next)
    }

    fun applyPreset(preset: TuningPreset) {
        updateOptimisticAndPersist(
            successMessage = "已应用「${preset.label}」桥接参数",
            transform = {
                it.copy(
                    recheckIntervalMs = preset.recheckMs,
                    backoffMaxMs = preset.backoffMaxMs,
                    hideGraceMs = preset.hideGraceMs,
                    initialTimeoutMs = preset.initialTimeoutMs,
                )
            },
            persist = {
                putInt(AntiPeepConfig.KEY_RECHECK_INTERVAL_MS, preset.recheckMs)
                putInt(AntiPeepConfig.KEY_BACKOFF_MAX_MS, preset.backoffMaxMs)
                putInt(AntiPeepConfig.KEY_HIDE_GRACE_MS, preset.hideGraceMs)
                putInt(AntiPeepConfig.KEY_INITIAL_TIMEOUT_MS, preset.initialTimeoutMs)
            },
        )
    }

    fun resetDefaults() {
        updateOptimisticAndPersist(
            successMessage = "已恢复默认配置",
            transform = { ConfigSnapshot() },
            persist = {
                clear()
                putBoolean(AntiPeepConfig.KEY_MASTER_ENABLED, AntiPeepConfig.DEFAULT_MASTER_ENABLED)
                putString(AntiPeepConfig.KEY_BACKEND_MODE, AonBackendMode.AUTO.wireValue)
                putBoolean(AntiPeepConfig.KEY_HEADS_UP_ENABLED, AntiPeepConfig.DEFAULT_HEADS_UP_ENABLED)
                putBoolean(AntiPeepConfig.KEY_HEADS_CALL_ENABLED, AntiPeepConfig.DEFAULT_HEADS_CALL_ENABLED)
                putBoolean(AntiPeepConfig.KEY_BROWSER_ENABLED, AntiPeepConfig.DEFAULT_BROWSER_ENABLED)
                putBoolean(AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_ENABLED, AntiPeepConfig.DEFAULT_LOCKSCREEN_REVEAL_ENABLED)
                putString(AntiPeepConfig.KEY_LOCKSCREEN_REVEAL_MODE, LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF.wireValue)
                putInt(AntiPeepConfig.KEY_RECHECK_INTERVAL_MS, AntiPeepConfig.DEFAULT_RECHECK_INTERVAL_MS)
                putInt(AntiPeepConfig.KEY_BACKOFF_MAX_MS, AntiPeepConfig.DEFAULT_BACKOFF_MAX_MS)
                putInt(AntiPeepConfig.KEY_HIDE_GRACE_MS, AntiPeepConfig.DEFAULT_HIDE_GRACE_MS)
                putInt(AntiPeepConfig.KEY_INITIAL_TIMEOUT_MS, AntiPeepConfig.DEFAULT_INITIAL_TIMEOUT_MS)
                putString(AntiPeepConfig.KEY_APP_FILTER_MODE, AppFilterMode.ALL.wireValue)
                putString(AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV, "")
                remove(AntiPeepConfig.KEY_FILTERED_PACKAGES_LEGACY)
                putBoolean(AntiPeepConfig.KEY_MULTI_FACE_ENABLED, AntiPeepConfig.DEFAULT_MULTI_FACE_ENABLED)
                putString(AntiPeepConfig.KEY_MULTI_FACE_STRATEGY, MultiFaceStrategy.STRICT.wireValue)
                putBoolean(AntiPeepConfig.KEY_DEBUG_LOG, AntiPeepConfig.DEFAULT_DEBUG_LOG)
            },
        )
    }

    fun postMessage(message: String) {
        _state.update { it.copy(statusMessage = message) }
    }

    fun requestMissingScopes() {
        val service = serviceRef ?: return
        val missing = _state.value.missingScopes
        if (missing.isEmpty()) return

        runCatching {
            service.requestScope(missing, object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: MutableList<String>) {
                    refresh()
                    _state.update {
                        it.copy(statusMessage = "已申请作用域权限，请确认生效后软重启或重启目标应用")
                    }
                }

                override fun onScopeRequestFailed(message: String) {
                    refresh()
                    _state.update {
                        it.copy(statusMessage = "作用域申请未通过: ${message.ifBlank { "用户取消或框架拒绝" }}")
                    }
                }
            })
        }.onFailure { tr ->
            _state.update { it.copy(statusMessage = "请求作用域失败: ${tr.message}") }
        }
    }

    fun clearStatusMessage() {
        _state.update { it.copy(statusMessage = null) }
    }

    private fun updateOptimisticAndPersist(
        successMessage: String? = null,
        transform: (ConfigSnapshot) -> ConfigSnapshot,
        persist: SharedPreferences.Editor.() -> Unit,
    ) {
        val prefs = prefsRef
        if (prefs == null) {
            _state.update { it.copy(statusMessage = "请先在 LSPosed 中启用本模块后再修改远程配置") }
            return
        }
        // Optimistic immediate UI update for locked 120Hz responsiveness; persist IPC off main thread.
        _state.update {
            it.copy(
                config = transform(it.config),
                statusMessage = successMessage,
            )
        }
        ioScope.launch {
            runCatching {
                val ok = prefs.edit().apply(persist).commit()
                if (!ok) {
                    error("RemotePreferences.commit() 返回 false")
                }
            }.onFailure { tr ->
                _state.update {
                    it.copy(
                        config = AntiPeepConfig.from(prefs),
                        statusMessage = "配置写入失败: ${tr.message}",
                    )
                }
            }
        }
    }

    private fun syncFromServiceOnIo(service: XposedService, prefs: SharedPreferences?) {
        val apiVersion = runCatching { service.apiVersion }.getOrDefault(0)
        val frameworkName = runCatching { service.frameworkName.orEmpty() }.getOrDefault("")
        val frameworkVersion = runCatching { service.frameworkVersion.orEmpty() }.getOrDefault("")
        val props = runCatching { service.frameworkProperties }.getOrDefault(0L)
        val scopes = runCatching { service.scope?.toSet().orEmpty() }.getOrDefault(emptySet())

        val running = if (apiVersion >= XposedService.API_102) {
            runCatching {
                service.runningTargets
                    ?.filter { it.state != HookedTarget.State.FAILED }
                    ?.mapNotNull { it.processName }
                    ?.toSet()
                    .orEmpty()
            }.getOrDefault(emptySet())
        } else {
            emptySet()
        }

        val config = AntiPeepConfig.from(prefs)
        val diagnostics = collectDiagnostics(appContext)

        _state.update { current ->
            ServiceUiState(
                connected = true,
                frameworkName = frameworkName,
                frameworkVersion = frameworkVersion,
                apiVersion = apiVersion,
                supportsRemotePrefs = prefs != null || (props and XposedService.PROP_CAP_REMOTE) != 0L,
                enabledScopes = scopes,
                runningTargetProcesses = running,
                config = config,
                diagnostics = diagnostics,
                statusMessage = current.statusMessage,
            )
        }
    }

    private fun collectDiagnostics(context: Context?): DeviceDiagnostics {
        val vivoDeviceType = runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            val get = sp.getDeclaredMethod("get", String::class.java, String::class.java)
            (get.invoke(null, "ro.vivo.device.type", "phone") as? String)?.ifBlank { "phone" } ?: "phone"
        }.getOrDefault("phone")

        val serviceOnline: Boolean? = runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val check = sm.getDeclaredMethod("checkService", String::class.java).apply { isAccessible = true }
            check.invoke(null, AON_SERVICE_NAME) != null
        }.getOrNull()

        // Our own UI app is outside the Xposed hook scope, so PackageManager.hasSystemFeature
        // reports the genuine, unspoofed hardware AON capability via public Android API.
        val halDeclared = runCatching {
            context?.packageManager?.hasSystemFeature("vendor.vivo.hardware.aon") == true
        }.getOrDefault(false)

        val (frontFaceSupported, frontMaxFaces) = probeFrontCameraFaceDetect(context)
        val systemFaceUnlock = runCatching {
            context?.let {
                Settings.Secure.getInt(it.contentResolver, "face_unlock_keyguard_enabled", 0) != 0
            } ?: false
        }.getOrDefault(false)

        return DeviceDiagnostics(
            model = Build.MODEL.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            vivoDeviceType = vivoDeviceType,
            vivoAonServiceOnline = serviceOnline,
            nativeAonHalDeclared = halDeclared,
            frontCameraFaceDetectSupported = frontFaceSupported,
            frontCameraMaxFaceCount = frontMaxFaces,
            systemFaceUnlockEnabled = systemFaceUnlock,
        )
    }

    private fun probeFrontCameraFaceDetect(context: Context?): Pair<Boolean, Int> {
        if (context == null) return false to 0
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return@runCatching false to 0
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_FRONT) continue
                val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                    ?: IntArray(0)
                val maxFaces = chars.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0
                val supportsHw = modes.any {
                    it == CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE ||
                        it == CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
                }
                if (supportsHw && maxFaces >= 2) {
                    return@runCatching true to maxFaces
                }
            }
            false to 0
        }.getOrDefault(false to 0)
    }
}
