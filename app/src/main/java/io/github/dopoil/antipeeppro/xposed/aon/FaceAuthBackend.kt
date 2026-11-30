package io.github.dopoil.antipeeppro.xposed.aon

import android.content.Context
import android.hardware.face.FaceManager
import android.os.Binder
import android.os.CancellationSignal
import android.os.Handler
import android.os.PowerManager
import io.github.dopoil.antipeeppro.xposed.ModuleLog

interface CancelHandle {
    val isCanceled: Boolean
    fun cancel()
}

interface FaceAuthListener {
    fun onSucceeded()
    fun onFailed()
    fun onError(errorCode: Int, errString: CharSequence?)
}

interface FaceAuthBackend {
    fun hasEnrolledFaces(userId: Int): Boolean
    fun resolveEffectiveUserId(requestedUserId: Int): Int
    fun isInteractive(): Boolean
    fun authenticate(userId: Int, listener: FaceAuthListener): CancelHandle
}

private class SignalCancelHandle(private val signal: CancellationSignal) : CancelHandle {
    override val isCanceled: Boolean
        get() = signal.isCanceled

    override fun cancel() {
        runCatching {
            if (!signal.isCanceled) {
                signal.cancel()
            }
        }
    }
}

private object AlreadyCanceledHandle : CancelHandle {
    override val isCanceled: Boolean = true
    override fun cancel() = Unit
}

/**
 * Production backend running inside {@code system_server}, bridging AON requests to Android's
 * native 2D {@code FaceManager} and {@code PowerManager} with clean calling-identity isolation.
 */
class AndroidFaceAuthBackend(
    private val context: Context,
    private val handler: Handler,
) : FaceAuthBackend {

    @Volatile
    private var cachedFaceManager: FaceManager? = null

    @Volatile
    private var cachedPowerManager: PowerManager? = null

    private inline fun <T> withSystemIdentity(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun getFaceManager(): FaceManager? {
        cachedFaceManager?.let { return it }
        return runCatching {
            val fm = context.getSystemService("face") as? FaceManager
            if (fm != null) cachedFaceManager = fm
            fm
        }.onFailure { tr ->
            ModuleLog.e("Failed to obtain FaceManager", tr)
        }.getOrNull()
    }

    private fun getPowerManager(): PowerManager? {
        cachedPowerManager?.let { return it }
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) cachedPowerManager = pm
            pm
        }.getOrNull()
    }

    private fun hasEnrolledRaw(fm: FaceManager, userId: Int): Boolean {
        return try {
            fm.hasEnrolledTemplates(userId)
        } catch (_: NoSuchMethodError) {
            runCatching { !fm.getEnrolledFaces(userId).isNullOrEmpty() }.getOrDefault(false)
        } catch (tr: Throwable) {
            ModuleLog.w("hasEnrolledTemplates($userId) failed", tr)
            false
        }
    }

    override fun hasEnrolledFaces(userId: Int): Boolean {
        return withSystemIdentity {
            val fm = getFaceManager() ?: return@withSystemIdentity false
            if (hasEnrolledRaw(fm, userId)) return@withSystemIdentity true
            if (userId == AonProtocol.VIVO_CLONE_USER_ID) {
                return@withSystemIdentity hasEnrolledRaw(fm, 0)
            }
            false
        }
    }

    override fun resolveEffectiveUserId(requestedUserId: Int): Int {
        return withSystemIdentity {
            val fm = getFaceManager() ?: return@withSystemIdentity requestedUserId
            if (requestedUserId == AonProtocol.VIVO_CLONE_USER_ID &&
                !hasEnrolledRaw(fm, requestedUserId) &&
                hasEnrolledRaw(fm, 0)
            ) {
                return@withSystemIdentity 0
            }
            requestedUserId
        }
    }

    override fun isInteractive(): Boolean {
        return withSystemIdentity {
            runCatching { getPowerManager()?.isInteractive ?: true }.getOrDefault(true)
        }
    }

    override fun authenticate(userId: Int, listener: FaceAuthListener): CancelHandle {
        val signal = CancellationSignal()
        return withSystemIdentity {
            val fm = getFaceManager()
            if (fm == null) {
                handler.post {
                    listener.onError(AonProtocol.FACE_ERROR_HW_UNAVAILABLE, "FaceManager unavailable")
                }
                return@withSystemIdentity AlreadyCanceledHandle
            }

            val callback = object : FaceManager.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: FaceManager.AuthenticationResult?) {
                    listener.onSucceeded()
                }

                override fun onAuthenticationFailed() {
                    listener.onFailed()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    listener.onError(errorCode, errString)
                }
            }

            try {
                fm.authenticate(null, signal, callback, handler, userId)
                SignalCancelHandle(signal)
            } catch (tr: Throwable) {
                ModuleLog.e("FaceManager.authenticate(userId=$userId) threw", tr)
                handler.post {
                    listener.onError(AonProtocol.FACE_ERROR_HW_UNAVAILABLE, tr.message)
                }
                AlreadyCanceledHandle
            }
        }
    }
}
