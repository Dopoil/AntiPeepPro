package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.xposed.aon.AonProtocol
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin helper utilities for the Layer 3 SystemUI framework AON fallback gate and
 * Layer 4 diagnostic stack probes.
 */
object SystemUiAonFallback {
    private class MethodSlot(val method: Method?)

    private val authMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val ongoingMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()

    private val IGNORED_STACK_PREFIXES = arrayOf(
        "io.github.dopoil.antipeeppro.",
        "io.github.libxposed.",
        "java.",
        "javax.",
        "kotlin.",
        "kotlinx.",
        "dalvik.",
        "sun.",
        "jdk.",
        "android.os.Binder",
        "LSPHooker",
        "de.robv.",
        "org.lsposed.",
    )

    fun findAonCallbackArg(args: Array<out Any?>?): Any? {
        if (args.isNullOrEmpty()) return null
        val standard = args.getOrNull(1)
        if (standard != null && resolveAuthMethod(standard.javaClass) != null) {
            return standard
        }
        for (arg in args) {
            if (arg == null) continue
            if (resolveAuthMethod(arg.javaClass) != null) {
                return arg
            }
        }
        return null
    }

    fun deliverVerifiedResult(rawCallback: Any): Boolean {
        val method = resolveAuthMethod(rawCallback.javaClass) ?: return false
        return runCatching {
            method.invoke(rawCallback, 1, AonProtocol.AON_RESULT_VERIFIED, 0)
            true
        }.getOrDefault(false)
    }

    fun isOngoingNotificationArg(args: Array<out Any?>?): Boolean {
        if (args.isNullOrEmpty()) return false
        for (arg in args) {
            if (arg == null || arg is CharSequence || arg is Number || arg is Boolean) continue
            val method = resolveOngoingMethod(arg.javaClass) ?: continue
            val ongoing = runCatching { method.invoke(arg) as? Boolean }.getOrNull()
            if (ongoing == true) return true
        }
        return false
    }

    fun formatCallerStack(
        stackTrace: Array<StackTraceElement>,
        maxFrames: Int = 8,
    ): String {
        if (maxFrames <= 0 || stackTrace.isEmpty()) return "<empty>"
        val frames = stackTrace.asSequence()
            .filter { element ->
                val cls = element.className
                IGNORED_STACK_PREFIXES.none { prefix -> cls.startsWith(prefix) }
            }
            .take(maxFrames)
            .map { "${it.className}.${it.methodName}:${it.lineNumber}" }
            .toList()
        return if (frames.isEmpty()) "<empty>" else frames.joinToString(" <- ")
    }

    private fun resolveAuthMethod(clazz: Class<*>): Method? {
        return authMethodCache.computeIfAbsent(clazz) { c ->
            val intType = Int::class.javaPrimitiveType!!
            MethodSlot(findMethodInHierarchy(c, "onAuthentication", intType, intType, intType))
        }.method
    }

    private fun resolveOngoingMethod(clazz: Class<*>): Method? {
        return ongoingMethodCache.computeIfAbsent(clazz) { c ->
            val method = findMethodInHierarchy(c, "isOngoing")?.takeIf { m ->
                m.returnType == Boolean::class.javaPrimitiveType ||
                    m.returnType == java.lang.Boolean::class.java
            }
            MethodSlot(method)
        }.method
    }

    private fun findMethodInHierarchy(
        clazz: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
    ): Method? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            runCatching {
                cur.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            }.getOrNull()?.let { return it }

            for (iface in cur.interfaces) {
                findMethodInInterfaceTree(iface, name, *paramTypes)?.let { return it }
            }
            cur = cur.superclass
        }
        return runCatching {
            clazz.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()
    }

    private fun findMethodInInterfaceTree(
        iface: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
    ): Method? {
        runCatching {
            iface.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()?.let { return it }

        for (parent in iface.interfaces) {
            findMethodInInterfaceTree(parent, name, *paramTypes)?.let { return it }
        }
        return null
    }
}
