package io.github.dopoil.antipeeppro.xposed

import android.content.SharedPreferences
import android.os.SystemClock
import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Cross-process RemotePreferences reader for hooked scopes.
 *
 * Unlike relying solely on [SharedPreferences.OnSharedPreferenceChangeListener] (which may be a
 * no-op or unsupported on read-only remote preference proxies in some LSPosed builds), this client
 * both listens for push notifications AND transparently refreshes from the backing in-memory
 * RemotePreferences map on read, guaranteeing immediate live propagation for whitelist/blacklist
 * and switches without requiring a soft reboot.
 */
object RemoteConfigClient {
    private const val HOT_READ_REFRESH_INTERVAL_MS = 250L

    @Volatile
    private var cachedSnapshot: ConfigSnapshot = ConfigSnapshot()

    @Volatile
    private var lastSyncAtMs: Long = 0L

    @Volatile
    var bound: Boolean = false
        private set

    @Volatile
    private var xposedRef: XposedInterface? = null

    @Volatile
    private var prefsRef: SharedPreferences? = null

    private val listeners = CopyOnWriteArraySet<(ConfigSnapshot) -> Unit>()

    private val changeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        val updated = refreshFromPrefs(prefs, forceNotify = true)
        ModuleLog.d(
            "RemotePreferences listener: key=$key master=${updated.masterEnabled} " +
                "filter=${updated.appFilterMode.wireValue}(${updated.filteredPackages.size})"
        )
    }

    /**
     * Returns the latest config snapshot (auto-refreshing from RemotePreferences at most once
     * every [HOT_READ_REFRESH_INTERVAL_MS] for high-frequency hooks like hasSystemFeature).
     */
    val current: ConfigSnapshot
        get() {
            val now = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
            if (now == 0L || now - lastSyncAtMs >= HOT_READ_REFRESH_INTERVAL_MS) {
                return currentFresh()
            }
            return cachedSnapshot
        }

    /**
     * Immediately reads the latest live state from RemotePreferences (zero throttle).
     * Ideal for event-driven gates such as heads-up notification filtering and AON start.
     */
    fun currentFresh(): ConfigSnapshot {
        val prefs = resolvePrefs() ?: return cachedSnapshot
        return refreshFromPrefs(prefs, forceNotify = false)
    }

    fun addListener(listener: (ConfigSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (ConfigSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun bind(xposed: XposedInterface): Boolean {
        xposedRef = xposed
        val existing = prefsRef
        if (existing != null) {
            refreshFromPrefs(existing, forceNotify = false)
            return bound
        }
        val prefs = runCatching {
            xposed.getRemotePreferences(AntiPeepConfig.PREFS_GROUP)
        }.onFailure { tr ->
            ModuleLog.w("getRemotePreferences failed, falling back to defaults", tr)
        }.getOrNull()

        if (prefs == null) {
            bound = false
            cachedSnapshot = ConfigSnapshot()
            return false
        }

        prefsRef = prefs
        bound = true
        refreshFromPrefs(prefs, forceNotify = false)
        runCatching { prefs.registerOnSharedPreferenceChangeListener(changeListener) }
        return true
    }

    private fun resolvePrefs(): SharedPreferences? {
        prefsRef?.let { return it }
        val xp = xposedRef ?: return null
        val prefs = runCatching { xp.getRemotePreferences(AntiPeepConfig.PREFS_GROUP) }.getOrNull()
            ?: return null
        prefsRef = prefs
        bound = true
        runCatching { prefs.registerOnSharedPreferenceChangeListener(changeListener) }
        return prefs
    }

    private fun refreshFromPrefs(prefs: SharedPreferences, forceNotify: Boolean): ConfigSnapshot {
        val previous = cachedSnapshot
        val updated = AntiPeepConfig.from(prefs)
        cachedSnapshot = updated
        lastSyncAtMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        if (forceNotify || updated != previous) {
            for (listener in listeners) {
                runCatching { listener(updated) }
            }
        }
        return updated
    }
}
