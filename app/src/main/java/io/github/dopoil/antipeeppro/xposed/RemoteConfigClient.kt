package io.github.dopoil.antipeeppro.xposed

import android.content.SharedPreferences
import io.github.dopoil.antipeeppro.config.AntiPeepConfig
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.CopyOnWriteArraySet

object RemoteConfigClient {
    @Volatile
    var current: ConfigSnapshot = ConfigSnapshot()
        private set

    @Volatile
    var bound: Boolean = false
        private set

    @Volatile
    private var prefsRef: SharedPreferences? = null

    private val listeners = CopyOnWriteArraySet<(ConfigSnapshot) -> Unit>()

    private val changeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        val updated = AntiPeepConfig.from(prefs)
        current = updated
        ModuleLog.d("RemotePreferences updated: key=$key master=${updated.masterEnabled}")
        for (listener in listeners) {
            runCatching { listener(updated) }
        }
    }

    fun addListener(listener: (ConfigSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (ConfigSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun bind(xposed: XposedInterface): Boolean {
        val existing = prefsRef
        if (existing != null) {
            current = AntiPeepConfig.from(existing)
            return bound
        }
        val prefs = runCatching {
            xposed.getRemotePreferences(AntiPeepConfig.PREFS_GROUP)
        }.onFailure { tr ->
            ModuleLog.w("getRemotePreferences failed, falling back to defaults", tr)
        }.getOrNull()

        if (prefs == null) {
            bound = false
            current = ConfigSnapshot()
            return false
        }

        prefsRef = prefs
        bound = true
        current = AntiPeepConfig.from(prefs)
        runCatching { prefs.registerOnSharedPreferenceChangeListener(changeListener) }
        return true
    }
}
