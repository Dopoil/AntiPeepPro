package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.HookRegistry
import io.github.dopoil.antipeeppro.xposed.HookReport
import io.github.libxposed.api.XposedModule

interface ScopeHookHandler {
    val scope: TargetScope
    fun install(module: XposedModule, classLoader: ClassLoader, registry: HookRegistry): HookReport
}
