package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.config.LockscreenRevealMode
import io.github.dopoil.antipeeppro.xposed.aon.AonProtocol

/**
 * Pure-Kotlin deterministic state machine governing lockscreen face-reveal notifications
 * (without unlocking the device).
 *
 * Security & power guardrails enforced by construction:
 * 1. Never triggers any keyguard unlock path; only emits UI redaction visibility overrides.
 * 2. Never reveals iManager app-locked notifications (`isAppLocked == true`).
 * 3. Automatically yields whenever system Face Unlock (`face_unlock_keyguard_enabled`) is enabled.
 * 4. Never starts camera/AON on an empty lockscreen, while dozing/AOD, or when screen is off.
 * 5. Enforces a bounded no-owner watchdog (`AonProtocol.LOCKSCREEN_AUTH_TIMEOUT_MS`) and
 *    generation-fenced callbacks so stale AON results can never reveal notifications after sleep.
 */
class LockscreenRevealStateMachine(
    private val authClient: AuthClient,
    private val uiBridge: UiBridge,
    private val timer: TimeoutScheduler,
    private val authTimeoutMs: Long = AonProtocol.LOCKSCREEN_AUTH_TIMEOUT_MS,
) {
    interface AuthClient {
        /**
         * Starts a lockscreen AON authentication session.
         * Returns `true` if started successfully, `false` if unavailable.
         */
        fun startAuth(
            onResult: (faceCount: Int, result: Int) -> Unit,
            onError: (errorCode: Int) -> Unit,
        ): Boolean

        fun cancelAuth()
    }

    interface UiBridge {
        fun refreshLockscreenNotifications(revealed: Boolean, reason: String)
    }

    interface TimeoutScheduler {
        /** Schedules [action] after [delayMs] and returns an idempotent cancel handle. */
        fun schedule(delayMs: Long, action: () -> Unit): () -> Unit
    }

    enum class State {
        IDLE_HIDDEN,
        PROBING,
        REVEALED_ONCE,
        REVEALED_CONTINUOUS,
        TIMED_OUT_HIDDEN,
    }

    enum class VisibilityOverride {
        PASS_THROUGH,
        FORCE_HIDE,
        FORCE_REVEAL,
    }

    data class Environment(
        val keyguardShowing: Boolean = false,
        val interactive: Boolean = false,
        val dozing: Boolean = false,
        val systemFaceUnlockEnabled: Boolean = false,
        val hasProtectedNotification: Boolean = false,
    )

    private val lock = Any()

    private var state: State = State.IDLE_HIDDEN
    private var env: Environment = Environment()
    private var config: ConfigSnapshot = ConfigSnapshot()
    private var authGeneration: Long = 0L
    private var authRunning: Boolean = false
    private var cancelTimeoutHandle: (() -> Unit)? = null

    val currentState: State
        get() = synchronized(lock) { state }

    val isOwnerVerified: Boolean
        get() = synchronized(lock) {
            state == State.REVEALED_ONCE || state == State.REVEALED_CONTINUOUS
        }

    val isAuthRunning: Boolean
        get() = synchronized(lock) { authRunning }

    fun evaluateNotificationVisibility(
        currentConfig: ConfigSnapshot,
        packageName: String?,
        isAppLocked: Boolean,
        isOngoing: Boolean = false,
    ): VisibilityOverride {
        val (snapshotEnv, verified) = synchronized(lock) {
            env to (state == State.REVEALED_ONCE || state == State.REVEALED_CONTINUOUS)
        }
        if (!snapshotEnv.keyguardShowing) return VisibilityOverride.PASS_THROUGH
        if (isAppLocked || isOngoing) return VisibilityOverride.PASS_THROUGH
        if (isSystemExemptPackage(packageName)) return VisibilityOverride.PASS_THROUGH
        if (!currentConfig.masterEnabled || !currentConfig.lockscreenRevealEnabled) {
            return VisibilityOverride.PASS_THROUGH
        }
        if (snapshotEnv.systemFaceUnlockEnabled) return VisibilityOverride.PASS_THROUGH
        if (!currentConfig.shouldProtectLockscreenPackage(packageName)) {
            return VisibilityOverride.PASS_THROUGH
        }
        return if (verified) VisibilityOverride.FORCE_REVEAL else VisibilityOverride.FORCE_HIDE
    }

    fun onConfigUpdated(newConfig: ConfigSnapshot) {
        var uiRefresh: Pair<Boolean, String>? = null
        synchronized(lock) {
            config = newConfig
            val wasVerified = isVerifiedLocked()
            if (!newConfig.masterEnabled || !newConfig.lockscreenRevealEnabled) {
                stopAuthAndTimerLocked()
                state = State.IDLE_HIDDEN
                if (wasVerified) {
                    uiRefresh = false to "config_disabled"
                }
            } else if (!canOperateOnLockscreenLocked()) {
                stopAuthAndTimerLocked()
                state = State.IDLE_HIDDEN
                if (wasVerified) {
                    uiRefresh = false to "env_inactive"
                }
            } else {
                when (state) {
                    State.IDLE_HIDDEN -> startProbingLocked()
                    State.REVEALED_CONTINUOUS -> {
                        if (newConfig.lockscreenRevealMode == LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF) {
                            stopAuthAndTimerLocked()
                            state = State.REVEALED_ONCE
                        }
                    }
                    State.REVEALED_ONCE -> {
                        if (newConfig.lockscreenRevealMode == LockscreenRevealMode.CONTINUOUS_GUARD) {
                            state = State.REVEALED_CONTINUOUS
                            startAuthLocked(withWatchdog = false)
                        }
                    }
                    State.PROBING, State.TIMED_OUT_HIDDEN -> Unit
                }
            }
        }
        uiRefresh?.let { (revealed, reason) -> uiBridge.refreshLockscreenNotifications(revealed, reason) }
    }

    fun onEnvironmentChanged(newEnv: Environment, latestConfig: ConfigSnapshot = config) {
        var uiRefresh: Pair<Boolean, String>? = null
        synchronized(lock) {
            val prevKeyguard = env.keyguardShowing
            config = latestConfig
            env = newEnv
            val wasVerified = isVerifiedLocked()

            if (!canOperateOnLockscreenLocked()) {
                stopAuthAndTimerLocked()
                state = State.IDLE_HIDDEN
                if (wasVerified) {
                    uiRefresh = false to buildDeactivateReason(newEnv, latestConfig)
                } else if (!prevKeyguard &&
                    newEnv.keyguardShowing &&
                    latestConfig.masterEnabled &&
                    latestConfig.lockscreenRevealEnabled &&
                    !newEnv.systemFaceUnlockEnabled &&
                    newEnv.hasProtectedNotification
                ) {
                    uiRefresh = false to "keyguard_entered"
                }
            } else if (state == State.IDLE_HIDDEN) {
                startProbingLocked()
                if (!prevKeyguard) {
                    uiRefresh = false to "keyguard_entered"
                }
            }
        }
        uiRefresh?.let { (revealed, reason) -> uiBridge.refreshLockscreenNotifications(revealed, reason) }
    }

    /**
     * Called when a new protected notification arrives while the lockscreen is already awake.
     * Re-arms a timed-out session so the user can look to reveal the newly arrived message.
     */
    fun onProtectedNotificationPosted(latestConfig: ConfigSnapshot = config) {
        synchronized(lock) {
            config = latestConfig
            env = env.copy(hasProtectedNotification = true)
            if (!canOperateOnLockscreenLocked()) return
            if (state == State.IDLE_HIDDEN || state == State.TIMED_OUT_HIDDEN) {
                startProbingLocked()
            }
        }
    }

    fun onScreenOff() {
        var uiRefresh: Pair<Boolean, String>? = null
        synchronized(lock) {
            val wasVerified = isVerifiedLocked()
            env = env.copy(interactive = false)
            stopAuthAndTimerLocked()
            state = State.IDLE_HIDDEN
            if (wasVerified) {
                uiRefresh = false to "screen_off"
            }
        }
        uiRefresh?.let { (revealed, reason) -> uiBridge.refreshLockscreenNotifications(revealed, reason) }
    }

    fun onKeyguardDismissed() {
        var uiRefresh: Pair<Boolean, String>? = null
        synchronized(lock) {
            val wasVerified = isVerifiedLocked()
            env = env.copy(keyguardShowing = false)
            stopAuthAndTimerLocked()
            state = State.IDLE_HIDDEN
            if (wasVerified) {
                uiRefresh = false to "keyguard_dismissed"
            }
        }
        uiRefresh?.let { (revealed, reason) -> uiBridge.refreshLockscreenNotifications(revealed, reason) }
    }

    private fun handleAuthResult(generation: Long, faceCount: Int, result: Int) {
        var uiRefresh: Pair<Boolean, String>? = null
        synchronized(lock) {
            if (generation != authGeneration || !authRunning) return
            if (!canOperateOnLockscreenLocked()) {
                val wasVerified = isVerifiedLocked()
                stopAuthAndTimerLocked()
                state = State.IDLE_HIDDEN
                if (wasVerified) uiRefresh = false to "env_inactive_on_result"
            } else {
                val verifiedSingleOwner = result == AonProtocol.AON_RESULT_VERIFIED && faceCount <= 1
                if (verifiedSingleOwner) {
                    val wasVerified = isVerifiedLocked()
                    cancelWatchdogLocked()
                    if (config.lockscreenRevealMode == LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF) {
                        stopAuthAndTimerLocked()
                        state = State.REVEALED_ONCE
                    } else {
                        state = State.REVEALED_CONTINUOUS
                    }
                    if (!wasVerified) {
                        uiRefresh = true to "owner_verified"
                    }
                } else {
                    val wasVerified = isVerifiedLocked()
                    if (state == State.REVEALED_CONTINUOUS) {
                        state = State.PROBING
                        scheduleWatchdogLocked(generation)
                    }
                    if (wasVerified) {
                        val reason = if (faceCount > 1) "peeper_detected" else "owner_absent"
                        uiRefresh = false to reason
                    }
                }
            }
        }
        uiRefresh?.let { (revealed, reason) -> uiBridge.refreshLockscreenNotifications(revealed, reason) }
    }

    private fun handleAuthError(generation: Long, errorCode: Int) {
        var uiRefresh: Pair<Boolean, String>? = null
        synchronized(lock) {
            if (generation != authGeneration || !authRunning) return
            val wasVerified = isVerifiedLocked()
            stopAuthAndTimerLocked()
            state = if (canOperateOnLockscreenLocked()) State.TIMED_OUT_HIDDEN else State.IDLE_HIDDEN
            if (wasVerified) {
                uiRefresh = false to "auth_error_$errorCode"
            }
        }
        uiRefresh?.let { (revealed, reason) -> uiBridge.refreshLockscreenNotifications(revealed, reason) }
    }

    private fun handleTimeout(generation: Long) {
        var uiRefresh: Pair<Boolean, String>? = null
        synchronized(lock) {
            if (generation != authGeneration || state != State.PROBING) return
            val wasVerified = isVerifiedLocked()
            stopAuthAndTimerLocked()
            state = State.TIMED_OUT_HIDDEN
            if (wasVerified) {
                uiRefresh = false to "timeout"
            }
        }
        uiRefresh?.let { (revealed, reason) -> uiBridge.refreshLockscreenNotifications(revealed, reason) }
    }

    private fun startProbingLocked() {
        state = State.PROBING
        startAuthLocked(withWatchdog = true)
    }

    private fun startAuthLocked(withWatchdog: Boolean) {
        stopAuthAndTimerLocked()
        val gen = ++authGeneration
        authRunning = true
        val started = runCatching {
            authClient.startAuth(
                onResult = { faceCount, result -> handleAuthResult(gen, faceCount, result) },
                onError = { errorCode -> handleAuthError(gen, errorCode) },
            )
        }.getOrDefault(false)

        if (!started) {
            if (authGeneration == gen) {
                authRunning = false
                state = State.TIMED_OUT_HIDDEN
            }
            return
        }
        if (withWatchdog && state == State.PROBING && authGeneration == gen) {
            scheduleWatchdogLocked(gen)
        }
    }

    private fun scheduleWatchdogLocked(generation: Long) {
        cancelWatchdogLocked()
        if (authTimeoutMs <= 0L) return
        cancelTimeoutHandle = timer.schedule(authTimeoutMs) {
            handleTimeout(generation)
        }
    }

    private fun cancelWatchdogLocked() {
        val handle = cancelTimeoutHandle
        cancelTimeoutHandle = null
        if (handle != null) {
            runCatching { handle.invoke() }
        }
    }

    private fun stopAuthAndTimerLocked() {
        authGeneration++
        cancelWatchdogLocked()
        if (authRunning) {
            authRunning = false
            runCatching { authClient.cancelAuth() }
        }
    }

    private fun isVerifiedLocked(): Boolean {
        return state == State.REVEALED_ONCE || state == State.REVEALED_CONTINUOUS
    }

    private fun canOperateOnLockscreenLocked(): Boolean {
        return config.masterEnabled &&
            config.lockscreenRevealEnabled &&
            env.keyguardShowing &&
            env.interactive &&
            !env.dozing &&
            !env.systemFaceUnlockEnabled &&
            env.hasProtectedNotification
    }

    private fun buildDeactivateReason(e: Environment, c: ConfigSnapshot): String = when {
        !c.masterEnabled || !c.lockscreenRevealEnabled -> "feature_disabled"
        !e.keyguardShowing -> "unlocked"
        !e.interactive -> "screen_off"
        e.dozing -> "dozing"
        e.systemFaceUnlockEnabled -> "system_face_unlock_enabled"
        !e.hasProtectedNotification -> "no_protected_notifications"
        else -> "inactive"
    }

    companion object {
        private val SYSTEM_EXEMPT_PACKAGES = setOf(
            "android",
            "com.android.systemui",
        )

        fun isSystemExemptPackage(packageName: String?): Boolean {
            if (packageName.isNullOrBlank()) return false
            return packageName.trim() in SYSTEM_EXEMPT_PACKAGES
        }

        /**
         * Returns `true` when the row is actively managed on lockscreen (either hidden or revealed)
         * and should keep `FLAG_CONTENT_VIEW_PUBLIC` stably bound so `NotifUiAdjustmentProvider` /
         * `RowContentBindStage` never churns or frees `mPublicLayout` mid-transition.
         */
        fun shouldKeepPublicRedactionBound(override: VisibilityOverride): Boolean {
            return override == VisibilityOverride.FORCE_HIDE ||
                override == VisibilityOverride.FORCE_REVEAL
        }

        /**
         * Adjusts the `hideSensitive` argument passed into `ExpandableNotificationRow.setHideSensitive`
         * so that `mShowingPublic = isShowingPublic() || (hideSensitive && mSensitive)` is driven
         * solely by `isShowingPublic()` when actively revealing a protected notification.
         */
        fun resolveHideSensitiveArg(
            override: VisibilityOverride,
            originalHideSensitive: Boolean,
        ): Boolean {
            return if (override == VisibilityOverride.FORCE_REVEAL) false else originalHideSensitive
        }

        /**
         * Returns `true` when `ExpandableNotificationRow.setNeedsRedaction(false)` should be
         * suppressed on lockscreen so `mPublicLayout` stays warm for instant, flicker-free re-hide.
         */
        fun shouldBlockRedactionRelease(
            override: VisibilityOverride,
            needsRedactionArg: Boolean,
        ): Boolean {
            return !needsRedactionArg && shouldKeepPublicRedactionBound(override)
        }

        /**
         * Returns `true` for security-critical lockscreen reset transitions that must hide
         * immediately (0ms, no cross-fade) so no plaintext frame can leak on next screen wake.
         */
        fun isInstantHideReason(revealed: Boolean, reason: String): Boolean {
            return !revealed && (
                reason == "screen_off" ||
                    reason == "dozing" ||
                    reason == "keyguard_entered"
                )
        }
    }
}
