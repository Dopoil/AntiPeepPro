package io.github.dopoil.antipeeppro.xposed

import android.content.SharedPreferences
import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RemoteConfigClientTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                val changedKeys = ArrayList<String>(pending.size)
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                    changedKeys.add(k)
                }
                for (key in changedKeys) {
                    for (listener in listeners) {
                        listener.onSharedPreferenceChanged(this@InMemorySharedPreferences, key)
                    }
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }
    }

    private val clock = AtomicLong(1_000L)

    @Before
    fun setUp() {
        RemoteConfigClient.resetForTest()
        clock.set(1_000L)
        RemoteConfigClient.setClockForTest { clock.get() }
    }

    @After
    fun tearDown() {
        RemoteConfigClient.resetForTest()
    }

    @Test
    fun bindFailure_respectsBackoff_andAutoRebindsAfterCooldown() {
        val prefs = InMemorySharedPreferences().apply {
            edit()
                .putString(AntiPeepConfig.KEY_APP_FILTER_MODE, AppFilterMode.ONLY_SELECTED.wireValue)
                .putString(AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV, "com.tencent.mm\ncom.eg.android.AlipayGphone")
                .commit()
        }
        val calls = AtomicInteger(0)
        var shouldFail = true

        val initialBound = RemoteConfigClient.bindProviderForTest {
            calls.incrementAndGet()
            if (shouldFail) null else prefs
        }
        assertFalse(initialBound)
        assertFalse(RemoteConfigClient.bound)
        assertEquals(AppFilterMode.ALL, RemoteConfigClient.currentFresh().appFilterMode)
        assertEquals(1, calls.get())

        // Within 2000ms backoff window -> should NOT invoke provider again
        shouldFail = false
        clock.set(2_500L)
        assertEquals(AppFilterMode.ALL, RemoteConfigClient.currentFresh().appFilterMode)
        assertEquals(1, calls.get())

        // After >= 2000ms cooldown -> auto rebinds and loads whitelist immediately
        clock.set(3_000L)
        val recovered = RemoteConfigClient.currentFresh()
        assertTrue(RemoteConfigClient.bound)
        assertEquals(2, calls.get())
        assertEquals(AppFilterMode.ONLY_SELECTED, recovered.appFilterMode)
        assertEquals(setOf("com.tencent.mm", "com.eg.android.AlipayGphone"), recovered.filteredPackages)
        assertTrue(recovered.shouldProtectHeadsUpPackage("com.tencent.mm"))
        assertFalse(recovered.shouldProtectHeadsUpPackage("com.ss.android.ugc.aweme"))
    }

    @Test
    fun rebindIfNeeded_recoversImmediatelyEvenBeforeBackoffExpires() {
        val prefs = InMemorySharedPreferences().apply {
            edit()
                .putString(AntiPeepConfig.KEY_APP_FILTER_MODE, AppFilterMode.EXCLUDE_SELECTED.wireValue)
                .putString(AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV, "com.example.ignored")
                .commit()
        }
        var returnNull = true
        assertFalse(RemoteConfigClient.bindProviderForTest { if (returnNull) null else prefs })
        assertFalse(RemoteConfigClient.bound)

        returnNull = false
        clock.set(1_200L) // Only 200ms elapsed
        assertTrue(RemoteConfigClient.rebindIfNeeded())
        assertTrue(RemoteConfigClient.bound)
        assertEquals(AppFilterMode.EXCLUDE_SELECTED, RemoteConfigClient.currentFresh().appFilterMode)
        assertFalse(RemoteConfigClient.currentFresh().shouldProtectHeadsUpPackage("com.example.ignored"))
    }

    @Test
    fun liveUpdates_triggerListenersAndUpdateDiagnosticSummary() {
        val prefs = InMemorySharedPreferences()
        assertTrue(RemoteConfigClient.bindProviderForTest { prefs })

        val updates = ArrayList<ConfigSnapshot>()
        RemoteConfigClient.addListener { updates.add(it) }

        prefs.edit()
            .putString(AntiPeepConfig.KEY_APP_FILTER_MODE, AppFilterMode.ONLY_SELECTED.wireValue)
            .putString(AntiPeepConfig.KEY_FILTERED_PACKAGES_CSV, "com.tencent.mm")
            .apply()

        assertTrue(updates.isNotEmpty())
        val latest = updates.last()
        assertEquals(AppFilterMode.ONLY_SELECTED, latest.appFilterMode)
        assertEquals(setOf("com.tencent.mm"), latest.filteredPackages)

        val summary = RemoteConfigClient.diagnosticSummary()
        assertTrue(summary.contains("bound=true"))
        assertTrue(summary.contains("mode=only_selected"))
        assertTrue(summary.contains("listSize=1"))
    }
}
