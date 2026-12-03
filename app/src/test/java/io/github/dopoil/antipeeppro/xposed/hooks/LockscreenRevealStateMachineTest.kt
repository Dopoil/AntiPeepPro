package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.config.LockscreenRevealMode
import io.github.dopoil.antipeeppro.config.TargetScope
import io.github.dopoil.antipeeppro.xposed.aon.AonProtocol
import io.github.dopoil.antipeeppro.xposed.hooks.LockscreenRevealStateMachine.Environment
import io.github.dopoil.antipeeppro.xposed.hooks.LockscreenRevealStateMachine.State
import io.github.dopoil.antipeeppro.xposed.hooks.LockscreenRevealStateMachine.VisibilityOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockscreenRevealStateMachineTest {

    private class FakeAuthClient : LockscreenRevealStateMachine.AuthClient {
        var startCount = 0
        var cancelCount = 0
        var startShouldSucceed = true
        var lastOnResult: ((Int, Int) -> Unit)? = null
        var lastOnError: ((Int) -> Unit)? = null

        override fun startAuth(
            onResult: (faceCount: Int, result: Int) -> Unit,
            onError: (errorCode: Int) -> Unit,
        ): Boolean {
            startCount++
            if (!startShouldSucceed) return false
            lastOnResult = onResult
            lastOnError = onError
            return true
        }

        override fun cancelAuth() {
            cancelCount++
        }
    }

    private class RecordingUiBridge : LockscreenRevealStateMachine.UiBridge {
        val events = mutableListOf<Pair<Boolean, String>>()
        override fun refreshLockscreenNotifications(revealed: Boolean, reason: String) {
            events += revealed to reason
        }
    }

    private class FakeTimer : LockscreenRevealStateMachine.TimeoutScheduler {
        private data class PendingTask(
            val delayMs: Long,
            val action: () -> Unit,
            var canceled: Boolean = false,
        )

        private val tasks = mutableListOf<PendingTask>()

        val activeCount: Int
            get() = tasks.count { !it.canceled }

        val lastScheduledDelayMs: Long?
            get() = tasks.lastOrNull { !it.canceled }?.delayMs

        override fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
            val task = PendingTask(delayMs, action)
            tasks += task
            return { task.canceled = true }
        }

        fun fireActiveTimeouts() {
            val snapshot = tasks.filter { !it.canceled }
            snapshot.forEach {
                it.canceled = true
                it.action()
            }
        }
    }

    private fun enabledConfig(
        mode: LockscreenRevealMode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF,
        filterMode: AppFilterMode = AppFilterMode.ONLY_SELECTED,
        filtered: Set<String> = setOf("com.tencent.mm"),
    ) = ConfigSnapshot(
        masterEnabled = true,
        headsUpEnabled = false,
        lockscreenRevealEnabled = true,
        lockscreenRevealMode = mode,
        appFilterMode = filterMode,
        filteredPackages = filtered,
    )

    private fun activeLockscreenEnv(
        hasProtectedNotification: Boolean = true,
        systemFaceUnlockEnabled: Boolean = false,
        dozing: Boolean = false,
        interactive: Boolean = true,
        keyguardShowing: Boolean = true,
    ) = Environment(
        keyguardShowing = keyguardShowing,
        interactive = interactive,
        dozing = dozing,
        systemFaceUnlockEnabled = systemFaceUnlockEnabled,
        hasProtectedNotification = hasProtectedNotification,
    )

    @Test
    fun configAndProtocol_supportLockscreenIndependentOfHeadsUp() {
        assertEquals(LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF, LockscreenRevealMode.fromWire("once"))
        assertEquals(LockscreenRevealMode.CONTINUOUS_GUARD, LockscreenRevealMode.fromWire("continuous"))
        assertEquals(LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF, LockscreenRevealMode.fromWire("unknown"))

        val lockscreenOnly = enabledConfig(
            filterMode = AppFilterMode.ONLY_SELECTED,
            filtered = setOf("com.tencent.mm"),
        )
        assertTrue(AonProtocol.isCallerAllowed(lockscreenOnly, TargetScope.SYSTEM_UI.packageName))
        assertTrue(lockscreenOnly.shouldProtectLockscreenPackage("com.tencent.mm"))
        assertFalse(lockscreenOnly.shouldProtectLockscreenPackage("com.ss.android.ugc.aweme"))
        assertFalse(lockscreenOnly.shouldProtectLockscreenPackage(null))

        val excludeConfig = enabledConfig(
            filterMode = AppFilterMode.EXCLUDE_SELECTED,
            filtered = setOf("com.example.public"),
        )
        assertFalse(excludeConfig.shouldProtectLockscreenPackage("com.example.public"))
        assertTrue(excludeConfig.shouldProtectLockscreenPackage("com.tencent.mm"))
        assertTrue(excludeConfig.shouldProtectLockscreenPackage(null))

        val bothDisabled = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = false,
            lockscreenRevealEnabled = false,
        )
        assertFalse(AonProtocol.isCallerAllowed(bothDisabled, TargetScope.SYSTEM_UI.packageName))
    }

    @Test
    fun guardrails_neverStartAuthOnEmptyLockscreenDozingOrSystemFaceUnlock() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)
        val cfg = enabledConfig()

        // Empty lockscreen -> zero camera wakeup
        sm.onEnvironmentChanged(activeLockscreenEnv(hasProtectedNotification = false), cfg)
        assertEquals(State.IDLE_HIDDEN, sm.currentState)
        assertEquals(0, auth.startCount)

        // Dozing / AOD -> zero camera wakeup
        sm.onEnvironmentChanged(activeLockscreenEnv(dozing = true), cfg)
        assertEquals(State.IDLE_HIDDEN, sm.currentState)
        assertEquals(0, auth.startCount)

        // System Face Unlock enabled -> yield cleanly
        sm.onEnvironmentChanged(activeLockscreenEnv(systemFaceUnlockEnabled = true), cfg)
        assertEquals(State.IDLE_HIDDEN, sm.currentState)
        assertEquals(0, auth.startCount)
        assertEquals(
            VisibilityOverride.PASS_THROUGH,
            sm.evaluateNotificationVisibility(cfg, "com.tencent.mm", isAppLocked = false),
        )
    }

    @Test
    fun systemExemptPackagesAndOngoingNotifications_alwaysPassThroughAcrossAllModes() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)
        val allModeCfg = enabledConfig(filterMode = AppFilterMode.ALL, filtered = emptySet())
        val excludeModeCfg = enabledConfig(filterMode = AppFilterMode.EXCLUDE_SELECTED, filtered = setOf("com.foo.bar"))

        sm.onEnvironmentChanged(activeLockscreenEnv(), allModeCfg)
        // Before verification
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(allModeCfg, "android", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(excludeModeCfg, "android", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(allModeCfg, "com.android.systemui", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(allModeCfg, "com.tencent.mm", false, isOngoing = true))

        // After verification: still PASS_THROUGH (never managed or altered)
        auth.lastOnResult?.invoke(1, AonProtocol.AON_RESULT_VERIFIED)
        assertTrue(sm.isOwnerVerified)
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(allModeCfg, "android", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(allModeCfg, "com.android.systemui", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(allModeCfg, "com.tencent.mm", false, isOngoing = true))
    }

    @Test
    fun onceUntilScreenOff_revealsProtectedAppsStopsCameraImmediatelyAndRespectsAppLock() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)
        val cfg = enabledConfig(mode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF)

        sm.onEnvironmentChanged(activeLockscreenEnv(), cfg)
        assertEquals(State.PROBING, sm.currentState)
        assertEquals(1, auth.startCount)
        assertTrue(sm.isAuthRunning)
        assertEquals(AonProtocol.LOCKSCREEN_AUTH_TIMEOUT_MS, timer.lastScheduledDelayMs)

        // Before verification: protected app forced hidden, unselected app untouched, app-locked untouched
        assertEquals(VisibilityOverride.FORCE_HIDE, sm.evaluateNotificationVisibility(cfg, "com.tencent.mm", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(cfg, "com.example.weather", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(cfg, "com.tencent.mm", true))

        // Owner verified -> reveal and immediately cancel AON to save battery
        auth.lastOnResult?.invoke(1, AonProtocol.AON_RESULT_VERIFIED)
        assertEquals(State.REVEALED_ONCE, sm.currentState)
        assertTrue(sm.isOwnerVerified)
        assertFalse(sm.isAuthRunning)
        assertEquals(1, auth.cancelCount)
        assertEquals(0, timer.activeCount)
        assertEquals(listOf(false to "keyguard_entered", true to "owner_verified"), ui.events)

        // After verification: protected app revealed, unselected still pass-through, iManager app-locked NEVER revealed
        assertEquals(VisibilityOverride.FORCE_REVEAL, sm.evaluateNotificationVisibility(cfg, "com.tencent.mm", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(cfg, "com.example.weather", false))
        assertEquals(VisibilityOverride.PASS_THROUGH, sm.evaluateNotificationVisibility(cfg, "com.tencent.mm", true))

        // Screen off resets to hidden
        sm.onScreenOff()
        assertEquals(State.IDLE_HIDDEN, sm.currentState)
        assertFalse(sm.isOwnerVerified)
        assertEquals(false to "screen_off", ui.events.last())
    }

    @Test
    fun continuousGuard_reHidesOnPeeperOrAbsenceReArmsTimeoutAndReRevealsWhenOwnerReturns() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)
        val cfg = enabledConfig(mode = LockscreenRevealMode.CONTINUOUS_GUARD)

        sm.onEnvironmentChanged(activeLockscreenEnv(), cfg)
        assertEquals(State.PROBING, sm.currentState)

        // Owner verified -> stays running in continuous mode, watchdog canceled
        auth.lastOnResult?.invoke(1, AonProtocol.AON_RESULT_VERIFIED)
        assertEquals(State.REVEALED_CONTINUOUS, sm.currentState)
        assertTrue(sm.isOwnerVerified)
        assertTrue(sm.isAuthRunning)
        assertEquals(0, auth.cancelCount)
        assertEquals(0, timer.activeCount)

        // Peeper enters frame (faceCount = 2) -> immediately hide + re-arm 5s watchdog
        auth.lastOnResult?.invoke(2, AonProtocol.AON_RESULT_NOT_OWNER)
        assertEquals(State.PROBING, sm.currentState)
        assertFalse(sm.isOwnerVerified)
        assertTrue(sm.isAuthRunning)
        assertEquals(1, timer.activeCount)
        assertEquals(false to "peeper_detected", ui.events.last())

        // Peeper leaves, owner alone again -> re-reveal immediately
        auth.lastOnResult?.invoke(1, AonProtocol.AON_RESULT_VERIFIED)
        assertEquals(State.REVEALED_CONTINUOUS, sm.currentState)
        assertTrue(sm.isOwnerVerified)
        assertEquals(0, timer.activeCount)
        assertEquals(true to "owner_verified", ui.events.last())

        // Owner walks away -> hide + 5s watchdog fires -> sleeps to save battery
        auth.lastOnResult?.invoke(0, AonProtocol.AON_RESULT_NOT_OWNER)
        assertEquals(State.PROBING, sm.currentState)
        assertEquals(false to "owner_absent", ui.events.last())

        timer.fireActiveTimeouts()
        assertEquals(State.TIMED_OUT_HIDDEN, sm.currentState)
        assertFalse(sm.isAuthRunning)
        assertEquals(1, auth.cancelCount)
    }

    @Test
    fun timeoutSleepsUntilNewNotificationArrivesAndIgnoresStaleCallbacks() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)
        val cfg = enabledConfig()

        sm.onEnvironmentChanged(activeLockscreenEnv(), cfg)
        val staleCallback = auth.lastOnResult!!
        timer.fireActiveTimeouts()
        assertEquals(State.TIMED_OUT_HIDDEN, sm.currentState)
        assertFalse(sm.isAuthRunning)
        assertEquals(1, auth.cancelCount)

        // Stale callback from canceled generation must NOT reveal notifications
        staleCallback.invoke(1, AonProtocol.AON_RESULT_VERIFIED)
        assertEquals(State.TIMED_OUT_HIDDEN, sm.currentState)
        assertFalse(sm.isOwnerVerified)
        assertEquals(listOf(false to "keyguard_entered"), ui.events)

        // New protected notification wakes up probing cleanly
        sm.onProtectedNotificationPosted(cfg)
        assertEquals(State.PROBING, sm.currentState)
        assertEquals(2, auth.startCount)
        assertTrue(sm.isAuthRunning)
    }

    @Test
    fun liveConfigSwitchingAndKeyguardDismiss_manageAuthLifecycleCleanly() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)

        val continuousCfg = enabledConfig(mode = LockscreenRevealMode.CONTINUOUS_GUARD)
        sm.onEnvironmentChanged(activeLockscreenEnv(), continuousCfg)
        auth.lastOnResult?.invoke(1, AonProtocol.AON_RESULT_VERIFIED)
        assertEquals(State.REVEALED_CONTINUOUS, sm.currentState)
        assertTrue(sm.isAuthRunning)

        // Switch continuous -> once while revealed: stops camera, keeps revealed
        val onceCfg = enabledConfig(mode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF)
        sm.onConfigUpdated(onceCfg)
        assertEquals(State.REVEALED_ONCE, sm.currentState)
        assertFalse(sm.isAuthRunning)
        assertEquals(1, auth.cancelCount)

        // Switch once -> continuous while revealed: restarts AON, stays revealed
        sm.onConfigUpdated(continuousCfg)
        assertEquals(State.REVEALED_CONTINUOUS, sm.currentState)
        assertTrue(sm.isAuthRunning)
        assertEquals(2, auth.startCount)

        // Fingerprint unlock dismisses keyguard -> stops AON and resets state
        sm.onKeyguardDismissed()
        assertEquals(State.IDLE_HIDDEN, sm.currentState)
        assertFalse(sm.isAuthRunning)
        assertEquals(2, auth.cancelCount)
        assertEquals(false to "keyguard_dismissed", ui.events.last())
        assertEquals(
            VisibilityOverride.PASS_THROUGH,
            sm.evaluateNotificationVisibility(continuousCfg, "com.tencent.mm", false),
        )
    }

    @Test
    fun authErrorOrUnavailable_failsSafelyWithoutTightRetryLoop() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)
        val cfg = enabledConfig(mode = LockscreenRevealMode.CONTINUOUS_GUARD)

        auth.startShouldSucceed = false
        sm.onEnvironmentChanged(activeLockscreenEnv(), cfg)
        assertEquals(State.TIMED_OUT_HIDDEN, sm.currentState)
        assertFalse(sm.isAuthRunning)

        // Recover when service becomes available and new notification arrives, then error mid-session
        auth.startShouldSucceed = true
        sm.onProtectedNotificationPosted(cfg)
        auth.lastOnResult?.invoke(1, AonProtocol.AON_RESULT_VERIFIED)
        assertEquals(State.REVEALED_CONTINUOUS, sm.currentState)

        auth.lastOnError?.invoke(AonProtocol.ERROR_HW_NOT_AVAILABLE)
        assertEquals(State.TIMED_OUT_HIDDEN, sm.currentState)
        assertFalse(sm.isOwnerVerified)
        assertFalse(sm.isAuthRunning)
        assertEquals(false to "auth_error_${AonProtocol.ERROR_HW_NOT_AVAILABLE}", ui.events.last())
    }

    @Test
    fun lockingScreenWithProtectedNotification_refreshesHiddenImmediatelyWithoutWakingCamera() {
        val auth = FakeAuthClient()
        val ui = RecordingUiBridge()
        val timer = FakeTimer()
        val sm = LockscreenRevealStateMachine(auth, ui, timer)
        val cfg = enabledConfig(mode = LockscreenRevealMode.CONTINUOUS_GUARD)

        // Start unlocked -> then lock screen while screen is turning off (interactive = false)
        sm.onEnvironmentChanged(activeLockscreenEnv(keyguardShowing = false, interactive = true), cfg)
        assertTrue(ui.events.isEmpty())

        sm.onEnvironmentChanged(activeLockscreenEnv(keyguardShowing = true, interactive = false), cfg)
        assertEquals(State.IDLE_HIDDEN, sm.currentState)
        assertEquals(0, auth.startCount)
        assertEquals(listOf(false to "keyguard_entered"), ui.events)
        assertEquals(
            VisibilityOverride.FORCE_HIDE,
            sm.evaluateNotificationVisibility(cfg, "com.tencent.mm", isAppLocked = false),
        )
        assertEquals(
            VisibilityOverride.PASS_THROUGH,
            sm.evaluateNotificationVisibility(cfg, "com.tencent.mobileqq", isAppLocked = false),
        )
    }

    @Test
    fun steadyRedactionAndPublicLayoutKeepAlive_preventRebindChurnOnLockscreenAndReleaseOnPassThrough() {
        // Protected notifications keep redaction stably PUBLIC across FORCE_HIDE <-> FORCE_REVEAL
        assertTrue(LockscreenRevealStateMachine.shouldKeepPublicRedactionBound(VisibilityOverride.FORCE_HIDE))
        assertTrue(LockscreenRevealStateMachine.shouldKeepPublicRedactionBound(VisibilityOverride.FORCE_REVEAL))
        assertFalse(LockscreenRevealStateMachine.shouldKeepPublicRedactionBound(VisibilityOverride.PASS_THROUGH))

        // Block setNeedsRedaction(false) while protected on lockscreen so mPublicLayout stays warm
        assertTrue(LockscreenRevealStateMachine.shouldBlockRedactionRelease(VisibilityOverride.FORCE_HIDE, needsRedactionArg = false))
        assertTrue(LockscreenRevealStateMachine.shouldBlockRedactionRelease(VisibilityOverride.FORCE_REVEAL, needsRedactionArg = false))
        // Never block setNeedsRedaction(true)
        assertFalse(LockscreenRevealStateMachine.shouldBlockRedactionRelease(VisibilityOverride.FORCE_HIDE, needsRedactionArg = true))
        assertFalse(LockscreenRevealStateMachine.shouldBlockRedactionRelease(VisibilityOverride.FORCE_REVEAL, needsRedactionArg = true))
        // Always release normally once unlocked or for unselected/exempt apps (PASS_THROUGH)
        assertFalse(LockscreenRevealStateMachine.shouldBlockRedactionRelease(VisibilityOverride.PASS_THROUGH, needsRedactionArg = false))
        assertFalse(LockscreenRevealStateMachine.shouldBlockRedactionRelease(VisibilityOverride.PASS_THROUGH, needsRedactionArg = true))
    }

    @Test
    fun resolveHideSensitiveArg_onlyOverridesToFalseOnForceReveal() {
        // FORCE_REVEAL clears hideSensitive so (hideSensitive && mSensitive) never blocks isShowingPublic()==false
        assertFalse(LockscreenRevealStateMachine.resolveHideSensitiveArg(VisibilityOverride.FORCE_REVEAL, originalHideSensitive = true))
        assertFalse(LockscreenRevealStateMachine.resolveHideSensitiveArg(VisibilityOverride.FORCE_REVEAL, originalHideSensitive = false))

        // FORCE_HIDE and PASS_THROUGH preserve caller's original hideSensitive argument
        assertTrue(LockscreenRevealStateMachine.resolveHideSensitiveArg(VisibilityOverride.FORCE_HIDE, originalHideSensitive = true))
        assertFalse(LockscreenRevealStateMachine.resolveHideSensitiveArg(VisibilityOverride.FORCE_HIDE, originalHideSensitive = false))
        assertTrue(LockscreenRevealStateMachine.resolveHideSensitiveArg(VisibilityOverride.PASS_THROUGH, originalHideSensitive = true))
        assertFalse(LockscreenRevealStateMachine.resolveHideSensitiveArg(VisibilityOverride.PASS_THROUGH, originalHideSensitive = false))
    }

    @Test
    fun isInstantHideReason_enforcesZeroMsHideForSecurityResetsAndAnimatesRevealAndGuardTransitions() {
        // Security-critical lockscreen resets must snap immediately (0ms)
        assertTrue(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "screen_off"))
        assertTrue(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "dozing"))
        assertTrue(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "keyguard_entered"))

        // Never instant-reset when revealing
        assertFalse(LockscreenRevealStateMachine.isInstantHideReason(revealed = true, reason = "owner_verified"))
        assertFalse(LockscreenRevealStateMachine.isInstantHideReason(revealed = true, reason = "screen_off"))

        // Live lockscreen reveal/re-hide transitions use native spring + 360ms cross-fade pipeline
        assertFalse(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "owner_absent"))
        assertFalse(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "peeper_detected"))
        assertFalse(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "timeout"))
        assertFalse(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "config_disabled"))
        assertFalse(LockscreenRevealStateMachine.isInstantHideReason(revealed = false, reason = "keyguard_dismissed"))
    }
}
