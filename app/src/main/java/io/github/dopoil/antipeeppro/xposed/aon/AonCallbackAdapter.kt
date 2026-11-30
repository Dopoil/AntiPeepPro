package io.github.dopoil.antipeeppro.xposed.aon

import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

interface AonClientCallback {
    /**
     * Deliver {@code IAonServiceCallback.onAuthentication(faceCount, result, otherMessage)}.
     * Returns {@code false} if the remote binder is dead or unreachable.
     */
    fun onAuthentication(faceCount: Int, result: Int, otherMessage: Int): Boolean

    /**
     * Deliver {@code IAonServiceCallback.onError(error, workType)}.
     * Returns {@code false} if the remote binder is dead or unreachable.
     */
    fun onError(error: Int, workType: Int): Boolean

    /**
     * Register a client death notification if backed by an {@link IBinder}.
     * Returns an idempotent unlink action, or {@code null} if the remote binder is already dead.
     */
    fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit)?
}

/**
 * Reflective adapter over vivo's {@code com.vivo.framework.aon.IAonServiceCallback} Binder proxy.
 */
class BinderAonClientCallback(
    private val token: IBinder,
    private val rawCallback: Any,
) : AonClientCallback {

    private data class MethodPair(
        val onAuthentication: Method?,
        val onError: Method?,
    )

    private val methods: MethodPair = methodCache.computeIfAbsent(rawCallback.javaClass) { clazz ->
        val intType = Int::class.javaPrimitiveType!!
        val authMethod = findMethod(clazz, "onAuthentication", intType, intType, intType)
        val errorMethod = findMethod(clazz, "onError", intType, intType)
        MethodPair(authMethod, errorMethod)
    }

    override fun onAuthentication(faceCount: Int, result: Int, otherMessage: Int): Boolean {
        val m = methods.onAuthentication
        if (m == null) {
            ModuleLog.w("IAonServiceCallback.onAuthentication not found on ${rawCallback.javaClass.name}")
            return false
        }
        return invokeSafely { m.invoke(rawCallback, faceCount, result, otherMessage) }
    }

    override fun onError(error: Int, workType: Int): Boolean {
        val m = methods.onError
        if (m == null) {
            ModuleLog.w("IAonServiceCallback.onError not found on ${rawCallback.javaClass.name}")
            return false
        }
        return invokeSafely { m.invoke(rawCallback, error, workType) }
    }

    override fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit)? {
        val recipient = IBinder.DeathRecipient { onDied() }
        val linked = runCatching {
            token.linkToDeath(recipient, 0)
            true
        }.onFailure { tr ->
            ModuleLog.d("linkToDeath failed (client may already be dead): ${tr.message}")
        }.getOrDefault(false)

        if (!linked) {
            return null
        }

        var unlinked = false
        return {
            if (!unlinked) {
                unlinked = true
                runCatching { token.unlinkToDeath(recipient, 0) }
            }
        }
    }

    private inline fun invokeSafely(block: () -> Unit): Boolean {
        return try {
            block()
            true
        } catch (ite: InvocationTargetException) {
            val cause = ite.cause ?: ite
            if (cause is DeadObjectException || cause is RemoteException) {
                ModuleLog.d("IAonServiceCallback binder dead: ${cause.javaClass.simpleName}")
                false
            } else {
                ModuleLog.w("IAonServiceCallback invocation failed", cause)
                false
            }
        } catch (tr: Throwable) {
            ModuleLog.w("IAonServiceCallback reflection failed", tr)
            false
        }
    }

    companion object {
        private val methodCache = ConcurrentHashMap<Class<*>, MethodPair>()

        private fun findMethod(clazz: Class<*>, name: String, vararg params: Class<*>): Method? {
            var cur: Class<*>? = clazz
            while (cur != null) {
                val found = runCatching {
                    cur.getDeclaredMethod(name, *params).apply { isAccessible = true }
                }.getOrNull()
                if (found != null) return found
                cur = cur.superclass
            }
            return runCatching { clazz.getMethod(name, *params).apply { isAccessible = true } }.getOrNull()
        }
    }
}
