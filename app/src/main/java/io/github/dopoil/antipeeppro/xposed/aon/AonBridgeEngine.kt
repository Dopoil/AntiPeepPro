package io.github.dopoil.antipeeppro.xposed.aon

import android.os.Handler
import android.os.SystemClock
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.config.MultiFaceStrategy
import io.github.dopoil.antipeeppro.xposed.ModuleLog

interface ScheduledTask {
    fun cancel()
}

interface BridgeScheduler {
    fun nowMs(): Long
    fun post(action: () -> Unit)
    fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask
}

class HandlerBridgeScheduler(private val handler: Handler) : BridgeScheduler {
    override fun nowMs(): Long = SystemClock.elapsedRealtime()

    override fun post(action: () -> Unit) {
        handler.post(action)
    }

    override fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
        return object : ScheduledTask {
            override fun cancel() {
                handler.removeCallbacks(runnable)
            }
        }
    }
}

interface BridgeLogger {
    fun d(msg: String)
    fun i(msg: String)
    fun w(msg: String)
}

object ModuleBridgeLogger : BridgeLogger {
    override fun d(msg: String) = ModuleLog.d(msg)
    override fun i(msg: String) = ModuleLog.i(msg)
    override fun w(msg: String) = ModuleLog.w(msg)
}

/**
 * Unified 2D-FaceManager -> vivo AON bridge engine running inside {@code system_server},
 * with optional Phase 4 time-sliced Camera2 ISP hardware multi-face detection.
 *
 * Key invariants:
 * - Single-threaded state transitions serialized on [scheduler].
 * - Single active camera user at any instant (either [FaceAuthBackend] OR [MultiFaceProbe], never both).
 * - Native vivo AON callback polarity: verified = (1, 0, 0), absent = (0, 1, 0),
 *   multi-face peeping = (faceCount, 1, 0), error = onError(code, AON_WORK_FACE = 1).
 * - Hide grace window ([ConfigSnapshot.hideGraceMs]) suppresses blink flicker for absence,
 *   while multi-face peeping (>= 2 faces) hides immediately with zero grace delay.
 * - Immediate stop on screen off, dead binder, fatal hardware error, or face lockout.
 */
class AonBridgeEngine(
    private val backend: FaceAuthBackend,
    private val scheduler: BridgeScheduler,
    private val configProvider: () -> ConfigSnapshot,
    private val logger: BridgeLogger = ModuleBridgeLogger,
    private val multiFaceProbe: MultiFaceProbe? = null,
) {
    private enum class ReportedState {
        UNKNOWN,
        VERIFIED,
        HIDDEN,
    }

    private class ClientSession(
        val token: Any,
        val callback: AonClientCallback,
        val requestedUserId: Int,
        val effectiveUserId: Int,
        val opPackageName: String,
        var hasSucceeded: Boolean = false,
        var lastSuccessAtMs: Long = 0L,
        var reportedState: ReportedState = ReportedState.UNKNOWN,
        var unlinkDeath: (() -> Unit)? = null,
    )

    private class ActiveAttempt(
        val id: Long,
        val userId: Int,
        var cancelHandle: CancelHandle? = null,
        var isSelfCanceled: Boolean = false,
    )

    private val sessions = LinkedHashMap<Any, ClientSession>()
    private var activeAttempt: ActiveAttempt? = null
    private var nextAttemptId: Long = 0L
    private var pollTask: ScheduledTask? = null
    private var timeoutTask: ScheduledTask? = null
    private var consecutiveFailures: Int = 0
    private var consecutivePreemptions: Int = 0
    private var lastGlobalSuccessUserId: Int = -1
    private var lastGlobalSuccessAtMs: Long = 0L

    // Phase 4 time-sliced multi-face probe state
    private var multiFaceGapTask: ScheduledTask? = null
    private var activeMultiFaceHandle: CancelHandle? = null
    private var activeMultiFaceProbeId: Long = -1L
    private var activeMultiFaceUserId: Int = -1
    private var activeMultiFaceRetried: Boolean = false
    private var multiFaceCooldownUntilMs: Long = 0L
    private var lastMultiFaceDetectedAtMs: Long = 0L

    fun hasEnrolledFaces(userId: Int): Boolean {
        return backend.hasEnrolledFaces(userId)
    }

    fun startSession(
        token: Any,
        callback: AonClientCallback,
        userId: Int,
        opPackageName: String?,
    ) {
        val pkg = opPackageName?.takeIf { it.isNotBlank() } ?: "unknown"
        scheduler.post {
            startSessionInternal(token, callback, userId, pkg)
        }
    }

    fun cancelSession(token: Any, opPackageName: String? = null) {
        scheduler.post {
            cancelSessionInternal(token, opPackageName ?: "cancel")
        }
    }

    fun onConfigChanged(config: ConfigSnapshot) {
        scheduler.post {
            reconcileSessionsWithConfig(config)
            if (!config.multiFaceEnabled && isMultiFaceInFlight()) {
                val userId = activeMultiFaceUserId
                cancelMultiFaceStage()
                if (userId >= 0 && sessions.isNotEmpty()) {
                    completeOwnerVerified(userId, faceCount = 1)
                }
            }
        }
    }

    private fun isMultiFaceInFlight(): Boolean {
        return multiFaceGapTask != null || activeMultiFaceHandle != null
    }

    private fun isCycleInFlight(): Boolean {
        return activeAttempt != null || isMultiFaceInFlight()
    }

    private fun startSessionInternal(
        token: Any,
        callback: AonClientCallback,
        userId: Int,
        opPackageName: String,
    ) {
        val cfg = configProvider()
        if (!AonProtocol.isCallerAllowed(cfg, opPackageName)) {
            removeSession(token)
            logger.d("AON start bypassed (disabled for $opPackageName); allowing content")
            callback.onAuthentication(1, AonProtocol.AON_RESULT_VERIFIED, 0)
            stopIfIdle()
            return
        }

        if (!backend.isInteractive()) {
            removeSession(token)
            logger.d("AON start skipped (screen off) for $opPackageName")
            callback.onError(AonProtocol.ERROR_CANCELED, AonProtocol.AON_WORK_FACE)
            stopIfIdle()
            return
        }

        if (!backend.hasEnrolledFaces(userId)) {
            removeSession(token)
            logger.w("AON start rejected: no enrolled 2D face for userId=$userId ($opPackageName)")
            callback.onError(AonProtocol.ERROR_FACE_NOT_REGISTER, AonProtocol.AON_WORK_FACE)
            stopIfIdle()
            return
        }

        val effectiveUserId = backend.resolveEffectiveUserId(userId)
        removeSession(token)

        val unlink = callback.attachDeathRecipient {
            cancelSession(token, "binderDied:$opPackageName")
        }
        if (unlink == null) {
            logger.d("AON start skipped (binder already dead) for $opPackageName")
            stopIfIdle()
            return
        }

        val session = ClientSession(
            token = token,
            callback = callback,
            requestedUserId = userId,
            effectiveUserId = effectiveUserId,
            opPackageName = opPackageName,
            unlinkDeath = unlink,
        )
        sessions[token] = session

        val now = scheduler.nowMs()
        // When multi-face anti-peep is enabled, skip the cached fast-path so every newly arriving
        // notification/session waits for a fresh multi-face scan before revealing details.
        if (!cfg.multiFaceEnabled &&
            lastGlobalSuccessUserId == effectiveUserId &&
            lastGlobalSuccessAtMs > 0L &&
            now - lastGlobalSuccessAtMs < cfg.recheckIntervalMs / 2L
        ) {
            if (deliverAuth(session, faceCount = 1, result = AonProtocol.AON_RESULT_VERIFIED)) {
                session.hasSucceeded = true
                session.lastSuccessAtMs = lastGlobalSuccessAtMs
                session.reportedState = ReportedState.VERIFIED
            } else {
                removeSession(token)
                stopIfIdle()
                return
            }
        }

        logger.d(
            "AON session started: pkg=$opPackageName userId=$userId(eff=$effectiveUserId) " +
                "activeSessions=${sessions.size}"
        )

        if (!isCycleInFlight()) {
            cancelPollTimer()
            consecutivePreemptions = 0
            startNextAttempt()
        } else {
            val current = activeAttempt
            if (current != null && current.userId != effectiveUserId && sessions.size == 1) {
                cancelActiveAttempt()
                cancelPollTimer()
                consecutivePreemptions = 0
                startNextAttempt()
            }
        }
    }

    private fun cancelSessionInternal(token: Any, reason: String) {
        val removed = removeSession(token) ?: return
        logger.d(
            "AON session canceled: pkg=${removed.opPackageName} reason=$reason " +
                "remaining=${sessions.size}"
        )
        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        val current = activeAttempt
        if (current != null &&
            current.userId == removed.effectiveUserId &&
            sessions.values.none { it.effectiveUserId == current.userId }
        ) {
            cancelActiveAttempt()
            cancelPollTimer()
            startNextAttempt()
        } else if (isMultiFaceInFlight() &&
            activeMultiFaceUserId == removed.effectiveUserId &&
            sessions.values.none { it.effectiveUserId == activeMultiFaceUserId }
        ) {
            cancelMultiFaceStage()
            cancelPollTimer()
            startNextAttempt()
        }
    }

    private fun reconcileSessionsWithConfig(cfg: ConfigSnapshot) {
        if (sessions.isEmpty()) return
        val toDisable = sessions.values.filter { !AonProtocol.isCallerAllowed(cfg, it.opPackageName) }
        for (session in toDisable) {
            removeSession(session.token)
            logger.d("AON session disabled live for ${session.opPackageName}; allowing content")
            session.callback.onAuthentication(1, AonProtocol.AON_RESULT_VERIFIED, 0)
        }
        stopIfIdle()
    }

    private fun startNextAttempt() {
        cancelPollTimer()
        cancelMultiFaceStage()
        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }

        val cfg = configProvider()
        reconcileSessionsWithConfig(cfg)
        if (sessions.isEmpty()) return

        if (!backend.isInteractive()) {
            logger.d("Screen off detected before AON attempt; stopping ${sessions.size} session(s)")
            abortAllSessionsWithError(AonProtocol.ERROR_CANCELED)
            return
        }

        val targetUserId = sessions.values.last().effectiveUserId
        val attemptId = ++nextAttemptId
        val attempt = ActiveAttempt(id = attemptId, userId = targetUserId)
        activeAttempt = attempt

        val userSessions = sessions.values.filter { it.effectiveUserId == targetUserId }
        val isPresenceRecheck = userSessions.isNotEmpty() &&
            userSessions.all { it.reportedState == ReportedState.VERIFIED }
        val watchdogMs = if (isPresenceRecheck) {
            minOf(cfg.initialTimeoutMs.toLong(), AonProtocol.RECHECK_ATTEMPT_TIMEOUT_MS)
        } else {
            cfg.initialTimeoutMs.toLong()
        }

        cancelTimeoutTimer()
        timeoutTask = scheduler.postDelayed(watchdogMs) {
            onAttemptTimedOut(attemptId)
        }

        val listener = object : FaceAuthListener {
            override fun onSucceeded() {
                scheduler.post { onAttemptSucceeded(attemptId) }
            }

            override fun onFailed() {
                scheduler.post { onAttemptFailed(attemptId) }
            }

            override fun onError(errorCode: Int, errString: CharSequence?) {
                scheduler.post { onAttemptError(attemptId, errorCode, errString) }
            }
        }

        attempt.cancelHandle = backend.authenticate(targetUserId, listener)
    }

    private fun onAttemptSucceeded(attemptId: Long) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        activeAttempt = null
        cancelTimeoutTimer()

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        if (!backend.isInteractive()) {
            abortAllSessionsWithError(AonProtocol.ERROR_CANCELED)
            return
        }

        val now = scheduler.nowMs()
        val cfg = configProvider()
        val probe = multiFaceProbe
        val shouldProbeMultiFace = cfg.multiFaceEnabled &&
            probe != null &&
            probe.isSupported() &&
            now >= multiFaceCooldownUntilMs

        if (!shouldProbeMultiFace) {
            completeOwnerVerified(attempt.userId, faceCount = 1)
            return
        }

        if (cfg.multiFaceStrategy == MultiFaceStrategy.FAST_OPTIMISTIC) {
            val peeperRecentlyActive = (lastMultiFaceDetectedAtMs > 0L &&
                now - lastMultiFaceDetectedAtMs < AonProtocol.MULTI_FACE_RECENT_PEEPER_WINDOW_MS) ||
                sessions.values.any { it.effectiveUserId == attempt.userId && it.reportedState == ReportedState.HIDDEN }
            if (!peeperRecentlyActive) {
                deliverOptimisticVerified(attempt.userId, now)
                if (sessions.isEmpty()) {
                    stopIfIdle()
                    return
                }
            }
        }

        // Time-sliced Phase 4: wait briefly for Face HAL to release front camera, then run YuNet+ISP count.
        val probeId = ++nextAttemptId
        activeMultiFaceProbeId = probeId
        activeMultiFaceUserId = attempt.userId
        activeMultiFaceRetried = false
        scheduleMultiFaceProbeLaunch(
            probeId = probeId,
            userId = attempt.userId,
            probe = probe,
            delayMs = AonProtocol.MULTI_FACE_RELEASE_GAP_MS,
        )
    }

    private fun scheduleMultiFaceProbeLaunch(
        probeId: Long,
        userId: Int,
        probe: MultiFaceProbe,
        delayMs: Long,
    ) {
        multiFaceGapTask?.cancel()
        multiFaceGapTask = scheduler.postDelayed(delayMs) {
            multiFaceGapTask = null
            if (activeMultiFaceProbeId != probeId) return@postDelayed
            if (sessions.isEmpty()) {
                stopIfIdle()
                return@postDelayed
            }
            if (!backend.isInteractive()) {
                abortAllSessionsWithError(AonProtocol.ERROR_CANCELED)
                return@postDelayed
            }
            if (!configProvider().multiFaceEnabled) {
                activeMultiFaceProbeId = -1L
                activeMultiFaceUserId = -1
                activeMultiFaceRetried = false
                completeOwnerVerified(userId, faceCount = 1)
                return@postDelayed
            }

            activeMultiFaceHandle = probe.probe { result ->
                scheduler.post { onMultiFaceProbeResult(probeId, userId, result) }
            }
        }
    }

    private fun deliverOptimisticVerified(userId: Int, now: Long) {
        consecutiveFailures = 0
        consecutivePreemptions = 0
        lastGlobalSuccessUserId = userId
        lastGlobalSuccessAtMs = now

        val deadTokens = mutableListOf<Any>()
        for (session in sessions.values) {
            if (session.effectiveUserId != userId) continue
            session.hasSucceeded = true
            session.lastSuccessAtMs = now
            if (session.reportedState != ReportedState.VERIFIED) {
                if (deliverAuth(session, faceCount = 1, result = AonProtocol.AON_RESULT_VERIFIED)) {
                    session.reportedState = ReportedState.VERIFIED
                } else {
                    deadTokens += session.token
                }
            }
        }
        deadTokens.forEach { removeSession(it) }
    }

    private fun onMultiFaceProbeResult(probeId: Long, userId: Int, result: MultiFaceResult) {
        if (activeMultiFaceProbeId != probeId) return
        activeMultiFaceHandle = null

        if (sessions.isEmpty()) {
            activeMultiFaceProbeId = -1L
            activeMultiFaceUserId = -1
            activeMultiFaceRetried = false
            stopIfIdle()
            return
        }
        if (!backend.isInteractive()) {
            activeMultiFaceProbeId = -1L
            activeMultiFaceUserId = -1
            activeMultiFaceRetried = false
            abortAllSessionsWithError(AonProtocol.ERROR_CANCELED)
            return
        }

        if (result is MultiFaceResult.Unavailable && result.isRetryableBusy && !activeMultiFaceRetried) {
            val cfg = configProvider()
            val probe = multiFaceProbe
            if (cfg.multiFaceEnabled && probe != null) {
                activeMultiFaceRetried = true
                logger.d(
                    "Multi-face probe camera busy (${result.reason}); retrying once after " +
                        "${AonProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS}ms"
                )
                scheduleMultiFaceProbeLaunch(
                    probeId = probeId,
                    userId = userId,
                    probe = probe,
                    delayMs = AonProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS,
                )
                return
            }
        }

        activeMultiFaceProbeId = -1L
        activeMultiFaceUserId = -1
        activeMultiFaceRetried = false

        when (result) {
            is MultiFaceResult.MultiFaceDetected -> {
                logger.d("Multi-face peeping detected (faces=${result.faceCount}); hiding immediately")
                lastMultiFaceDetectedAtMs = scheduler.nowMs()
                consecutiveFailures = 0
                consecutivePreemptions = 0
                lastGlobalSuccessAtMs = 0L

                val deadTokens = mutableListOf<Any>()
                for (session in sessions.values) {
                    if (session.effectiveUserId != userId) continue
                    if (session.reportedState != ReportedState.HIDDEN) {
                        if (deliverAuth(session, faceCount = result.faceCount, result = AonProtocol.AON_RESULT_NOT_OWNER)) {
                            session.reportedState = ReportedState.HIDDEN
                        } else {
                            deadTokens += session.token
                        }
                    }
                }
                deadTokens.forEach { removeSession(it) }
                if (sessions.isEmpty()) {
                    stopIfIdle()
                    return
                }
                scheduleNextPoll(configProvider().recheckIntervalMs.toLong())
            }
            is MultiFaceResult.SingleOrNoFace -> {
                val nextPollOverride = if (result.faceCount == 0) {
                    minOf(configProvider().recheckIntervalMs.toLong(), AonProtocol.RECHECK_NO_FACE_FAST_POLL_MS)
                } else {
                    null
                }
                completeOwnerVerified(
                    userId = userId,
                    faceCount = 1,
                    nextPollDelayOverrideMs = nextPollOverride,
                )
            }
            is MultiFaceResult.Unavailable -> {
                val now = scheduler.nowMs()
                val cooldown = if (result.isPermissionError) {
                    AonProtocol.MULTI_FACE_PERMISSION_COOLDOWN_MS
                } else {
                    AonProtocol.MULTI_FACE_BUSY_COOLDOWN_MS
                }
                multiFaceCooldownUntilMs = now + cooldown
                logger.w(
                    "Multi-face probe unavailable (${result.reason}); falling back to 2D owner verdict " +
                        "for ${cooldown}ms"
                )
                completeOwnerVerified(userId, faceCount = 1)
            }
        }
    }

    private fun completeOwnerVerified(
        userId: Int,
        faceCount: Int,
        nextPollDelayOverrideMs: Long? = null,
    ) {
        val now = scheduler.nowMs()
        val cfg = configProvider()
        lastMultiFaceDetectedAtMs = 0L
        consecutiveFailures = 0
        consecutivePreemptions = 0
        lastGlobalSuccessUserId = userId
        lastGlobalSuccessAtMs = now

        val deadTokens = mutableListOf<Any>()
        for (session in sessions.values) {
            if (session.effectiveUserId != userId) continue
            session.hasSucceeded = true
            session.lastSuccessAtMs = now
            if (session.reportedState != ReportedState.VERIFIED) {
                if (deliverAuth(session, faceCount = faceCount, result = AonProtocol.AON_RESULT_VERIFIED)) {
                    session.reportedState = ReportedState.VERIFIED
                } else {
                    deadTokens += session.token
                }
            }
        }
        deadTokens.forEach { removeSession(it) }

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        if (!backend.isInteractive()) {
            abortAllSessionsWithError(AonProtocol.ERROR_CANCELED)
            return
        }

        scheduleNextPoll(nextPollDelayOverrideMs ?: cfg.recheckIntervalMs.toLong())
    }

    private fun onAttemptFailed(attemptId: Long) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        activeAttempt = null
        cancelTimeoutTimer()
        processNonFatalFailure(attempt.userId, reason = "face_not_matched")
    }

    private fun onAttemptTimedOut(attemptId: Long) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        attempt.isSelfCanceled = true
        attempt.cancelHandle?.cancel()
        activeAttempt = null
        cancelTimeoutTimer()
        processNonFatalFailure(attempt.userId, reason = "watchdog_timeout")
    }

    private fun onAttemptError(attemptId: Long, errorCode: Int, errString: CharSequence?) {
        val attempt = activeAttempt ?: return
        if (attempt.id != attemptId) return
        if (attempt.isSelfCanceled) {
            activeAttempt = null
            cancelTimeoutTimer()
            return
        }
        activeAttempt = null
        cancelTimeoutTimer()

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }

        when {
            errorCode == AonProtocol.FACE_ERROR_TIMEOUT -> {
                processNonFatalFailure(attempt.userId, reason = "hal_timeout")
            }
            AonProtocol.isFatalFaceError(errorCode) -> {
                val aonError = AonProtocol.mapFaceErrorToAonError(errorCode)
                logger.w(
                    "Fatal FaceManager error=$errorCode ($errString); stopping AON sessions " +
                        "for userId=${attempt.userId} with aonError=$aonError"
                )
                abortUserSessionsWithError(attempt.userId, aonError)
                if (sessions.isNotEmpty()) {
                    startNextAttempt()
                } else {
                    stopIfIdle()
                }
            }
            errorCode == AonProtocol.FACE_ERROR_CANCELED ||
                errorCode == AonProtocol.FACE_ERROR_USER_CANCELED -> {
                consecutivePreemptions++
                logger.d(
                    "FaceManager externally canceled (err=$errorCode, count=$consecutivePreemptions)"
                )
                if (consecutivePreemptions > AonProtocol.MAX_EXTERNAL_PREEMPTIONS) {
                    logger.w("Too many external FaceManager preemptions; yielding gracefully")
                    abortUserSessionsWithError(attempt.userId, AonProtocol.ERROR_AUTHENTICATE_CANCELED)
                    stopIfIdle()
                } else if (!backend.isInteractive()) {
                    abortAllSessionsWithError(AonProtocol.ERROR_CANCELED)
                } else {
                    val cfg = configProvider()
                    val cooldown = maxOf(
                        cfg.backoffMaxMs.toLong(),
                        AonProtocol.MIN_PREEMPT_COOLDOWN_MS,
                    )
                    scheduleNextPoll(cooldown)
                }
            }
            else -> {
                logger.d("Transient FaceManager error=$errorCode ($errString)")
                processNonFatalFailure(attempt.userId, reason = "face_error_$errorCode")
            }
        }
    }

    private fun processNonFatalFailure(userId: Int, reason: String) {
        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }

        val now = scheduler.nowMs()
        val cfg = configProvider()
        consecutiveFailures++
        var anyInGraceWindow = false
        val deadTokens = mutableListOf<Any>()

        val isFullTimeout = reason == "watchdog_timeout" || reason == "hal_timeout"
        for (session in sessions.values) {
            if (session.effectiveUserId != userId) continue
            // A full presence-recheck timeout (zero owner match across RECHECK_ATTEMPT_TIMEOUT_MS)
            // confirms the owner left the frame rather than a momentary blink, so bypass hideGraceMs.
            val inGrace = !isFullTimeout &&
                session.hasSucceeded &&
                (now - session.lastSuccessAtMs < cfg.hideGraceMs)
            if (inGrace) {
                anyInGraceWindow = true
                continue
            }
            if (session.reportedState != ReportedState.HIDDEN) {
                if (deliverAuth(session, faceCount = 0, result = AonProtocol.AON_RESULT_NOT_OWNER)) {
                    session.reportedState = ReportedState.HIDDEN
                } else {
                    deadTokens += session.token
                }
            }
        }
        deadTokens.forEach { removeSession(it) }

        if (sessions.isEmpty()) {
            stopIfIdle()
            return
        }
        if (!backend.isInteractive()) {
            abortAllSessionsWithError(AonProtocol.ERROR_CANCELED)
            return
        }

        val retryDelayMs = AonProtocol.computeRetryDelayMs(
            consecutiveFailures = consecutiveFailures,
            inGraceWindow = anyInGraceWindow,
            config = cfg,
        )
        logger.d(
            "AON non-fatal failure ($reason) count=$consecutiveFailures inGrace=$anyInGraceWindow " +
                "nextRetry=${retryDelayMs}ms"
        )
        scheduleNextPoll(retryDelayMs)
    }

    private fun deliverAuth(session: ClientSession, faceCount: Int, result: Int): Boolean {
        val ok = session.callback.onAuthentication(faceCount, result, 0)
        if (!ok) {
            logger.d("Removing dead AON client: ${session.opPackageName}")
        }
        return ok
    }

    private fun abortUserSessionsWithError(userId: Int, aonError: Int) {
        val targets = sessions.values.filter { it.effectiveUserId == userId }
        for (session in targets) {
            removeSession(session.token)
            session.callback.onError(aonError, AonProtocol.AON_WORK_FACE)
        }
    }

    private fun abortAllSessionsWithError(aonError: Int) {
        val snapshot = sessions.values.toList()
        for (session in snapshot) {
            removeSession(session.token)
            session.callback.onError(aonError, AonProtocol.AON_WORK_FACE)
        }
        stopIfIdle()
    }

    private fun removeSession(token: Any): ClientSession? {
        val removed = sessions.remove(token) ?: return null
        removed.unlinkDeath?.invoke()
        removed.unlinkDeath = null
        return removed
    }

    private fun scheduleNextPoll(delayMs: Long) {
        cancelPollTimer()
        pollTask = scheduler.postDelayed(delayMs) {
            startNextAttempt()
        }
    }

    private fun cancelActiveAttempt() {
        val current = activeAttempt ?: return
        current.isSelfCanceled = true
        current.cancelHandle?.cancel()
        activeAttempt = null
        cancelTimeoutTimer()
    }

    private fun cancelMultiFaceStage() {
        multiFaceGapTask?.cancel()
        multiFaceGapTask = null
        activeMultiFaceHandle?.cancel()
        activeMultiFaceHandle = null
        activeMultiFaceProbeId = -1L
        activeMultiFaceUserId = -1
        activeMultiFaceRetried = false
    }

    private fun cancelPollTimer() {
        pollTask?.cancel()
        pollTask = null
    }

    private fun cancelTimeoutTimer() {
        timeoutTask?.cancel()
        timeoutTask = null
    }

    private fun stopIfIdle() {
        if (sessions.isNotEmpty()) return
        cancelActiveAttempt()
        cancelMultiFaceStage()
        cancelPollTimer()
        cancelTimeoutTimer()
        consecutiveFailures = 0
        consecutivePreemptions = 0
    }
}
