package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import io.github.dopoil.antipeeppro.xposed.RemoteConfigClient
import io.github.dopoil.antipeeppro.xposed.aon.AonProtocol
import io.github.libxposed.api.XposedInterface

/**
 * Shared feature-flag spoof for {@code vendor.vivo.hardware.aon}.
 *
 * Hooks BOTH 1-arg {@code hasSystemFeature(String)} and 2-arg {@code hasSystemFeature(String, int)}
 * on {@code android.app.ApplicationPackageManager}, because OriginOS 6 components
 * (AonProvider, InCallUI, SafeCenter, Browser) invoke the 2-arg overload as well as 1-arg.
 */
object AonFeatureHooks {
    private const val APP_PM_CLASS = "android.app.ApplicationPackageManager"

    data class InstallResult(
        val attempted: Int,
        val succeeded: Int,
        val failedIds: List<String>,
    )

    fun install(
        classLoader: ClassLoader,
        registry: HookRegistry,
        scopeTag: String,
        predicate: () -> Boolean = { RemoteConfigClient.current.masterEnabled },
    ): InstallResult {
        val pmClass = registry.findClass(APP_PM_CLASS, classLoader)
        val failed = mutableListOf<String>()
        var succeeded = 0

        val hooker = XposedInterface.Hooker { chain ->
            val feature = chain.getArg(0) as? String
            if (feature == AonProtocol.FEATURE_VIVO_AON && predicate()) {
                ModuleLog.d("[$scopeTag] hasSystemFeature(${AonProtocol.FEATURE_VIVO_AON}) -> true")
                return@Hooker true
            }
            chain.proceed()
        }

        val m1 = registry.findMethod(pmClass, "hasSystemFeature", String::class.java)
        if (registry.hookProtected(m1, "$scopeTag:hasSystemFeature(String)", hooker)) {
            succeeded++
        } else {
            failed += "$scopeTag:hasSystemFeature(String)"
        }

        val m2 = registry.findMethod(pmClass, "hasSystemFeature", String::class.java, Int::class.javaPrimitiveType!!)
        if (registry.hookProtected(m2, "$scopeTag:hasSystemFeature(String,int)", hooker)) {
            succeeded++
        } else {
            failed += "$scopeTag:hasSystemFeature(String,int)"
        }

        return InstallResult(attempted = 2, succeeded = succeeded, failedIds = failed)
    }
}
