package io.github.dopoil.antipeeppro.config

import android.content.SharedPreferences

enum class AppFilterMode(val wireValue: String) {
    ALL("all"),
    ONLY_SELECTED("only_selected"),
    EXCLUDE_SELECTED("exclude_selected");

    companion object {
        fun fromWire(value: String?): AppFilterMode {
            return entries.firstOrNull { it.wireValue == value } ?: ALL
        }
    }
}

enum class AonBackendMode(val wireValue: String) {
    AUTO("auto"),
    FORCE_2D_FACE("force_2d"),
    NATIVE_ONLY("native_only");

    companion object {
        fun fromWire(value: String?): AonBackendMode {
            return entries.firstOrNull { it.wireValue == value } ?: AUTO
        }
    }
}

data class ConfigSnapshot(
    val masterEnabled: Boolean = AntiPeepConfig.DEFAULT_MASTER_ENABLED,
    val backendMode: AonBackendMode = AonBackendMode.AUTO,
    val headsUpEnabled: Boolean = AntiPeepConfig.DEFAULT_HEADS_UP_ENABLED,
    val headsCallEnabled: Boolean = AntiPeepConfig.DEFAULT_HEADS_CALL_ENABLED,
    val browserEnabled: Boolean = AntiPeepConfig.DEFAULT_BROWSER_ENABLED,
    val recheckIntervalMs: Int = AntiPeepConfig.DEFAULT_RECHECK_INTERVAL_MS,
    val backoffMaxMs: Int = AntiPeepConfig.DEFAULT_BACKOFF_MAX_MS,
    val hideGraceMs: Int = AntiPeepConfig.DEFAULT_HIDE_GRACE_MS,
    val initialTimeoutMs: Int = AntiPeepConfig.DEFAULT_INITIAL_TIMEOUT_MS,
    val appFilterMode: AppFilterMode = AppFilterMode.ALL,
    val filteredPackages: Set<String> = emptySet(),
    val multiFaceEnabled: Boolean = AntiPeepConfig.DEFAULT_MULTI_FACE_ENABLED,
    val debugLog: Boolean = AntiPeepConfig.DEFAULT_DEBUG_LOG,
) {
    fun shouldProtectHeadsUpPackage(packageName: String?): Boolean {
        if (!masterEnabled || !headsUpEnabled) return false
        if (packageName.isNullOrBlank()) return appFilterMode != AppFilterMode.ONLY_SELECTED
        return when (appFilterMode) {
            AppFilterMode.ALL -> true
            AppFilterMode.ONLY_SELECTED -> packageName in filteredPackages
            AppFilterMode.EXCLUDE_SELECTED -> packageName !in filteredPackages
        }
    }
}

object AntiPeepConfig {
    const val PREFS_GROUP = "antipeep_config"

    const val KEY_MASTER_ENABLED = "master_enabled"
    const val KEY_BACKEND_MODE = "backend_mode"
    const val KEY_HEADS_UP_ENABLED = "heads_up_enabled"
    const val KEY_HEADS_CALL_ENABLED = "heads_call_enabled"
    const val KEY_BROWSER_ENABLED = "browser_enabled"
    const val KEY_RECHECK_INTERVAL_MS = "recheck_interval_ms"
    const val KEY_BACKOFF_MAX_MS = "backoff_max_ms"
    const val KEY_HIDE_GRACE_MS = "hide_grace_ms"
    const val KEY_INITIAL_TIMEOUT_MS = "initial_timeout_ms"
    const val KEY_APP_FILTER_MODE = "app_filter_mode"
    const val KEY_FILTERED_PACKAGES = "filtered_packages"
    const val KEY_MULTI_FACE_ENABLED = "multi_face_enabled"
    const val KEY_DEBUG_LOG = "debug_log"

    const val DEFAULT_MASTER_ENABLED = true
    const val DEFAULT_HEADS_UP_ENABLED = true
    const val DEFAULT_HEADS_CALL_ENABLED = true
    const val DEFAULT_BROWSER_ENABLED = true
    const val DEFAULT_RECHECK_INTERVAL_MS = 600
    const val DEFAULT_BACKOFF_MAX_MS = 1000
    const val DEFAULT_HIDE_GRACE_MS = 1200
    const val DEFAULT_INITIAL_TIMEOUT_MS = 2500
    const val DEFAULT_MULTI_FACE_ENABLED = false
    const val DEFAULT_DEBUG_LOG = false

    val RECHECK_RANGE = 200..2000
    val BACKOFF_MAX_RANGE = 400..3000
    val HIDE_GRACE_RANGE = 500..3000
    val INITIAL_TIMEOUT_RANGE = 1000..5000

    fun from(prefs: SharedPreferences?): ConfigSnapshot {
        if (prefs == null) return ConfigSnapshot()
        return runCatching {
            val recheck = prefs.getInt(KEY_RECHECK_INTERVAL_MS, DEFAULT_RECHECK_INTERVAL_MS)
                .coerceIn(RECHECK_RANGE.first, RECHECK_RANGE.last)
            val backoffMax = prefs.getInt(KEY_BACKOFF_MAX_MS, DEFAULT_BACKOFF_MAX_MS)
                .coerceIn(BACKOFF_MAX_RANGE.first, BACKOFF_MAX_RANGE.last)
            val hideGrace = prefs.getInt(KEY_HIDE_GRACE_MS, DEFAULT_HIDE_GRACE_MS)
                .coerceIn(HIDE_GRACE_RANGE.first, HIDE_GRACE_RANGE.last)
            val initialTimeout = prefs.getInt(KEY_INITIAL_TIMEOUT_MS, DEFAULT_INITIAL_TIMEOUT_MS)
                .coerceIn(INITIAL_TIMEOUT_RANGE.first, INITIAL_TIMEOUT_RANGE.last)
            val rawPackages = prefs.getStringSet(KEY_FILTERED_PACKAGES, emptySet())
                ?.filter { it.isNotBlank() }
                ?.toSet()
                ?: emptySet()

            ConfigSnapshot(
                masterEnabled = prefs.getBoolean(KEY_MASTER_ENABLED, DEFAULT_MASTER_ENABLED),
                backendMode = AonBackendMode.fromWire(
                    prefs.getString(KEY_BACKEND_MODE, AonBackendMode.AUTO.wireValue)
                ),
                headsUpEnabled = prefs.getBoolean(KEY_HEADS_UP_ENABLED, DEFAULT_HEADS_UP_ENABLED),
                headsCallEnabled = prefs.getBoolean(KEY_HEADS_CALL_ENABLED, DEFAULT_HEADS_CALL_ENABLED),
                browserEnabled = prefs.getBoolean(KEY_BROWSER_ENABLED, DEFAULT_BROWSER_ENABLED),
                recheckIntervalMs = recheck,
                backoffMaxMs = maxOf(backoffMax, recheck),
                hideGraceMs = hideGrace,
                initialTimeoutMs = initialTimeout,
                appFilterMode = AppFilterMode.fromWire(
                    prefs.getString(KEY_APP_FILTER_MODE, AppFilterMode.ALL.wireValue)
                ),
                filteredPackages = rawPackages,
                multiFaceEnabled = prefs.getBoolean(KEY_MULTI_FACE_ENABLED, DEFAULT_MULTI_FACE_ENABLED),
                debugLog = prefs.getBoolean(KEY_DEBUG_LOG, DEFAULT_DEBUG_LOG),
            )
        }.getOrDefault(ConfigSnapshot())
    }
}
