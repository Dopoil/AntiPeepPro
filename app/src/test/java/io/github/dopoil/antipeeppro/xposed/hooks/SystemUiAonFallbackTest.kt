package io.github.dopoil.antipeeppro.xposed.hooks

import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.xposed.aon.AonProtocol
import io.github.dopoil.antipeeppro.xposed.hooks.HeadsUpFilterTracker.FallbackAction
import io.github.dopoil.antipeeppro.xposed.hooks.HeadsUpFilterTracker.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class SystemUiAonFallbackTest {

    private interface FakeAonCallbackInterface {
        fun onAuthentication(faceCount: Int, result: Int, otherMessage: Int)
    }

    private open class RecordingAonCallback : FakeAonCallbackInterface {
        var calls = 0
        var lastFaceCount = -1
        var lastResult = -1
        var lastOtherMessage = -1

        override fun onAuthentication(faceCount: Int, result: Int, otherMessage: Int) {
            calls++
            lastFaceCount = faceCount
            lastResult = result
            lastOtherMessage = otherMessage
        }
    }

    private class SubclassAonCallback : RecordingAonCallback()

    private class ThrowingAonCallback {
        @Suppress("unused")
        fun onAuthentication(faceCount: Int, result: Int, otherMessage: Int) {
            error("Binder dead")
        }
    }

    private class FakeSbnOngoing(private val ongoing: Boolean) {
        @Suppress("unused")
        fun isOngoing(): Boolean = ongoing
    }

    @Test
    fun findAonCallbackArg_locatesStandardAndShiftedIndices() {
        val cb = RecordingAonCallback()

        assertSame(cb, SystemUiAonFallback.findAonCallbackArg(arrayOf("token", cb, 0, "com.android.systemui")))
        assertSame(cb, SystemUiAonFallback.findAonCallbackArg(arrayOf(cb, 0, "com.android.systemui")))
        assertSame(cb, SystemUiAonFallback.findAonCallbackArg(arrayOf("token", "other", cb)))
        assertNull(SystemUiAonFallback.findAonCallbackArg(arrayOf<Any?>("token", 123, null)))
        assertNull(SystemUiAonFallback.findAonCallbackArg(null))
    }

    @Test
    fun deliverVerifiedResult_invokesCallbackIncludingInheritedSubclassAndHandlesErrors() {
        val subCb = SubclassAonCallback()
        assertTrue(SystemUiAonFallback.deliverVerifiedResult(subCb))
        assertEquals(1, subCb.calls)
        assertEquals(1, subCb.lastFaceCount)
        assertEquals(AonProtocol.AON_RESULT_VERIFIED, subCb.lastResult)
        assertEquals(0, subCb.lastOtherMessage)

        assertFalse(SystemUiAonFallback.deliverVerifiedResult(ThrowingAonCallback()))
        assertFalse(SystemUiAonFallback.deliverVerifiedResult("not_a_callback"))
    }

    @Test
    fun isOngoingNotificationArg_detectsOngoingFlagSafely() {
        assertTrue(SystemUiAonFallback.isOngoingNotificationArg(arrayOf(FakeSbnOngoing(true))))
        assertFalse(SystemUiAonFallback.isOngoingNotificationArg(arrayOf(FakeSbnOngoing(false))))
        assertFalse(SystemUiAonFallback.isOngoingNotificationArg(arrayOf<Any?>("plain", 1, null)))
        assertFalse(SystemUiAonFallback.isOngoingNotificationArg(null))
    }

    @Test
    fun formatCallerStack_stripsInternalFramesAndLimitsCount() {
        val raw = arrayOf(
            StackTraceElement("io.github.dopoil.antipeeppro.xposed.hooks.SystemUiHooks", "invoke", "SystemUiHooks.kt", 10),
            StackTraceElement("io.github.libxposed.api.XposedInterface", "proceed", "XposedInterface.java", 22),
            StackTraceElement("LSPHooker_aon", "aonAuthenticate", null, -1),
            StackTraceElement("java.lang.reflect.Method", "invoke", "Method.java", 500),
            StackTraceElement("android.os.BinderProxy", "transact", "BinderProxy.java", 600),
            StackTraceElement("com.vivo.framework.aon.AonManager", "authenticate", "AonManager.java", 142),
            StackTraceElement("com.vivo.systemui.island.CapsuleAonHelper", "startProtect", "CapsuleAonHelper.kt", 88),
            StackTraceElement("com.android.systemui.statusbar.HeadsUpController", "onShow", "HeadsUpController.java", 310),
            StackTraceElement("com.android.systemui.statusbar.ExtraFrame", "run", "ExtraFrame.java", 15),
        )

        val formatted = SystemUiAonFallback.formatCallerStack(raw, maxFrames = 3)
        assertEquals(
            "com.vivo.framework.aon.AonManager.authenticate:142 <- " +
                "com.vivo.systemui.island.CapsuleAonHelper.startProtect:88 <- " +
                "com.android.systemui.statusbar.HeadsUpController.onShow:310",
            formatted,
        )
    }

    @Test
    fun endToEndLayer3Simulation_bypassesUnselectedAndPassesSelected() {
        val clock = AtomicLong(20_000L)
        val tracker = HeadsUpFilterTracker { clock.get() }
        val config = ConfigSnapshot(
            masterEnabled = true,
            headsUpEnabled = true,
            appFilterMode = AppFilterMode.ONLY_SELECTED,
            filteredPackages = setOf("com.tencent.mm"),
        )

        // OriginOS 7 scenario: Layer 2 gate never fired, NotificationListener saw unselected app arrive
        tracker.recordNotification("com.ss.android.ugc.aweme", Source.NOTIFICATION_POSTED)
        val unselectedCb = RecordingAonCallback()
        var realAonCalled = 0

        val decision1 = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.BYPASS_AS_VERIFIED, decision1.action)
        if (decision1.action == FallbackAction.BYPASS_AS_VERIFIED) {
            val cb = SystemUiAonFallback.findAonCallbackArg(arrayOf("token", unselectedCb, 0, "com.android.systemui"))!!
            assertTrue(SystemUiAonFallback.deliverVerifiedResult(cb))
        } else {
            realAonCalled++
        }
        assertEquals(0, realAonCalled)
        assertEquals(1, unselectedCb.calls)
        assertEquals(AonProtocol.AON_RESULT_VERIFIED, unselectedCb.lastResult)

        // Next notification is a selected app -> pass through to real AON, no fake bypass callback
        clock.addAndGet(100L)
        tracker.recordNotification("com.tencent.mm", Source.NOTIFICATION_POSTED)
        val selectedCb = RecordingAonCallback()

        val decision2 = tracker.evaluateAonFallback(config)
        assertEquals(FallbackAction.PASS_THROUGH, decision2.action)
        if (decision2.action == FallbackAction.BYPASS_AS_VERIFIED) {
            val cb = SystemUiAonFallback.findAonCallbackArg(arrayOf("token", selectedCb, 0, "com.android.systemui"))!!
            SystemUiAonFallback.deliverVerifiedResult(cb)
        } else {
            realAonCalled++
        }
        assertEquals(1, realAonCalled)
        assertEquals(0, selectedCb.calls)
    }
}
