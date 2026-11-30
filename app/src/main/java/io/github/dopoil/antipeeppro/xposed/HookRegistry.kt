package io.github.dopoil.antipeeppro.xposed

import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method

data class HookReport(
    val scope: TargetScope,
    val attempted: Int,
    val succeeded: Int,
    val failedIds: List<String>,
) {
    val summary: String
        get() = if (failedIds.isEmpty()) {
            "${scope.packageName}: $succeeded/$attempted hooks"
        } else {
            "${scope.packageName}: $succeeded/$attempted hooks (failed=${failedIds.joinToString()})"
        }
}

class HookRegistry(private val module: XposedModule) {

    fun findClass(name: String, classLoader: ClassLoader?): Class<*>? {
        val loaders = listOfNotNull(classLoader, ClassLoader.getSystemClassLoader())
        for (cl in loaders) {
            val clazz = runCatching { Class.forName(name, false, cl) }.getOrNull()
            if (clazz != null) return clazz
        }
        return null
    }

    fun findMethod(clazz: Class<*>?, name: String, vararg paramTypes: Class<*>): Method? {
        var cur = clazz
        while (cur != null) {
            val method = runCatching {
                cur.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            }.getOrNull()
            if (method != null) return method
            cur = cur.superclass
        }
        return null
    }

    fun findMethodByArity(clazz: Class<*>?, name: String, arity: Int): Method? {
        var cur = clazz
        while (cur != null) {
            val match = runCatching {
                cur.declaredMethods.firstOrNull { it.name == name && it.parameterCount == arity }
                    ?.apply { isAccessible = true }
            }.getOrNull()
            if (match != null) return match
            cur = cur.superclass
        }
        return null
    }

    fun findField(clazz: Class<*>?, fieldName: String): Field? {
        var cur = clazz
        while (cur != null) {
            val field = runCatching {
                cur.getDeclaredField(fieldName).apply { isAccessible = true }
            }.getOrNull()
            if (field != null) return field
            cur = cur.superclass
        }
        return null
    }

    fun getFieldValue(target: Any?, fieldName: String): Any? {
        if (target == null) return null
        val field = findField(target.javaClass, fieldName) ?: return null
        return runCatching { field.get(target) }.getOrNull()
    }

    fun setFieldValue(target: Any?, fieldName: String, value: Any?): Boolean {
        if (target == null) return false
        val field = findField(target.javaClass, fieldName) ?: return false
        return runCatching {
            field.set(target, value)
            true
        }.getOrDefault(false)
    }

    fun hookProtected(
        executable: Executable?,
        id: String,
        hooker: XposedInterface.Hooker,
    ): Boolean {
        if (executable == null) {
            ModuleLog.w("Hook target missing: $id")
            return false
        }
        return runCatching {
            module.hook(executable)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(hooker)
            true
        }.onFailure { tr ->
            ModuleLog.e("Hook failed: $id", tr)
        }.getOrDefault(false)
    }
}
