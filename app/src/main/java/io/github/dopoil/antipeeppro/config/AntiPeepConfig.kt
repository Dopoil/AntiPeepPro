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

enum class MultiFaceStrategy(val wireValue: String) {
    STRICT("strict"),
    FAST_OPTIMISTIC("fast_optimistic");

    companion object {
        fun fromWire(value: String?): MultiFaceStrategy {
            return entries.firstOrNull { it.wireValue == value } ?: STRICT
        }
    }
}

enum class LockscreenRevealMode(val wireValue: String) {
    ONCE_UNTIL_SCREEN_OFF("once"),
    CONTINUOUS_GUARD("continuous");

    companion object {
        fun fromWire(value: String?): LockscreenRevealMode {
            return entries.firstOrNull { it.wireValue == value } ?: ONCE_UNTIL_SCREEN_OFF
        }
    }
}

data class ConfigSnapshot(
    val masterEnabled: Boolean = AntiPeepConfig.DEFAULT_MASTER_ENABLED,
    val backendMode: AonBackendMode = AonBackendMode.AUTO,
    val headsUpEnabled: Boolean = AntiPeepConfig.DEFAULT_HEADS_UP_ENABLED,
    val headsCallEnabled: Boolean = AntiPeepConfig.DEFAULT_HEADS_CALL_ENABLED,
    val browserEnabled: Boolean = AntiPeepConfig.DEFAULT_BROWSER_ENABLED,
    val lockscreenRevealEnabled: Boolean = AntiPeepConfig.DEFAULT_LOCKSCREEN_REVEAL_ENABLED,
    val lockscreenRevealMode: LockscreenRevealMode = LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF,
    val recheckIntervalMs: Int = AntiPeepConfig.DEFAULT_RECHECK_INTERVAL_MS,
    val backoffMaxMs: Int = AntiPeepConfig.DEFAULT_BACKOFF_MAX_MS,
    val hideGraceMs: Int = AntiPeepConfig.DEFAULT_HIDE_GRACE_MS,
    val initialTimeoutMs: Int = AntiPeepConfig.DEFAULT_INITIAL_TIMEOUT_MS,
    val appFilterMode: AppFilterMode = AppFilterMode.ALL,
    val filteredPackages: Set<String> = emptySet(),
    val multiFaceEnabled: Boolean = AntiPeepConfig.DEFAULT_MULTI_FACE_ENABLED,
    val multiFaceStrategy: MultiFaceStrategy = MultiFaceStrategy.STRICT,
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

    fun shouldProtectLockscreenPackage(packageName: String?): Boolean {
        if (!masterEnabled || !lockscreenRevealEnabled) return false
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
    const val KEY_LOCKSCREEN_REVEAL_ENABLED = "lockscreen_reveal_enabled"
    const val KEY_LOCKSCREEN_REVEAL_MODE = "lockscreen_reveal_mode"
    const val KEY_RECHECK_INTERVAL_MS = "recheck_interval_ms"
    const val KEY_BACKOFF_MAX_MS = "backoff_max_ms"
    const val KEY_HIDE_GRACE_MS = "hide_grace_ms"
    const val KEY_INITIAL_TIMEOUT_MS = "initial_timeout_ms"
    const val KEY_APP_FILTER_MODE = "app_filter_mode"

    /**
     * Plain-string newline-delimited package list to avoid libxposed RemotePreferences
     * Bundle.putSerializable(Set) issues with Kotlin EmptySet / SingletonSet across Binder IPC.
     */
    const val KEY_FILTERED_PACKAGES_CSV = "filtered_packages_csv"

    /** Legacy StringSet key retained only for seamless one-way migration read from v1.0.0. */
    const val KEY_FILTERED_PACKAGES_LEGACY = "filtered_packages"

    const val KEY_MULTI_FACE_ENABLED = "multi_face_enabled"
    const val KEY_MULTI_FACE_STRATEGY = "multi_face_strategy"
    const val KEY_DEBUG_LOG = "debug_log"

    const val DEFAULT_MASTER_ENABLED = true
    const val DEFAULT_HEADS_UP_ENABLED = true
    const val DEFAULT_HEADS_CALL_ENABLED = true
    const val DEFAULT_BROWSER_ENABLED = true
    const val DEFAULT_LOCKSCREEN_REVEAL_ENABLED = false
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

    fun encodePackageListCsv(packages: Collection<String>): String {
        return packages
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .joinToString("\n")
    }

    fun parsePackageListCsv(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw
            .split('\n', ',')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    fun from(prefs: SharedPreferences?): ConfigSnapshot {
        if (prefs == null) return ConfigSnapshot()

        // Isolate each key read so a single malformed preference can never wipe out other settings.
        fun safeBool(key: String, default: Boolean): Boolean =
            runCatching { prefs.getBoolean(key, default) }.getOrDefault(default)

        fun safeInt(key: String, default: Int, range: IntRange): Int =
            runCatching { prefs.getInt(key, default) }.getOrDefault(default).coerceIn(range.first, range.last)

        fun safeString(key: String, default: String): String =
            runCatching { prefs.getString(key, default) ?: default }.getOrDefault(default)

        val recheck = safeInt(KEY_RECHECK_INTERVAL_MS, DEFAULT_RECHECK_INTERVAL_MS, RECHECK_RANGE)
        val backoffMax = maxOf(
            safeInt(KEY_BACKOFF_MAX_MS, DEFAULT_BACKOFF_MAX_MS, BACKOFF_MAX_RANGE),
            recheck,
        )
        val hideGrace = safeInt(KEY_HIDE_GRACE_MS, DEFAULT_HIDE_GRACE_MS, HIDE_GRACE_RANGE)
        val initialTimeout = safeInt(KEY_INITIAL_TIMEOUT_MS, DEFAULT_INITIAL_TIMEOUT_MS, INITIAL_TIMEOUT_RANGE)

        val filteredPackages: Set<String> = runCatching {
            val hasCsv = runCatching { prefs.contains(KEY_FILTERED_PACKAGES_CSV) }.getOrDefault(false)
            if (hasCsv) {
                parsePackageListCsv(prefs.getString(KEY_FILTERED_PACKAGES_CSV, ""))
            } else {
                // Backward-compatible migration read for v1.0.0 StringSet entries
                prefs.getStringSet(KEY_FILTERED_PACKAGES_LEGACY, null)
                    ?.asSequence()
                    ?.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
                    ?.toSet()
                    ?: emptySet()
            }
        }.getOrDefault(emptySet())

        return ConfigSnapshot(
            masterEnabled = safeBool(KEY_MASTER_ENABLED, DEFAULT_MASTER_ENABLED),
            backendMode = AonBackendMode.fromWire(safeString(KEY_BACKEND_MODE, AonBackendMode.AUTO.wireValue)),
            headsUpEnabled = safeBool(KEY_HEADS_UP_ENABLED, DEFAULT_HEADS_UP_ENABLED),
            headsCallEnabled = safeBool(KEY_HEADS_CALL_ENABLED, DEFAULT_HEADS_CALL_ENABLED),
            browserEnabled = safeBool(KEY_BROWSER_ENABLED, DEFAULT_BROWSER_ENABLED),
            lockscreenRevealEnabled = safeBool(KEY_LOCKSCREEN_REVEAL_ENABLED, DEFAULT_LOCKSCREEN_REVEAL_ENABLED),
            lockscreenRevealMode = LockscreenRevealMode.fromWire(
                safeString(KEY_LOCKSCREEN_REVEAL_MODE, LockscreenRevealMode.ONCE_UNTIL_SCREEN_OFF.wireValue)
            ),
            recheckIntervalMs = recheck,
            backoffMaxMs = backoffMax,
            hideGraceMs = hideGrace,
            initialTimeoutMs = initialTimeout,
            appFilterMode = AppFilterMode.fromWire(safeString(KEY_APP_FILTER_MODE, AppFilterMode.ALL.wireValue)),
            filteredPackages = filteredPackages,
            multiFaceEnabled = safeBool(KEY_MULTI_FACE_ENABLED, DEFAULT_MULTI_FACE_ENABLED),
            multiFaceStrategy = MultiFaceStrategy.fromWire(
                safeString(KEY_MULTI_FACE_STRATEGY, MultiFaceStrategy.STRICT.wireValue)
            ),
            debugLog = safeBool(KEY_DEBUG_LOG, DEFAULT_DEBUG_LOG),
        )
    }
}
