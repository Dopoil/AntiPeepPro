package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.xposed.hooks.HeadsUpFilterTracker.FallbackAction
import io.github.dopoil.antipeeppro.xposed.hooks.HeadsUpFilterTracker.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class HeadsUpFilterTrackerTest {

    private val clock = AtomicLong(10_000L)
    private val tracker = HeadsUpFilterTracker { clock.get() }

    @Test
    fun originOs7OnlySelected_whenGateNeverRan_bypassesUnselectedAndProtectsSelected() {
        val config = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm"),
        )

        tracker.recordNotification("com.ss.android.ugc.aweme", Source.NOTIFICATION_POSTED)
        val unselectedDecision = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.BYPASS_AS_VERIFIED, unselectedDecision.action)
        assertEquals("com.ss.android.ugc.aweme", unselectedDecision.packageName)
        assertEquals(Source.NOTIFICATION_POSTED, unselectedDecision.source)

        clock.addAndGet(100L)
        tracker.recordNotification("com.tencent.mm", Source.NOTIFICATION_POSTED)
        val selectedDecision = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.PASS_THROUGH, selectedDecision.action)
        assertEquals("com.tencent.mm", selectedDecision.packageName)
    }

    @Test
    fun originOs7ExcludeSelected_whenGateNeverRan_bypassesExcludedAndProtectsOthers() {
        val config = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.EXCLUDE_SELECTED,
            filteredPackages = setOf("com.example.excluded"),
        )

        tracker.recordNotification("com.example.excluded", Source.HEADS_UP_MANAGER)
        val excludedDecision = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.BYPASS_AS_VERIFIED, excludedDecision.action)
        assertEquals("com.example.excluded", excludedDecision.packageName)

        clock.addAndGet(100L)
        tracker.recordNotification("com.tencent.mm", Source.HEADS_UP_MANAGER)
        val otherDecision = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.PASS_THROUGH, otherDecision.action)
        assertEquals("com.tencent.mm", otherDecision.packageName)
    }

    @Test
    fun modeAll_alwaysPassesThrough() {
        val config = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.ALL,
        )
        tracker.recordNotification("com.ss.android.ugc.aweme", Source.NOTIFICATION_POSTED)
        val decision = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.PASS_THROUGH, decision.action)
    }

    @Test
    fun staleNotification_pastActiveWindow_passesThroughSafely() {
        val config = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm"),
        )
        tracker.recordNotification("com.ss.android.ugc.aweme", Source.NOTIFICATION_POSTED)
        clock.addAndGet(HeadsUpFilterTracker.ACTIVE_WINDOW_MS + 1L)

        assertNull(tracker.resolveActiveNotification())
        val decision = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.PASS_THROUGH, decision.action)
        assertEquals("no_recent_notification", decision.reason)
    }

    @Test
    fun sourcePrecedence_andSystemUiNoiseFiltering() {
        val config = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm"),
        )

        // NOTIFICATION_POSTED arrives first, HEADS_UP_MANAGER shortly after -> manager wins
        tracker.recordNotification("com.ss.android.ugc.aweme", Source.NOTIFICATION_POSTED)
        clock.addAndGet(20L)
        tracker.recordNotification("com.tencent.mm", Source.HEADS_UP_MANAGER)
        assertEquals("com.tencent.mm", tracker.resolveActiveNotification()?.packageName)
        assertEquals(Source.HEADS_UP_MANAGER, tracker.resolveActiveNotification()?.source)

        // Newer NOTIFICATION_POSTED supersedes older HEADS_UP_MANAGER
        clock.addAndGet(30L)
        tracker.recordNotification("com.eg.android.AlipayGphone", Source.NOTIFICATION_POSTED)
        assertEquals("com.eg.android.AlipayGphone", tracker.resolveActiveNotification()?.packageName)
        assertEquals(Source.NOTIFICATION_POSTED, tracker.resolveActiveNotification()?.source)

        // SystemUI self-notification via NOTIFICATION_POSTED must be ignored
        clock.addAndGet(20L)
        tracker.recordNotification("com.android.systemui", Source.NOTIFICATION_POSTED)
        assertEquals("com.eg.android.AlipayGphone", tracker.resolveActiveNotification()?.packageName)

        // Explicit activeManagerPackage overrides tracked state
        val explicitDecision = tracker.evaluateAonFallback(
            config = config,
            activeManagerPackage = "com.tencent.mm",
        )
        assertEquals(FallbackAction.PASS_THROUGH, explicitDecision.action)
        assertEquals("com.tencent.mm", explicitDecision.packageName)
    }

    @Test
    fun originOs6RecentGateDecisions_areRespected() {
        val config = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm"),
        )

        // Gate allowed -> pass through without interference
        tracker.recordNotification("com.tencent.mm", Source.HEADS_UP_MANAGER)
        tracker.recordGateEvaluation("com.tencent.mm", shouldProtect = true)
        val allowed = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.PASS_THROUGH, allowed.action)
        assertEquals("gate_allowed", allowed.reason)

        // Gate denied unselected app, yet another path still starts AON -> bypass immediately
        clock.addAndGet(200L)
        tracker.recordNotification("com.ss.android.ugc.aweme", Source.HEADS_UP_MANAGER)
        tracker.recordGateEvaluation("com.ss.android.ugc.aweme", shouldProtect = false)
        val deniedFollowup = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.BYPASS_AS_VERIFIED, deniedFollowup.action)
        assertEquals("gate_denied_followup", deniedFollowup.reason)
    }

    @Test
    fun disabledMasterOrHeadsUp_bypassesOnlyWithActiveNotification() {
        val disabledConfig = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = false,
            appFilterMode = AppFilterMode.ALL,
        )

        val noNotif = tracker.evaluateAonFallback(disabledConfig)
        assertEquals(FallbackAction.PASS_THROUGH, noNotif.action)

        tracker.recordNotification("com.tencent.mm", Source.HEADS_UP_MANAGER)
        val active = tracker.evaluateAonFallback(disabledConfig)
        assertEquals(FallbackAction.BYPASS_AS_VERIFIED, active.action)
        assertEquals("heads_up_disabled", active.reason)
    }
}
