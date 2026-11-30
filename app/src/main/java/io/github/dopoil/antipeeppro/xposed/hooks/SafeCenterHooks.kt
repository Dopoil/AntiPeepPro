package io.github.dopoil.antipeeppro.xposed.hooks

import android.annotation.SuppressLint
import android.widget.TextView
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * {@code com.vivo.safecenter} hooks:
 * 1. Spoofs {@code vendor.vivo.hardware.aon} on both 1-arg and 2-arg {@code hasSystemFeature}
 *    (used by {@code AntiPeepUtils} / {@code AntiPeepSwitchActivity} and SafeCenter search index).
 * 2. Targeted, non-leaking {@code AntiPeepSwitchActivity.initView()} hook (no global
 *    {@code TextView.setText} hook!) that appends a subtle 2D-bridge status note only when the
 *    device runs without native hardware AON HAL.
 */
object SafeCenterHooks : ScopeHookHandler {
    private const val SWITCH_ACTIVITY_CLASS = "com.vivo.safecenter.antipeep.activity.AntiPeepSwitchActivity"
    private const val AON_HAL_DESCRIPTOR = "vendor.vivo.hardware.aon.IAonSensor"
    private const val BRIDGE_NOTE_MARKER = "2D 人脸桥接"

    override val scope: TargetScope = TargetScope.SAFECENTER

    @Volatile
    private var hasDeclaredAonHal: Boolean? = null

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
            scopeTag = "safecenter",
            predicate = {
                val cfg = RemoteConfigClient.current
                cfg.masterEnabled && cfg.backendMode != AonBackendMode.NATIVE_ONLY
            },
        )
        attempted += featureRes.attempted
        succeeded += featureRes.succeeded
        failed += featureRes.failedIds

        // Targeted top description note on AntiPeepSwitchActivity only (zero global TextView hooks)
        attempted++
        val activityClass = registry.findClass(SWITCH_ACTIVITY_CLASS, classLoader)
        val initViewMethod = registry.findMethodByArity(activityClass, "initView", 0)
        if (registry.hookProtected(
                initViewMethod,
                "SafeCenter:AntiPeepSwitchActivity.initView",
                XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val cfg = RemoteConfigClient.current
                    if (!cfg.masterEnabled) return@Hooker result
                    val using2d = cfg.backendMode == AonBackendMode.FORCE_2D_FACE ||
                        (cfg.backendMode == AonBackendMode.AUTO && !isNativeAonHalDeclared())
                    if (!using2d) return@Hooker result

                    val topDes = registry.getFieldValue(chain.thisObject, "mAntiPeepTopDes") as? TextView
                        ?: return@Hooker result
                    val current = topDes.text?.toString().orEmpty()
                    if (current.isNotBlank() && !current.contains(BRIDGE_NOTE_MARKER)) {
                        topDes.text = "$current\n（当前机型已由 $BRIDGE_NOTE_MARKER 模式适配）"
                        ModuleLog.d("[safecenter] appended 2D bridge note on AntiPeepSwitchActivity")
                    }
                    result
                },
            )
        ) {
            succeeded++
        } else {
            failed += "SafeCenter:AntiPeepSwitchActivity.initView"
        }

        return HookReport(scope, attempted, succeeded, failed)
    }

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    private fun isNativeAonHalDeclared(): Boolean {
        hasDeclaredAonHal?.let { return it }
        val declared = runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val m = smClass.getDeclaredMethod("getDeclaredInstances", String::class.java).apply {
                isAccessible = true
            }
            val instances = m.invoke(null, AON_HAL_DESCRIPTOR) as? Array<*>
            instances != null && instances.isNotEmpty()
        }.getOrDefault(false)
        hasDeclaredAonHal = declared
        return declared
    }
}
