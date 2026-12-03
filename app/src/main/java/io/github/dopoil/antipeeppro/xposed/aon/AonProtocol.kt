package io.github.dopoil.antipeeppro.xposed.aon

import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.config.TargetScope

/**
 * Verified OriginOS 6 / 7 vivo AON protocol constants and Android FaceManager error mappings.
 */
object AonProtocol {
    const val FEATURE_VIVO_AON = "vendor.vivo.hardware.aon"

    // com.vivo.framework.aon.AonManager$BiometricsAonConstants
    const val AON_RESULT_VERIFIED = 0        // AON_SUCCESS: owner verified -> show content
    const val AON_RESULT_NOT_OWNER = 1       // non-zero: owner absent / peeper -> hide content

    const val AON_WORK_FACE = 1              // Routes IAonServiceCallback.onError to mAuthenticateCallback
    const val AON_WORK_GESTURE = 2
    const val AON_WORK_GAZE = 8
    const val AON_WORK_PREVIEW = 16

    const val ERROR_CANCELED = -5
    const val ERROR_AUTHENTICATE_CANCELED = -6
    const val ERROR_HW_NOT_AVAILABLE = -10
    const val ERROR_CAMERA_OPEN_FAILED = -11
    const val ERROR_FACE_NOT_REGISTER = -12

    // android.hardware.biometrics.BiometricFaceConstants
    const val FACE_ERROR_HW_UNAVAILABLE = 1
    const val FACE_ERROR_UNABLE_TO_PROCESS = 2
    const val FACE_ERROR_TIMEOUT = 3
    const val FACE_ERROR_NO_SPACE = 4
    const val FACE_ERROR_CANCELED = 5
    const val FACE_ERROR_UNABLE_TO_REMOVE = 6
    const val FACE_ERROR_LOCKOUT = 7
    const val FACE_ERROR_VENDOR = 8
    const val FACE_ERROR_LOCKOUT_PERMANENT = 9
    const val FACE_ERROR_USER_CANCELED = 10
    const val FACE_ERROR_NOT_ENROLLED = 11
    const val FACE_ERROR_HW_NOT_PRESENT = 12

    /** Vivo XSpace / App Clone (应用分身) user id. */
    const val VIVO_CLONE_USER_ID = 999

    const val MAX_EXTERNAL_PREEMPTIONS = 3
    const val MIN_PREEMPT_COOLDOWN_MS = 1500L

    // Phase 4 time-sliced Camera2 hybrid multi-face probe timing constants
    const val MULTI_FACE_RELEASE_GAP_MS = 50L
    const val MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS = 60L
    const val MULTI_FACE_RECENT_PEEPER_WINDOW_MS = 3_000L
    const val MULTI_FACE_BUSY_COOLDOWN_MS = 10_000L
    const val MULTI_FACE_PERMISSION_COOLDOWN_MS = 60_000L

    /** Auto-sleep timeout when lockscreen turns on with no owner face present. */
    const val LOCKSCREEN_AUTH_TIMEOUT_MS = 5_000L

    /** Tighter watchdog timeout used during presence rechecks after the owner is already verified. */
    const val RECHECK_ATTEMPT_TIMEOUT_MS = 680L

    /** Accelerated follow-up poll delay when a multi-face probe observes zero faces mid-session. */
    const val RECHECK_NO_FACE_FAST_POLL_MS = 250L

    fun isCallerAllowed(config: ConfigSnapshot, opPackageName: String?): Boolean {
        if (!config.masterEnabled) return false
        return when (opPackageName) {
            TargetScope.SYSTEM_UI.packageName -> config.headsUpEnabled || config.lockscreenRevealEnabled
            TargetScope.INCALL_UI.packageName -> config.headsCallEnabled
            TargetScope.BROWSER.packageName -> config.browserEnabled
            else -> true
        }
    }

    fun isFatalFaceError(errorCode: Int): Boolean {
        return when (errorCode) {
            FACE_ERROR_HW_UNAVAILABLE,
            FACE_ERROR_LOCKOUT,
            FACE_ERROR_LOCKOUT_PERMANENT,
            FACE_ERROR_NOT_ENROLLED,
            FACE_ERROR_HW_NOT_PRESENT,
            -> true
            else -> false
        }
    }

    fun mapFaceErrorToAonError(errorCode: Int): Int {
        return when (errorCode) {
            FACE_ERROR_NOT_ENROLLED -> ERROR_FACE_NOT_REGISTER
            FACE_ERROR_CANCELED, FACE_ERROR_USER_CANCELED -> ERROR_AUTHENTICATE_CANCELED
            else -> ERROR_HW_NOT_AVAILABLE
        }
    }

    fun computeRetryDelayMs(
        consecutiveFailures: Int,
        inGraceWindow: Boolean,
        config: ConfigSnapshot,
    ): Long {
        val maxBackoff = config.backoffMaxMs.toLong().coerceAtLeast(200L)
        if (inGraceWindow) {
            return minOf(200L, maxBackoff)
        }
        return when {
            consecutiveFailures <= 1 -> minOf(200L, maxBackoff)
            consecutiveFailures == 2 -> minOf(400L, maxBackoff)
            else -> maxBackoff
        }
    }
}
