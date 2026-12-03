package io.github.dopoil.antipeeppro.xposed.hooks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPackageExtractorTest {

    private class FakeStatusBarNotification(private val pkg: String) {
        @Suppress("unused")
        fun getPackageName(): String = pkg
    }

    private class FakeNotificationEntry(
        @Suppress("unused")
        private val mSbn: FakeStatusBarNotification? = null,
        @Suppress("unused")
        private val methodSbn: FakeStatusBarNotification? = null,
        @Suppress("unused")
        private val mKey: String? = null,
    ) {
        @Suppress("unused")
        fun getSbn(): FakeStatusBarNotification? = methodSbn
    }

    private interface EntryAdapter {
        fun getSbn(): FakeStatusBarNotification?
        fun getKey(): String?
    }

    private class ObfuscatedEntryAdapterImpl(
        private val backing: FakeStatusBarNotification?,
        private val keyStr: String?,
    ) : EntryAdapter {
        override fun getSbn(): FakeStatusBarNotification? = backing
        override fun getKey(): String? = keyStr
    }

    private class ExpandableNotificationRow(
        @Suppress("unused")
        private val mEntry: Any?,
        private val getterEntry: Any? = null,
        @Suppress("unused")
        private val mEntryAdapter: Any? = null,
    ) {
        @Suppress("unused")
        fun getEntry(): Any? = getterEntry
    }

    private class R8ObfuscatedHolder(
        @Suppress("unused")
        private val a: FakeNotificationEntry?,
    )

    private class ObfuscatedNotificationEntry(
        @Suppress("unused")
        private val f0: String,
        @Suppress("unused")
        private val payloadText: String = "Secret OTP 123456",
    )

    private class CyclicNotificationEntry {
        @Suppress("unused")
        var mEntry: CyclicNotificationEntry? = null
    }

    private class NonCarrierContextLikeObject {
        @Suppress("unused")
        private val mPackageName: String = "com.android.systemui"

        @Suppress("unused")
        fun getPackageName(): String = "com.android.systemui"
    }

    @Test
    fun extractFromObject_handlesClassicOriginOs6NotificationEntry() {
        val fromField = FakeNotificationEntry(mSbn = FakeStatusBarNotification("com.tencent.mm"))
        assertEquals("com.tencent.mm", NotificationPackageExtractor.extractFromObject(fromField))

        val fromGetter = FakeNotificationEntry(methodSbn = FakeStatusBarNotification("com.tencent.mobileqq"))
        assertEquals("com.tencent.mobileqq", NotificationPackageExtractor.extractFromObject(fromGetter))

        val fromKey = FakeNotificationEntry(mKey = "0|com.eg.android.AlipayGphone|1001|null|10234")
        assertEquals("com.eg.android.AlipayGphone", NotificationPackageExtractor.extractFromObject(fromKey))
    }

    @Test
    fun extractFromArgs_handlesArity1And2And3AndSwappedPositions() {
        val entry = FakeNotificationEntry(mKey = "0|com.tencent.mm|1|tag|10001")
        val fakeCtx = NonCarrierContextLikeObject()

        assertEquals("com.tencent.mm", NotificationPackageExtractor.extractFromArgs(arrayOf(entry)))
        assertEquals("com.tencent.mm", NotificationPackageExtractor.extractFromArgs(arrayOf(fakeCtx, entry)))
        assertEquals("com.tencent.mm", NotificationPackageExtractor.extractFromArgs(arrayOf(entry, fakeCtx)))
        assertEquals("com.tencent.mm", NotificationPackageExtractor.extractFromArgs(arrayOf(fakeCtx, true, entry)))
        assertEquals(
            "com.tencent.mm",
            NotificationPackageExtractor.extractFromArgs(arrayOf(fakeCtx, "0|com.tencent.mm|7|null|10001"))
        )
    }

    @Test
    fun extractFromObject_ignoresNonCarrierObjectsReturningSystemUiPackage() {
        val fakeCtx = NonCarrierContextLikeObject()
        assertNull(NotificationPackageExtractor.extractFromObject(fakeCtx))
        assertNull(NotificationPackageExtractor.extractFromArgs(arrayOf(fakeCtx, 123, false)))
    }

    @Test
    fun extractFromObject_handlesAndroid17EntryAdapterAndExpandableRowNesting() {
        val adapterFromSbn = ObfuscatedEntryAdapterImpl(
            backing = FakeStatusBarNotification("com.ss.android.ugc.aweme"),
            keyStr = null,
        )
        val rowViaGetter = ExpandableNotificationRow(mEntry = null, getterEntry = adapterFromSbn)
        assertEquals("com.ss.android.ugc.aweme", NotificationPackageExtractor.extractFromObject(rowViaGetter))

        val adapterFromKey = ObfuscatedEntryAdapterImpl(
            backing = null,
            keyStr = "999|com.tencent.mm|5|null|99910123",
        )
        val rowViaField = ExpandableNotificationRow(mEntry = adapterFromKey, getterEntry = null)
        assertEquals("com.tencent.mm", NotificationPackageExtractor.extractFromObject(rowViaField))

        val rowViaAdapterField = ExpandableNotificationRow(
            mEntry = null,
            getterEntry = null,
            mEntryAdapter = adapterFromKey,
        )
        assertEquals("com.tencent.mm", NotificationPackageExtractor.extractFromObject(rowViaAdapterField))
    }

    @Test
    fun extractFromObject_handlesR8ObfuscatedFieldsAndFallbackKeyString() {
        val wrapped = R8ObfuscatedHolder(
            FakeNotificationEntry(mSbn = FakeStatusBarNotification("com.alibaba.android.rimet"))
        )
        assertEquals("com.alibaba.android.rimet", NotificationPackageExtractor.extractFromObject(wrapped))

        val obfuscatedEntry = ObfuscatedNotificationEntry(
            f0 = "0|com.eg.android.AlipayGphone|42|null|10234",
            payloadText = "com.not.a.key.or.secret",
        )
        assertEquals("com.eg.android.AlipayGphone", NotificationPackageExtractor.extractFromObject(obfuscatedEntry))
    }

    @Test
    fun extractFromObject_terminatesOnCyclicReferences() {
        val node = CyclicNotificationEntry()
        node.mEntry = node
        assertNull(NotificationPackageExtractor.extractFromObject(node))
    }

    @Test
    fun parsePackageFromNotificationKey_andIsValidPackageName_validateEdgeCases() {
        assertEquals(
            "com.tencent.mm",
            NotificationPackageExtractor.parsePackageFromNotificationKey("0|com.tencent.mm|10|tag|1000")
        )
        assertNull(NotificationPackageExtractor.parsePackageFromNotificationKey(null))
        assertNull(NotificationPackageExtractor.parsePackageFromNotificationKey("not_int|com.tencent.mm|1"))
        assertNull(NotificationPackageExtractor.parsePackageFromNotificationKey("0|notpkg|1"))
        assertNull(NotificationPackageExtractor.parsePackageFromNotificationKey("0|com..mm|1"))
        assertNull(NotificationPackageExtractor.parsePackageFromNotificationKey("onlytwo|com.tencent.mm"))

        assertTrue(NotificationPackageExtractor.isValidPackageName("com.tencent.mm"))
        assertTrue(NotificationPackageExtractor.isValidPackageName("android"))
        assertEquals(
            "android",
            NotificationPackageExtractor.parsePackageFromNotificationKey("-1|android|27|null|1000")
        )
        assertEquals(
            "android",
            NotificationPackageExtractor.extractFromObject(FakeNotificationEntry(mSbn = FakeStatusBarNotification("android")))
        )
        assertFalse(NotificationPackageExtractor.isValidPackageName("ab"))
        assertFalse(NotificationPackageExtractor.isValidPackageName("nodot"))
        assertFalse(NotificationPackageExtractor.isValidPackageName(".leading.dot"))
        assertFalse(NotificationPackageExtractor.isValidPackageName("trailing.dot."))
        assertFalse(NotificationPackageExtractor.isValidPackageName("bad..pkg"))
        assertFalse(NotificationPackageExtractor.isValidPackageName("bad pkg.name"))
    }

    @Test
    fun describeArgsForDiagnostics_emitsTypesOnlyWithoutLeakingContent() {
        val entry = ObfuscatedNotificationEntry(
            f0 = "0|com.tencent.mm|42|null|10234",
            payloadText = "SUPER_SECRET_OTP_999888",
        )
        val diag = NotificationPackageExtractor.describeArgsForDiagnostics(
            arrayOf(NonCarrierContextLikeObject(), entry, "0|com.tencent.mm|1|null|100", null)
        )
        assertTrue(diag.contains("0:NonCarrierContextLikeObject"))
        assertTrue(diag.contains("1:ObfuscatedNotificationEntry(fields=String)"))
        assertTrue(diag.contains("2:CharSequence(key)"))
        assertTrue(diag.contains("3:null"))
        assertFalse(diag.contains("SUPER_SECRET_OTP_999888"))
        assertFalse(diag.contains("com.tencent.mm"))
    }
}
