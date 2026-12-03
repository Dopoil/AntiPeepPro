package io.github.dopoil.antipeeppro.xposed.hooks

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * R8-resilient extractor that resolves the originating app package name from heterogeneous
 * OriginOS / Android notification objects (`StatusBarNotification`, `NotificationEntry`,
 * Android 16/17 `EntryAdapter`, `ExpandableNotificationRow`, `HeadsUpEntry`, or `String` key)
 * regardless of parameter position or obfuscated field names.
 */
object NotificationPackageExtractor {
    private const val MAX_RECURSION_DEPTH = 2
    private const val MAX_VISITED_OBJECTS = 24
    private const val SBN_CLASS_NAME = "android.service.notification.StatusBarNotification"
    private const val CONTEXT_CLASS_NAME = "android.content.Context"
    private const val VIEW_CLASS_NAME = "android.view.View"

    private val IGNORED_CLASS_NAMES = setOf(
        "android.os.CancellationSignal",
        "android.os.Handler",
        "android.os.Looper",
    )

    private val CARRIER_MARKERS = arrayOf(
        "StatusBarNotification",
        "NotificationEntry",
        "EntryAdapter",
        "HeadsUp",
        "NotificationRow",
        "NotificationRecord",
        "Sbn",
    )

    private val ENTRY_TYPE_MARKERS = arrayOf(
        "NotificationEntry",
        "EntryAdapter",
        "ExpandableNotificationRow",
        "HeadsUpEntry",
        "StatusBarNotification",
        "Sbn",
    )

    private val ENTRY_METHOD_NAMES = setOf(
        "getEntry",
        "getEntryAdapter",
        "getEntryLegacy",
        "requireEntry",
        "getNotificationEntry",
    )

    private val SBN_METHOD_NAMES = setOf(
        "getSbn",
        "getStatusBarNotification",
    )

    private val SBN_FIELD_NAMES = setOf("mSbn", "sbn")
    private val ENTRY_FIELD_NAMES = setOf("mEntry", "mEntryAdapter", "entryAdapter", "entry", "mNotificationEntry")
    private val PACKAGE_FIELD_NAMES = setOf("mPackageName", "packageName", "pkg")
    private val KEY_FIELD_NAMES = setOf("mKey", "key")

    private class ClassPlan(
        val isCarrier: Boolean,
        val sbnFields: List<Field>,
        val sbnMethods: List<Method>,
        val packageMethods: List<Method>,
        val packageFields: List<Field>,
        val keyMethods: List<Method>,
        val keyFields: List<Field>,
        val entryFields: List<Field>,
        val entryMethods: List<Method>,
        val fallbackStringFields: List<Field>,
    )

    private val classPlanCache = ConcurrentHashMap<Class<*>, ClassPlan>()
    private val ignoredClassCache = ConcurrentHashMap<Class<*>, Boolean>()
    private val carrierClassCache = ConcurrentHashMap<Class<*>, Boolean>()
    private val sbnClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    fun extractFromArgs(args: Array<out Any?>?): String? {
        if (args.isNullOrEmpty()) return null

        // Prefer notification carrier objects first so they always take precedence over generic objects.
        for (arg in args) {
            if (arg == null || arg is CharSequence || isIgnoredObject(arg)) continue
            if (isNotificationCarrierClass(arg.javaClass)) {
                extractFromObject(arg)?.let { return it }
            }
        }
        for (arg in args) {
            if (arg == null || arg is CharSequence || isIgnoredObject(arg)) continue
            if (!isNotificationCarrierClass(arg.javaClass)) {
                extractFromObject(arg)?.let { return it }
            }
        }
        for (arg in args) {
            if (arg is CharSequence) {
                parsePackageFromNotificationKey(arg.toString())?.let { return it }
            }
        }
        return null
    }

    fun extractFromObject(obj: Any?): String? {
        if (obj == null) return null
        val visited = ArrayList<Any>(4)
        return extractRecursive(obj, depth = 0, visited = visited)
    }

    fun parsePackageFromNotificationKey(key: String?): String? {
        if (key.isNullOrBlank()) return null
        val parts = key.split('|')
        if (parts.size < 3) return null
        if (parts[0].toIntOrNull() == null) return null
        val candidate = parts[1].trim()
        return candidate.takeIf { isValidPackageName(it) }
    }

    fun isValidPackageName(candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        val trimmed = candidate.trim()
        // Android framework / system_server notifications use the dotless package name "android".
        if (trimmed == "android") return true
        if (trimmed.length !in 3..160) return false
        if (!trimmed.contains('.')) return false
        if (trimmed.startsWith('.') || trimmed.endsWith('.') || trimmed.contains("..")) return false
        for (ch in trimmed) {
            val valid = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '_'
            if (!valid) return false
        }
        return true
    }

    fun describeArgsForDiagnostics(args: Array<out Any?>?): String {
        if (args.isNullOrEmpty()) return "[]"
        return args.mapIndexed { index, arg ->
            if (arg == null) {
                "$index:null"
            } else if (arg is CharSequence) {
                val parsed = parsePackageFromNotificationKey(arg.toString())
                if (parsed != null) "$index:CharSequence(key)" else "$index:CharSequence"
            } else {
                val fieldTypes = collectUniqueFieldTypeSimpleNames(arg.javaClass)
                if (fieldTypes.isEmpty()) {
                    "$index:${arg.javaClass.simpleName}"
                } else {
                    "$index:${arg.javaClass.simpleName}(fields=${fieldTypes.joinToString(",")})"
                }
            }
        }.joinToString(prefix = "[", postfix = "]", separator = ", ")
    }

    private fun extractRecursive(obj: Any, depth: Int, visited: MutableList<Any>): String? {
        if (obj is CharSequence) {
            return parsePackageFromNotificationKey(obj.toString())
        }
        if (isIgnoredObject(obj)) return null
        if (visited.size >= MAX_VISITED_OBJECTS || visited.any { it === obj }) return null
        visited.add(obj)

        if (isStatusBarNotificationClass(obj.javaClass)) {
            val sbnPkg = runCatching {
                val method = obj.javaClass.getMethod("getPackageName")
                method.invoke(obj) as? String
            }.getOrNull()
            if (isValidPackageName(sbnPkg)) return sbnPkg!!.trim()
        }

        val plan = classPlanCache.computeIfAbsent(obj.javaClass, ::buildClassPlan)

        if (depth < MAX_RECURSION_DEPTH) {
            for (field in plan.sbnFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.sbnMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractRecursive(value, depth + 1, visited)?.let { return it }
            }
        }

        if (plan.isCarrier) {
            for (method in plan.packageMethods) {
                val pkg = runCatching { method.invoke(obj) as? CharSequence }.getOrNull()?.toString()
                if (isValidPackageName(pkg)) return pkg!!.trim()
            }
            for (field in plan.packageFields) {
                val pkg = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
                if (isValidPackageName(pkg)) return pkg!!.trim()
            }
        }

        for (method in plan.keyMethods) {
            val key = runCatching { method.invoke(obj) as? CharSequence }.getOrNull()?.toString()
            parsePackageFromNotificationKey(key)?.let { return it }
        }
        for (field in plan.keyFields) {
            val key = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
            parsePackageFromNotificationKey(key)?.let { return it }
        }

        if (depth < MAX_RECURSION_DEPTH) {
            for (field in plan.entryFields) {
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                extractRecursive(value, depth + 1, visited)?.let { return it }
            }
            for (method in plan.entryMethods) {
                val value = runCatching { method.invoke(obj) }.getOrNull() ?: continue
                extractRecursive(value, depth + 1, visited)?.let { return it }
            }
        }

        if (plan.isCarrier) {
            for (field in plan.fallbackStringFields) {
                val candidate = runCatching { field.get(obj) as? CharSequence }.getOrNull()?.toString()
                parsePackageFromNotificationKey(candidate)?.let { return it }
            }
        }

        return null
    }

    private fun isIgnoredObject(obj: Any): Boolean {
        if (obj is Boolean || obj is Number || obj is Char || obj is Class<*> || obj is ClassLoader ||
            obj is Throwable || obj is Thread
        ) {
            return true
        }
        val clazz = obj.javaClass
        return ignoredClassCache.computeIfAbsent(clazz) { c ->
            var hasNotificationViewName = false
            var isContext = false
            var isView = false
            var isIgnoredSystemType = false
            var cur: Class<*>? = c
            while (cur != null && cur != Any::class.java) {
                val name = cur.name
                if (name == CONTEXT_CLASS_NAME) {
                    isContext = true
                    break
                }
                if (name in IGNORED_CLASS_NAMES) {
                    isIgnoredSystemType = true
                    break
                }
                if (name == VIEW_CLASS_NAME) {
                    isView = true
                }
                if (name.contains("Notification") || name.contains("HeadsUp")) {
                    hasNotificationViewName = true
                }
                cur = cur.superclass
            }
            isContext || isIgnoredSystemType || (isView && !hasNotificationViewName)
        }
    }

    private fun isNotificationCarrierClass(clazz: Class<*>): Boolean {
        return carrierClassCache.computeIfAbsent(clazz) { c ->
            var cur: Class<*>? = c
            while (cur != null && cur != Any::class.java) {
                if (matchesAnyMarker(cur.name, CARRIER_MARKERS)) return@computeIfAbsent true
                for (iface in cur.interfaces) {
                    if (matchesAnyMarker(iface.name, CARRIER_MARKERS)) return@computeIfAbsent true
                }
                cur = cur.superclass
            }
            false
        }
    }

    private fun isStatusBarNotificationClass(clazz: Class<*>): Boolean {
        return sbnClassCache.computeIfAbsent(clazz) { c ->
            var cur: Class<*>? = c
            while (cur != null && cur != Any::class.java) {
                if (cur.name == SBN_CLASS_NAME) return@computeIfAbsent true
                cur = cur.superclass
            }
            false
        }
    }

    private fun buildClassPlan(clazz: Class<*>): ClassPlan {
        val isCarrier = isNotificationCarrierClass(clazz)
        val sbnFields = mutableListOf<Field>()
        val sbnMethods = mutableListOf<Method>()
        val packageMethods = mutableListOf<Method>()
        val packageFields = mutableListOf<Field>()
        val keyMethods = mutableListOf<Method>()
        val keyFields = mutableListOf<Field>()
        val entryFields = mutableListOf<Field>()
        val entryMethods = mutableListOf<Method>()
        val fallbackStringFields = mutableListOf<Field>()

        val seenMethodSigs = HashSet<String>()
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            if (cur.name.startsWith("android.view.") || cur.name.startsWith("android.widget.")) {
                break
            }
            val fields = runCatching { cur.declaredFields }.getOrNull().orEmpty()
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val type = field.type
                val typeName = type.name
                val fieldName = field.name
                val isStringLike = CharSequence::class.java.isAssignableFrom(type)

                if (fieldName in SBN_FIELD_NAMES || typeName == SBN_CLASS_NAME) {
                    runCatching { field.isAccessible = true }
                    sbnFields.add(field)
                    continue
                }

                if (isStringLike) {
                    if (isCarrier && fieldName in PACKAGE_FIELD_NAMES) {
                        runCatching { field.isAccessible = true }
                        packageFields.add(field)
                    } else if (fieldName in KEY_FIELD_NAMES) {
                        runCatching { field.isAccessible = true }
                        keyFields.add(field)
                    } else if (isCarrier) {
                        runCatching { field.isAccessible = true }
                        fallbackStringFields.add(field)
                    }
                    continue
                }

                if (!type.isPrimitive && (
                        fieldName in ENTRY_FIELD_NAMES ||
                            matchesAnyMarker(typeName, ENTRY_TYPE_MARKERS) ||
                            isNotificationCarrierClass(type)
                        )
                ) {
                    runCatching { field.isAccessible = true }
                    entryFields.add(field)
                }
            }

            val methods = runCatching { cur.declaredMethods }.getOrNull().orEmpty()
            for (method in methods) {
                if (method.isBridge || method.isSynthetic || Modifier.isStatic(method.modifiers)) continue
                if (method.parameterCount != 0) continue
                if (!seenMethodSigs.add(method.name)) continue

                val methodName = method.name
                val returnType = method.returnType
                val returnTypeName = returnType.name
                val returnsStringLike = CharSequence::class.java.isAssignableFrom(returnType)

                if (methodName in SBN_METHOD_NAMES || returnTypeName == SBN_CLASS_NAME) {
                    runCatching { method.isAccessible = true }
                    sbnMethods.add(method)
                } else if (isCarrier && methodName == "getPackageName" && returnsStringLike) {
                    runCatching { method.isAccessible = true }
                    packageMethods.add(method)
                } else if (methodName == "getKey" && returnsStringLike) {
                    runCatching { method.isAccessible = true }
                    keyMethods.add(method)
                } else if (!returnType.isPrimitive && !returnsStringLike && (
                        methodName in ENTRY_METHOD_NAMES ||
                            matchesAnyMarker(returnTypeName, ENTRY_TYPE_MARKERS)
                        )
                ) {
                    runCatching { method.isAccessible = true }
                    entryMethods.add(method)
                }
            }

            cur = cur.superclass
        }

        return ClassPlan(
            isCarrier = isCarrier,
            sbnFields = sbnFields,
            sbnMethods = sbnMethods,
            packageMethods = packageMethods,
            packageFields = packageFields,
            keyMethods = keyMethods,
            keyFields = keyFields,
            entryFields = entryFields,
            entryMethods = entryMethods,
            fallbackStringFields = fallbackStringFields,
        )
    }

    private fun collectUniqueFieldTypeSimpleNames(clazz: Class<*>): List<String> {
        val result = LinkedHashSet<String>()
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java && result.size < 8) {
            if (cur.name.startsWith("android.view.") || cur.name.startsWith("android.widget.")) {
                break
            }
            val fields = runCatching { cur.declaredFields }.getOrNull().orEmpty()
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers)) continue
                result.add(field.type.simpleName)
                if (result.size >= 8) break
            }
            cur = cur.superclass
        }
        return result.toList()
    }

    private fun matchesAnyMarker(text: String, markers: Array<String>): Boolean {
        for (marker in markers) {
            if (text.contains(marker)) return true
        }
        return false
    }
}
