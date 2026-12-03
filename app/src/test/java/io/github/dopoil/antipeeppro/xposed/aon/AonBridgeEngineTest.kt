package io.github.dopoil.antipeeppro.xposed.aon

import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.AonBackendMode
import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.config.MultiFaceStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue

class AonBridgeEngineTest {

    private class FakeScheduler : BridgeScheduler {
        private data class Entry(
            val runAtMs: Long,
            val seq: Long,
            val action: () -> Unit,
            var canceled: Boolean = false,
        ) : Comparable<Entry> {
            override fun compareTo(other: Entry): Int {
                val cmp = runAtMs.compareTo(other.runAtMs)
                return if (cmp != 0) cmp else seq.compareTo(other.seq)
            }
        }

        private var clockMs: Long = 1000L
        private var seqCounter: Long = 0L
        private val queue = PriorityQueue<Entry>()

        override fun nowMs(): Long = clockMs

        override fun post(action: () -> Unit) {
            queue.add(Entry(clockMs, ++seqCounter, action))
        }

        override fun postDelayed(delayMs: Long, action: () -> Unit): ScheduledTask {
            val entry = Entry(clockMs + delayMs.coerceAtLeast(0L), ++seqCounter, action)
            queue.add(entry)
            return object : ScheduledTask {
                override fun cancel() {
                    entry.canceled = true
                }
            }
        }

        fun drainNow() {
            while (true) {
                val next = queue.peek() ?: break
                if (next.runAtMs > clockMs) break
                queue.poll()
                if (!next.canceled) {
                    next.action()
                }
            }
        }

        fun advanceBy(deltaMs: Long) {
            val target = clockMs + deltaMs
            while (true) {
                val next = queue.peek() ?: break
                if (next.runAtMs > target) break
                queue.poll()
                if (!next.canceled) {
                    clockMs = next.runAtMs
                    next.action()
                }
            }
            clockMs = target
        }

        fun pendingCount(): Int = queue.count { !it.canceled }
    }

    private class FakeCancelHandle : CancelHandle {
        override var isCanceled: Boolean = false
        override fun cancel() {
            isCanceled = true
        }
    }

    private data class AuthAttemptCall(
        val userId: Int,
        val handle: FakeCancelHandle,
        val listener: FaceAuthListener,
    )

    private class FakeBackend : FaceAuthBackend {
        var interactive: Boolean = true
        val enrolledUsers = mutableSetOf(0)
        val attempts = mutableListOf<AuthAttemptCall>()

        override fun hasEnrolledFaces(userId: Int): Boolean {
            if (userId in enrolledUsers) return true
            return userId == AonProtocol.VIVO_CLONE_USER_ID && 0 in enrolledUsers
        }

        override fun resolveEffectiveUserId(requestedUserId: Int): Int {
            if (requestedUserId == AonProtocol.VIVO_CLONE_USER_ID &&
                requestedUserId !in enrolledUsers &&
                0 in enrolledUsers
            ) {
                return 0
            }
            return requestedUserId
        }

        override fun isInteractive(): Boolean = interactive

        override fun authenticate(userId: Int, listener: FaceAuthListener): CancelHandle {
            val handle = FakeCancelHandle()
            attempts += AuthAttemptCall(userId, handle, listener)
            return handle
        }

        fun latest(): AuthAttemptCall = attempts.last()
    }

    private data class AuthEvent(val faceCount: Int, val result: Int, val other: Int)
    private data class ErrorEvent(val error: Int, val workType: Int)

    private class RecordingCallback(var alive: Boolean = true) : AonClientCallback {
        val authEvents = mutableListOf<AuthEvent>()
        val errorEvents = mutableListOf<ErrorEvent>()
        var deathCallback: (() -> Unit)? = null
        var unlinked: Boolean = false

        override fun onAuthentication(faceCount: Int, result: Int, otherMessage: Int): Boolean {
            if (!alive) return false
            authEvents += AuthEvent(faceCount, result, otherMessage)
            return true
        }

        override fun onError(error: Int, workType: Int): Boolean {
            if (!alive) return false
            errorEvents += ErrorEvent(error, workType)
            return true
        }

        override fun attachDeathRecipient(onDied: () -> Unit): (() -> Unit)? {
            if (!alive) return null
            deathCallback = onDied
            return { unlinked = true }
        }
    }

    private object NoOpLogger : BridgeLogger {
        override fun d(msg: String) = Unit
        override fun i(msg: String) = Unit
        override fun w(msg: String) = Unit
    }

    private data class ProbeCall(
        val handle: FakeCancelHandle,
        val onResult: (MultiFaceResult) -> Unit,
    )

    private class FakeMultiFaceProbe(var supported: Boolean = true) : MultiFaceProbe {
        val calls = mutableListOf<ProbeCall>()
        override fun isSupported(): Boolean = supported
        override fun probe(onResult: (MultiFaceResult) -> Unit): CancelHandle {
            val handle = FakeCancelHandle()
            calls += ProbeCall(handle, onResult)
            return handle
        }

        fun latest(): ProbeCall = calls.last()
    }

    private fun newEngine(
        scheduler: FakeScheduler,
        backend: FakeBackend,
        multiFaceProbe: MultiFaceProbe? = null,
        configRef: () -> ConfigSnapshot,
    ): AonBridgeEngine {
        return AonBridgeEngine(backend, scheduler, configRef, NoOpLogger, multiFaceProbe)
    }

    @Test
    fun nativePolarity_verifiedSendsZero_failedAfterGraceSendsNonZero() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val config = ConfigSnapshot(
            recheckIntervalMs = 600,
            hideGraceMs = 1200,
            backoffMaxMs = 1000,
        )
        val engine = newEngine(scheduler, backend) { config }
        val cb = RecordingCallback()

        engine.startSession("tok1", cb, 0, "com.android.systemui")
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        // Owner verified -> (1, 0, 0)
        backend.latest().listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb.authEvents)

        // Recheck occurs after 600ms
        scheduler.advanceBy(599)
        assertEquals(1, backend.attempts.size)
        scheduler.advanceBy(1)
        assertEquals(2, backend.attempts.size)

        // Brief failure at +700ms (< 1200ms hideGraceMs) must NOT hide yet
        scheduler.advanceBy(100)
        backend.latest().listener.onFailed()
        scheduler.drainNow()
        assertEquals(1, cb.authEvents.size)

        // Quick retry during grace window happens after 200ms (+900ms)
        scheduler.advanceBy(199)
        assertEquals(2, backend.attempts.size)
        scheduler.advanceBy(1)
        assertEquals(3, backend.attempts.size)

        // Fail again at +1250ms (>= 1200ms hideGraceMs) -> must hide with (0, 1, 0)
        scheduler.advanceBy(350)
        backend.latest().listener.onFailed()
        scheduler.drainNow()
        assertEquals(
            listOf(
                AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0),
                AuthEvent(0, AonProtocol.AON_RESULT_NOT_OWNER, 0),
            ),
            cb.authEvents,
        )
    }

    @Test
    fun errorRouting_alwaysPassesAonWorkFaceOne() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        backend.enrolledUsers.clear()
        val engine = newEngine(scheduler, backend) { ConfigSnapshot() }
        val cb = RecordingCallback()

        engine.startSession("tok1", cb, 0, "com.android.systemui")
        scheduler.drainNow()

        assertEquals(0, backend.attempts.size)
        assertEquals(
            listOf(ErrorEvent(AonProtocol.ERROR_FACE_NOT_REGISTER, AonProtocol.AON_WORK_FACE)),
            cb.errorEvents,
        )
    }

    @Test
    fun lockoutStopsPollingImmediately() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val engine = newEngine(scheduler, backend) { ConfigSnapshot() }
        val cb = RecordingCallback()

        engine.startSession("tok1", cb, 0, "com.vivo.browser")
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        backend.latest().listener.onError(AonProtocol.FACE_ERROR_LOCKOUT, "Locked out")
        scheduler.drainNow()

        assertEquals(
            listOf(ErrorEvent(AonProtocol.ERROR_HW_NOT_AVAILABLE, AonProtocol.AON_WORK_FACE)),
            cb.errorEvents,
        )
        assertTrue(cb.unlinked)

        // Advancing time must NOT trigger more FaceManager attempts
        scheduler.advanceBy(10_000)
        assertEquals(1, backend.attempts.size)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun disabledCallerGetsImmediateAllowWithoutStartingCamera() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val cfg = ConfigSnapshot(masterEnabled = true, headsUpEnabled = false)
        val engine = newEngine(scheduler, backend) { cfg }
        val cb = RecordingCallback()

        engine.startSession("tok1", cb, 0, "com.android.systemui")
        scheduler.drainNow()

        assertEquals(0, backend.attempts.size)
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb.authEvents)
    }

    @Test
    fun concurrentClientsShareSingleFaceAuthAndKeepRunningUntilLastCancels() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val engine = newEngine(scheduler, backend) { ConfigSnapshot(recheckIntervalMs = 600) }
        val browserCb = RecordingCallback()
        val headsUpCb = RecordingCallback()

        engine.startSession("browser", browserCb, 0, "com.vivo.browser")
        engine.startSession("sysui", headsUpCb, 0, "com.android.systemui")
        scheduler.drainNow()

        // Only ONE FaceManager.authenticate call is active
        assertEquals(1, backend.attempts.size)

        backend.latest().listener.onSucceeded()
        scheduler.drainNow()

        // Both clients receive verified (1, 0, 0)
        assertEquals(listOf(AuthEvent(1, 0, 0)), browserCb.authEvents)
        assertEquals(listOf(AuthEvent(1, 0, 0)), headsUpCb.authEvents)

        // Cancel heads-up: browser keeps running
        engine.cancelSession("sysui", "com.android.systemui")
        scheduler.advanceBy(600)
        assertEquals(2, backend.attempts.size)
        assertFalse(backend.latest().handle.isCanceled)

        // Cancel browser: active FaceManager attempt is canceled and idle
        engine.cancelSession("browser", "com.vivo.browser")
        scheduler.drainNow()
        assertTrue(backend.latest().handle.isCanceled)
        scheduler.advanceBy(5000)
        assertEquals(2, backend.attempts.size)
    }

    @Test
    fun screenOffStopsSessionAndCancelsFuturePolls() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val engine = newEngine(scheduler, backend) { ConfigSnapshot(recheckIntervalMs = 600) }
        val cb = RecordingCallback()

        engine.startSession("tok1", cb, 0, "com.android.incallui")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.drainNow()

        backend.interactive = false
        scheduler.advanceBy(600)

        assertEquals(1, backend.attempts.size)
        assertEquals(
            listOf(ErrorEvent(AonProtocol.ERROR_CANCELED, AonProtocol.AON_WORK_FACE)),
            cb.errorEvents,
        )
        assertTrue(cb.unlinked)
    }

    @Test
    fun steppedBackoffAndWatchdogTimeoutWorkCorrectly() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val cfg = ConfigSnapshot(
            recheckIntervalMs = 600,
            backoffMaxMs = 1000,
            initialTimeoutMs = 2000,
        )
        val engine = newEngine(scheduler, backend) { cfg }
        val cb = RecordingCallback()

        engine.startSession("tok1", cb, 0, "com.android.systemui")
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        // Watchdog fires at 2000ms -> cancels signal, reports hidden (0, 1, 0), schedules retry in 200ms
        scheduler.advanceBy(2000)
        assertTrue(backend.attempts[0].handle.isCanceled)
        assertEquals(listOf(AuthEvent(0, AonProtocol.AON_RESULT_NOT_OWNER, 0)), cb.authEvents)

        // Stale CANCELED callback from attempt 0 must be ignored
        backend.attempts[0].listener.onError(AonProtocol.FACE_ERROR_CANCELED, "canceled")
        scheduler.drainNow()
        assertTrue(cb.errorEvents.isEmpty())

        // Retry #1 after 200ms
        scheduler.advanceBy(199)
        assertEquals(1, backend.attempts.size)
        scheduler.advanceBy(1)
        assertEquals(2, backend.attempts.size)

        // Fail #2 -> backoff 400ms
        backend.latest().listener.onFailed()
        scheduler.drainNow()
        scheduler.advanceBy(399)
        assertEquals(2, backend.attempts.size)
        scheduler.advanceBy(1)
        assertEquals(3, backend.attempts.size)

        // Fail #3 -> backoff 1000ms (backoffMaxMs)
        backend.latest().listener.onFailed()
        scheduler.drainNow()
        scheduler.advanceBy(999)
        assertEquals(3, backend.attempts.size)
        scheduler.advanceBy(1)
        assertEquals(4, backend.attempts.size)
    }

    @Test
    fun vivoCloneUser999FallsBackToPrimaryUser0() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val engine = newEngine(scheduler, backend) { ConfigSnapshot() }
        val cb = RecordingCallback()

        assertTrue(engine.hasEnrolledFaces(AonProtocol.VIVO_CLONE_USER_ID))
        engine.startSession("clone", cb, AonProtocol.VIVO_CLONE_USER_ID, "com.android.systemui")
        scheduler.drainNow()

        assertEquals(1, backend.attempts.size)
        assertEquals(0, backend.attempts[0].userId)
    }

    @Test
    fun liveConfigDisableImmediatelyAllowsContentAndStopsPolling() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        var currentCfg = ConfigSnapshot(masterEnabled = true, browserEnabled = true)
        val engine = newEngine(scheduler, backend) { currentCfg }
        val cb = RecordingCallback()

        engine.startSession("b1", cb, 0, "com.vivo.browser")
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        currentCfg = currentCfg.copy(browserEnabled = false)
        engine.onConfigChanged(currentCfg)
        scheduler.drainNow()

        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb.authEvents)
        assertTrue(backend.latest().handle.isCanceled)
        assertTrue(cb.unlinked)
    }

    @Test
    fun appFilterModesAndBackendModeParsingWorkCorrectly() {
        val allCfg = ConfigSnapshot(appFilterMode = AppFilterMode.ALL)
        assertTrue(allCfg.shouldProtectHeadsUpPackage("com.tencent.mm"))

        val onlyCfg = ConfigSnapshot(
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm"),
        )
        assertTrue(onlyCfg.shouldProtectHeadsUpPackage("com.tencent.mm"))
        assertFalse(onlyCfg.shouldProtectHeadsUpPackage("com.eg.android.AlipayGphone"))
        assertFalse(onlyCfg.shouldProtectHeadsUpPackage(null))

        val excludeCfg = ConfigSnapshot(
            appFilterMode = AppFilterMode.EXCLUDE_SELECTED,
            filteredPackages = setOf("com.android.mms"),
        )
        assertFalse(excludeCfg.shouldProtectHeadsUpPackage("com.android.mms"))
        assertTrue(excludeCfg.shouldProtectHeadsUpPackage("com.tencent.mm"))

        assertEquals(AonBackendMode.AUTO, AonBackendMode.fromWire(null))
        assertEquals(AonBackendMode.FORCE_2D_FACE, AonBackendMode.fromWire("force_2d"))
        assertEquals(AonBackendMode.NATIVE_ONLY, AonBackendMode.fromWire("native_only"))
    }

    @Test
    fun multiFace_singleFaceConfirmedAfterGapDeliversVerified() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(multiFaceEnabled = true, recheckIntervalMs = 600)
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb = RecordingCallback()

        engine.startSession("mf1", cb, 0, "com.android.systemui")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.drainNow()

        // Must wait MULTI_FACE_RELEASE_GAP_MS before opening Camera2
        assertEquals(0, probe.calls.size)
        assertTrue(cb.authEvents.isEmpty())

        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)

        probe.latest().onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb.authEvents)
    }

    @Test
    fun multiFace_peeperDetectedHidesImmediatelyBypassingGraceWindow_andRestoresWhenAlone() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(multiFaceEnabled = true, recheckIntervalMs = 600, hideGraceMs = 2000)
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb = RecordingCallback()

        engine.startSession("mf2", cb, 0, "com.android.systemui")
        scheduler.drainNow()

        // Cycle 1: owner alone -> verified
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest().onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, 0, 0)), cb.authEvents)

        // Cycle 2 at +600ms (< 2000ms hideGraceMs): 2 faces detected -> MUST hide immediately!
        scheduler.advanceBy(600)
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest().onResult(MultiFaceResult.MultiFaceDetected(2))
        scheduler.drainNow()
        assertEquals(
            listOf(AuthEvent(1, 0, 0), AuthEvent(2, AonProtocol.AON_RESULT_NOT_OWNER, 0)),
            cb.authEvents,
        )

        // Cycle 3 at +600ms: peeper leaves -> 1 face -> restores verified!
        scheduler.advanceBy(600)
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest().onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(
            listOf(AuthEvent(1, 0, 0), AuthEvent(2, 1, 0), AuthEvent(1, 0, 0)),
            cb.authEvents,
        )
    }

    @Test
    fun multiFace_cameraUnavailableFallsBackToOwnerVerdictWithCooldown() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(multiFaceEnabled = true, recheckIntervalMs = 600)
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb = RecordingCallback()

        engine.startSession("mf3", cb, 0, "com.vivo.browser")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest().onResult(MultiFaceResult.Unavailable("camera_in_use"))
        scheduler.drainNow()

        // Gracefully falls back to verified
        assertEquals(listOf(AuthEvent(1, 0, 0)), cb.authEvents)

        // Next cycle within 10s cooldown skips Camera2 probe
        scheduler.advanceBy(600)
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)
    }

    @Test
    fun multiFace_cancelDuringProbeCancelsCameraAndDoesNotStartOverlappingFaceAuth() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(multiFaceEnabled = true, recheckIntervalMs = 600)
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb1 = RecordingCallback()
        val cb2 = RecordingCallback()

        engine.startSession("mf4a", cb1, 0, "com.vivo.browser")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)
        assertEquals(1, backend.attempts.size)

        // New client joins while Camera2 probe is active -> MUST NOT start overlapping FaceManager auth
        engine.startSession("mf4b", cb2, 0, "com.android.systemui")
        scheduler.drainNow()
        assertEquals(1, backend.attempts.size)

        // Cancel both sessions -> active Camera2 probe must be canceled immediately
        engine.cancelSession("mf4a")
        engine.cancelSession("mf4b")
        scheduler.drainNow()
        assertTrue(probe.latest().handle.isCanceled)
    }

    @Test
    fun multiFace_skipsCachedFastPathForNewSessionUntilFreshProbeCompletes() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(multiFaceEnabled = true, recheckIntervalMs = 600)
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb1 = RecordingCallback()
        val cb2 = RecordingCallback()

        // Notification 1 verified alone -> sets lastGlobalSuccessAtMs
        engine.startSession("notif1", cb1, 0, "com.android.systemui")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest().onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb1.authEvents)

        // Cancel notif1, then 100ms later (< recheckIntervalMs/2 = 300ms) notif2 arrives
        engine.cancelSession("notif1", "com.android.systemui")
        scheduler.advanceBy(100)
        engine.startSession("notif2", cb2, 0, "com.android.systemui")
        scheduler.drainNow()

        // Must NOT receive cached verified event before fresh multi-face scan completes
        assertTrue(cb2.authEvents.isEmpty())
        assertEquals(2, backend.attempts.size)

        // Bystander now present -> notif2 stays hidden (no flash leak!)
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest().onResult(MultiFaceResult.MultiFaceDetected(2))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(2, AonProtocol.AON_RESULT_NOT_OWNER, 0)), cb2.authEvents)
    }

    @Test
    fun multiFaceGeometry_prefersFullFov43SizeOverQcifAnd16x9Crop() {
        val v2458aYuvSizes = listOf(
            MultiFaceGeometry.Dim(3264, 2448),
            MultiFaceGeometry.Dim(1920, 1080),
            MultiFaceGeometry.Dim(1280, 960),
            MultiFaceGeometry.Dim(1280, 720),
            MultiFaceGeometry.Dim(1024, 768),
            MultiFaceGeometry.Dim(640, 480),
            MultiFaceGeometry.Dim(176, 144),
        )
        val chosen = MultiFaceGeometry.selectPreviewDim(
            candidates = v2458aYuvSizes,
            activeWidth = 3264,
            activeHeight = 2448,
        )
        assertEquals(MultiFaceGeometry.Dim(640, 480), chosen)
        assertEquals(
            MultiFaceGeometry.Dim(192, 256),
            MultiFaceGeometry.computeYuNetInputDim(640, 480, rotationCw = 270),
        )
        assertEquals(
            MultiFaceGeometry.Dim(256, 192),
            MultiFaceGeometry.computeYuNetInputDim(640, 480, rotationCw = 0),
        )
        assertEquals(
            MultiFaceGeometry.Dim(160, 256),
            MultiFaceGeometry.computeYuNetInputDim(1280, 720, rotationCw = 270),
        )
    }

    @Test
    fun multiFaceGeometry_rotationAndDisjointFusionCatchDistantBystander() {
        // Front sensor orientation 270 -> portrait=270, rot90=0, rot180=90, rot270=180
        assertEquals(270, MultiFaceGeometry.frontCameraUprightRotationCw(270, 0))
        assertEquals(0, MultiFaceGeometry.frontCameraUprightRotationCw(270, 1))
        assertEquals(90, MultiFaceGeometry.frontCameraUprightRotationCw(270, 2))
        assertEquals(180, MultiFaceGeometry.frontCameraUprightRotationCw(270, 3))

        // Close owner in lower-center of upright portrait frame (sensor 270° rotated):
        // Raw sensor x in [600..1800] (closer to bottom when rotated 270° -> uy in [0.45..0.82])
        // Raw sensor y in [700..1750] (center horizontally -> ux in [0.29..0.71])
        val ownerBox = MultiFaceGeometry.rotateSensorRectToUpright(
            left = 600,
            top = 700,
            right = 1800,
            bottom = 1750,
            activeWidth = 3264,
            activeHeight = 2448,
            rotationCw = 270,
        )!!
        // SW hit on the same close owner -> NOT disjoint
        assertFalse(
            MultiFaceGeometry.isPointDisjointFromAny(
                MultiFaceGeometry.NormPoint(0.50f, 0.62f),
                listOf(ownerBox),
            )
        )
        // SW hit on a distant bystander over the owner's right shoulder (upper-right) -> DISJOINT!
        assertTrue(
            MultiFaceGeometry.isPointDisjointFromAny(
                MultiFaceGeometry.NormPoint(0.85f, 0.20f),
                listOf(ownerBox),
            )
        )
    }

    @Test
    fun multiFaceGeometry_swTargetDimAndShadowLiftLut() {
        assertEquals(MultiFaceGeometry.Dim(1024, 768), MultiFaceGeometry.computeSwTargetDim(1280, 960))
        assertEquals(MultiFaceGeometry.Dim(1024, 768), MultiFaceGeometry.computeSwTargetDim(1024, 768))
        assertEquals(MultiFaceGeometry.Dim(640, 480), MultiFaceGeometry.computeSwTargetDim(640, 480))

        val lut = MultiFaceGeometry.SHADOW_LIFT_LUT
        assertEquals(0, lut[0])
        assertEquals(255, lut[255])
        assertTrue("Dark background luma should be lifted", lut[40] > 75)
        for (i in 1..255) {
            assertTrue("LUT must be monotonic at $i", lut[i] >= lut[i - 1])
        }
    }

    @Test
    fun packageListCsv_roundTripsCleanlyAndHandlesEdgeCases() {
        assertEquals("", AntiPeepConfig.encodePackageListCsv(emptyList()))
        assertEquals(emptySet<String>(), AntiPeepConfig.parsePackageListCsv(""))
        assertEquals(emptySet<String>(), AntiPeepConfig.parsePackageListCsv(null))

        val encoded = AntiPeepConfig.encodePackageListCsv(
            listOf(" com.tencent.mm ", "com.ss.android.lark", "", "com.tencent.mm")
        )
        assertEquals("com.ss.android.lark\ncom.tencent.mm", encoded)
        assertEquals(
            setOf("com.ss.android.lark", "com.tencent.mm"),
            AntiPeepConfig.parsePackageListCsv(encoded),
        )
        // Also tolerates comma-delimited lists
        assertEquals(
            setOf("com.tencent.mm", "com.tencent.mobileqq"),
            AntiPeepConfig.parsePackageListCsv("com.tencent.mm, com.tencent.mobileqq"),
        )
    }

    @Test
    fun configFromPrefs_readsCsvAndIsolatesCorruptLegacyStringSet() {
        val backing = mutableMapOf<String, Any?>(
            AntiPeepConfig.KEY_APP_FILTER_MODE to AppFilterMode.ONLY_SELECTED.wireValue,
            AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV to "com.tencent.mm\ncom.ss.android.lark",
            AntiPeepConfig.KEY_FILTERED_PACKAGES_LEGACY to "corrupt_non_set_value",
        )
        val fakePrefs = object : android.content.SharedPreferences {
            override fun getAll(): MutableMap<String, *> = backing
            override fun getString(key: String?, defValue: String?): String? =
                (backing[key] as? String) ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
                val raw = backing[key] ?: return defValues
                return raw as MutableSet<String> // intentionally throws ClassCastException if corrupt
            }
            override fun getInt(key: String?, defValue: Int): Int = (backing[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (backing[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (backing[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (backing[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = backing.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = throw UnsupportedOperationException()
            override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        }

        // Case 1: CSV key present -> reads exact whitelist
        val snapCsv = AntiPeepConfig.from(fakePrefs)
        assertEquals(AppFilterMode.ONLY_SELECTED, snapCsv.appFilterMode)
        assertEquals(setOf("com.tencent.mm", "com.ss.android.lark"), snapCsv.filteredPackages)
        assertTrue(snapCsv.shouldProtectHeadsUpPackage("com.tencent.mm"))
        assertFalse(snapCsv.shouldProtectHeadsUpPackage("com.android.mms"))

        // Case 2: CSV absent AND legacy StringSet throws ClassCastException -> MUST preserve ONLY_SELECTED!
        backing.remove(AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV)
        val snapCorruptLegacy = AntiPeepConfig.from(fakePrefs)
        assertEquals(AppFilterMode.ONLY_SELECTED, snapCorruptLegacy.appFilterMode)
        assertTrue(snapCorruptLegacy.filteredPackages.isEmpty())
        assertFalse(snapCorruptLegacy.shouldProtectHeadsUpPackage("com.android.mms"))
    }

    @Test
    fun multiFaceGeometry_yunetFusionDistinguishesSameOwnerFromDisjointBystander() {
        val ispOwner = MultiFaceGeometry.NormRect(0.30f, 0.45f, 0.70f, 0.85f)
        val overlappingOwnerHit = MultiFaceGeometry.YuNetNormHit(
            rect = MultiFaceGeometry.NormRect(0.32f, 0.47f, 0.68f, 0.83f),
            score = 0.85f,
        )
        // Same owner tracked by both ISP and YuNet must NOT trigger multi-face even on repeated passes.
        val samePersonDecision = MultiFaceGeometry.evaluateFusionPass(
            hits = listOf(overlappingOwnerHit),
            ispBoxes = listOf(ispOwner),
            prevSoftMultiConfirmCount = 0,
            prevDisjointSoftConfirmCount = 0,
        )
        assertEquals(0, samePersonDecision.confirmedMultiFaceCount)
        assertEquals(1, samePersonDecision.highConfCount)

        // Close owner (ISP) + distant side bystander (YuNet >= 0.55 disjoint) -> immediate 2-face confirmation!
        val disjointBystanderHit = MultiFaceGeometry.YuNetNormHit(
            rect = MultiFaceGeometry.NormRect(0.78f, 0.16f, 0.90f, 0.30f),
            score = 0.57f,
        )
        val disjointDecision = MultiFaceGeometry.evaluateFusionPass(
            hits = listOf(overlappingOwnerHit, disjointBystanderHit),
            ispBoxes = listOf(ispOwner),
            prevSoftMultiConfirmCount = 0,
            prevDisjointSoftConfirmCount = 0,
        )
        assertEquals(2, disjointDecision.confirmedMultiFaceCount)

        // Soft two-frame multi-face confirmation when two soft hits appear consecutively.
        val softHitB = MultiFaceGeometry.YuNetNormHit(
            rect = MultiFaceGeometry.NormRect(0.76f, 0.18f, 0.88f, 0.32f),
            score = 0.49f,
        )
        val pass1Soft = MultiFaceGeometry.evaluateFusionPass(
            hits = listOf(overlappingOwnerHit, softHitB),
            ispBoxes = emptyList(),
            prevSoftMultiConfirmCount = 0,
            prevDisjointSoftConfirmCount = 0,
        )
        assertEquals(0, pass1Soft.confirmedMultiFaceCount)
        assertEquals(1, pass1Soft.nextSoftMultiConfirmCount)

        val pass2Soft = MultiFaceGeometry.evaluateFusionPass(
            hits = listOf(overlappingOwnerHit, softHitB),
            ispBoxes = emptyList(),
            prevSoftMultiConfirmCount = pass1Soft.nextSoftMultiConfirmCount,
            prevDisjointSoftConfirmCount = pass1Soft.nextDisjointSoftConfirmCount,
        )
        assertEquals(2, pass2Soft.confirmedMultiFaceCount)
    }

    @Test
    fun multiFaceStrategy_wireParsingAndConfigFromPrefs() {
        assertEquals(MultiFaceStrategy.STRICT, MultiFaceStrategy.fromWire(null))
        assertEquals(MultiFaceStrategy.STRICT, MultiFaceStrategy.fromWire("unknown"))
        assertEquals(MultiFaceStrategy.STRICT, MultiFaceStrategy.fromWire("strict"))
        assertEquals(MultiFaceStrategy.FAST_OPTIMISTIC, MultiFaceStrategy.fromWire("fast_optimistic"))

        val backing = mutableMapOf<String, Any?>(
            AntiPeepConfig.KEY_MULTI_FACE_ENABLED to true,
            AntiPeepConfig.KEY_MULTI_FACE_STRATEGY to MultiFaceStrategy.FAST_OPTIMISTIC.wireValue,
        )
        val fakePrefs = object : android.content.SharedPreferences {
            override fun getAll(): MutableMap<String, *> = backing
            override fun getString(key: String?, defValue: String?): String? =
                (backing[key] as? String) ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                (backing[key] as? MutableSet<String>) ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = (backing[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (backing[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (backing[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (backing[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = backing.containsKey(key)
            override fun edit(): android.content.SharedPreferences.Editor = throw UnsupportedOperationException()
            override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        }
        val snap = AntiPeepConfig.from(fakePrefs)
        assertTrue(snap.multiFaceEnabled)
        assertEquals(MultiFaceStrategy.FAST_OPTIMISTIC, snap.multiFaceStrategy)
    }

    @Test
    fun multiFace_fastOptimisticUnlocksImmediatelyThenHidesWithoutFlashingOnSubsequentCycles() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.FAST_OPTIMISTIC,
            recheckIntervalMs = 600,
        )
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb1 = RecordingCallback()

        // Cycle 1: 2D succeeds -> IMMEDIATELY unlocks (1, 0, 0) BEFORE Camera2 probe opens!
        engine.startSession("fast1", cb1, 0, "com.android.systemui")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(0, probe.calls.size)
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb1.authEvents)

        // Probe runs after 50ms -> detects peeper -> hides immediately!
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)
        probe.latest().onResult(MultiFaceResult.MultiFaceDetected(2))
        scheduler.drainNow()
        assertEquals(
            listOf(
                AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0),
                AuthEvent(2, AonProtocol.AON_RESULT_NOT_OWNER, 0),
            ),
            cb1.authEvents,
        )

        // Back-to-back session arrives 200ms later (< 3000ms recent peeper window): must NOT flash unlock!
        engine.cancelSession("fast1")
        scheduler.advanceBy(200)
        val cb2 = RecordingCallback()
        engine.startSession("fast2", cb2, 0, "com.android.systemui")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.drainNow()
        assertTrue(cb2.authEvents.isEmpty())

        // Once SingleOrNoFace arrives, cb2 unlocks cleanly and resets recent-peeper guard.
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        probe.latest().onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb2.authEvents)
    }

    @Test
    fun multiFace_fastOptimisticSecondClientJoiningDuringProbeGetsUnlockedOnSingleFace() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.FAST_OPTIMISTIC,
            recheckIntervalMs = 600,
        )
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb1 = RecordingCallback()
        val cb2 = RecordingCallback()

        engine.startSession("s1", cb1, 0, "com.vivo.browser")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, 0, 0)), cb1.authEvents)

        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)

        // Second client joins mid-probe (UNKNOWN state)
        engine.startSession("s2", cb2, 0, "com.android.systemui")
        scheduler.drainNow()
        assertTrue(cb2.authEvents.isEmpty())

        // Probe completes SingleOrNoFace -> cb1 is NOT duplicated, cb2 IS unlocked!
        probe.latest().onResult(MultiFaceResult.SingleOrNoFace(1))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, 0, 0)), cb1.authEvents)
        assertEquals(listOf(AuthEvent(1, 0, 0)), cb2.authEvents)
    }

    @Test
    fun multiFace_cameraBusyRetriesOnceAfter60msAndRecovers() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
            recheckIntervalMs = 600,
        )
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb = RecordingCallback()

        engine.startSession("busy1", cb, 0, "com.android.systemui")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)

        // First open returns retryable CAMERA_IN_USE -> no fallback yet, waits 60ms and retries once!
        probe.latest().onResult(MultiFaceResult.Unavailable("camera_access_4", isRetryableBusy = true))
        scheduler.drainNow()
        assertTrue(cb.authEvents.isEmpty())

        scheduler.advanceBy(AonProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS - 1)
        assertEquals(1, probe.calls.size)
        scheduler.advanceBy(1)
        assertEquals(2, probe.calls.size)

        // Retry detects peeper -> hides immediately!
        probe.latest().onResult(MultiFaceResult.MultiFaceDetected(2))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(2, AonProtocol.AON_RESULT_NOT_OWNER, 0)), cb.authEvents)
    }

    @Test
    fun multiFace_cameraBusyRetryFailureFallsBackAndEntersCooldown() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            multiFaceStrategy = MultiFaceStrategy.STRICT,
            recheckIntervalMs = 600,
        )
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb = RecordingCallback()

        engine.startSession("busy2", cb, 0, "com.vivo.browser")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)

        // First busy -> schedules 60ms retry
        probe.latest().onResult(MultiFaceResult.Unavailable("camera_access_4", isRetryableBusy = true))
        scheduler.advanceBy(AonProtocol.MULTI_FACE_CAMERA_BUSY_RETRY_DELAY_MS)
        assertEquals(2, probe.calls.size)

        // Second busy on retry -> does NOT retry a 3rd time; falls back to verified and enters 10s cooldown
        probe.latest().onResult(MultiFaceResult.Unavailable("camera_access_4", isRetryableBusy = true))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb.authEvents)

        scheduler.advanceBy(600)
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(2, probe.calls.size)
    }

    @Test
    fun computeRetryDelayMs_usesFast200Then400BackoffAndRespectsCap() {
        val defaultCfg = ConfigSnapshot(backoffMaxMs = 1000)
        assertEquals(200L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 1, inGraceWindow = true, config = defaultCfg))
        assertEquals(200L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 3, inGraceWindow = true, config = defaultCfg))
        assertEquals(200L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 1, inGraceWindow = false, config = defaultCfg))
        assertEquals(400L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 2, inGraceWindow = false, config = defaultCfg))
        assertEquals(1000L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 3, inGraceWindow = false, config = defaultCfg))

        val tightCfg = ConfigSnapshot(backoffMaxMs = 400)
        assertEquals(200L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 1, inGraceWindow = false, config = tightCfg))
        assertEquals(400L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 2, inGraceWindow = false, config = tightCfg))
        assertEquals(400L, AonProtocol.computeRetryDelayMs(consecutiveFailures = 5, inGraceWindow = false, config = tightCfg))
    }

    @Test
    fun presenceRecheck_usesTightWatchdogAndBypassesGraceOnTimeout() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val cfg = ConfigSnapshot(
            recheckIntervalMs = 600,
            initialTimeoutMs = 2500,
            hideGraceMs = 2000,
            backoffMaxMs = 1000,
        )
        val engine = newEngine(scheduler, backend) { cfg }
        val cb = RecordingCallback()

        // 1. Initial recognition still honors full initialTimeoutMs (2500ms)
        engine.startSession("lockscreen-token", cb, userId = 0, opPackageName = "com.android.systemui")
        scheduler.advanceBy(1200)
        assertEquals(1, backend.attempts.size)
        assertFalse(backend.latest().handle.isCanceled)

        // Owner verifies at +1200ms -> revealed
        backend.latest().listener.onSucceeded()
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb.authEvents)

        // 2. Presence recheck starts after 600ms; owner leaves frame -> times out at RECHECK_ATTEMPT_TIMEOUT_MS
        //    (NOT 2500ms) and immediately hides even though < 2000ms hideGraceMs!
        scheduler.advanceBy(600)
        assertEquals(2, backend.attempts.size)

        scheduler.advanceBy(AonProtocol.RECHECK_ATTEMPT_TIMEOUT_MS - 1)
        assertEquals(1, cb.authEvents.size)

        scheduler.advanceBy(1)
        assertTrue(backend.latest().handle.isCanceled)
        assertEquals(
            listOf(
                AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0),
                AuthEvent(0, AonProtocol.AON_RESULT_NOT_OWNER, 0),
            ),
            cb.authEvents,
        )
    }

    @Test
    fun multiFace_zeroFacesObservedAcceleratesNextPollWithoutFalseHide() {
        val scheduler = FakeScheduler()
        val backend = FakeBackend()
        val probe = FakeMultiFaceProbe()
        val cfg = ConfigSnapshot(
            multiFaceEnabled = true,
            recheckIntervalMs = 600,
            hideGraceMs = 2000,
        )
        val engine = newEngine(scheduler, backend, probe) { cfg }
        val cb = RecordingCallback()

        engine.startSession("mf-zero", cb, userId = 0, opPackageName = "com.android.systemui")
        scheduler.drainNow()
        backend.latest().listener.onSucceeded()
        scheduler.advanceBy(AonProtocol.MULTI_FACE_RELEASE_GAP_MS)
        assertEquals(1, probe.calls.size)

        // YuNet observes 0 faces mid-session (owner may have just turned away):
        // keeps owner verified (no false-hide flicker) but polls again after RECHECK_NO_FACE_FAST_POLL_MS!
        probe.latest().onResult(MultiFaceResult.SingleOrNoFace(0))
        scheduler.drainNow()
        assertEquals(listOf(AuthEvent(1, AonProtocol.AON_RESULT_VERIFIED, 0)), cb.authEvents)

        scheduler.advanceBy(AonProtocol.RECHECK_NO_FACE_FAST_POLL_MS - 1)
        assertEquals(1, backend.attempts.size)
        scheduler.advanceBy(1)
        assertEquals(2, backend.attempts.size)
    }
}
