package io.github.dopoil.antipeeppro.xposed

import io.github.dopoil.antipeeppro.BuildConfig
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.hooks.BrowserHooks
import io.github.dopoil.antipeeppro.xposed.hooks.InCallUiHooks
import io.github.dopoil.antipeeppro.xposed.hooks.SafeCenterHooks
import io.github.dopoil.antipeeppro.xposed.hooks.ScopeHookHandler
import io.github.dopoil.antipeeppro.xposed.hooks.SecureHooks
import io.github.dopoil.antipeeppro.xposed.hooks.SettingsHooks
import io.github.dopoil.antipeeppro.xposed.hooks.SystemServerHooks
import io.github.dopoil.antipeeppro.xposed.hooks.SystemUiHooks
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

class HookEntry : XposedModule() {

    @Volatile
    private var processName: String = ""

    private val scopeHandlers: Map<TargetScope, ScopeHookHandler> = mapOf(
        TargetScope.SYSTEM_UI to SystemUiHooks,
        TargetScope.INCALL_UI to InCallUiHooks,
        TargetScope.SETTINGS to SettingsHooks,
        TargetScope.SAFECENTER to SafeCenterHooks,
        TargetScope.IQOO_SECURE to SecureHooks,
        TargetScope.BROWSER to BrowserHooks,
    )

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        processName = param.processName
        ModuleLog.attach(this)
        val remoteBound = RemoteConfigClient.bind(this)
        ModuleLog.i(
            "Loaded v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                "in process=${param.processName} isSystemServer=${param.isSystemServer} " +
                "remotePrefs=$remoteBound master=${RemoteConfigClient.current.masterEnabled}"
        )
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        if (!RemoteConfigClient.current.masterEnabled) {
            ModuleLog.i("Master switch disabled; skipping system_server hooks")
            return
        }
        val report = SystemServerHooks.install(this, param.classLoader, HookRegistry(this))
        ModuleLog.i("Installed ${report.summary}")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!RemoteConfigClient.bound) {
            RemoteConfigClient.rebindIfNeeded(this)
        }
        if (!param.isFirstPackage) {
            if (processName == TargetScope.SYSTEM_UI.packageName ||
                param.packageName == "com.vivo.systemuiplugin"
            ) {
                SystemUiHooks.installSupplemental(
                    this,
                    param.packageName,
                    param.classLoader,
                    HookRegistry(this),
                )
            }
            return
        }
        val scope = TargetScope.fromPackageName(param.packageName) ?: return
        val handler = scopeHandlers[scope] ?: return
        val report = handler.install(this, param.classLoader, HookRegistry(this))
        if (report.failedIds.isEmpty()) {
            ModuleLog.i("Installed ${report.summary}")
        } else {
            ModuleLog.w("Installed ${report.summary}")
        }
    }
}
