package io.github.dopoil.antipeeppro.xposed.hooks

import android.os.SystemClock
import io.github.dopoil.antipeeppro.config.AppFilterMode
import io.github.dopoil.antipeeppro.config.ConfigSnapshot
import io.github.dopoil.antipeeppro.config.TargetScope

/**
 * Thread-safe correlation tracker between SystemUI notification arrivals / active heads-up entries
 * and subsequent AON authentication calls.
 *
 * Used by the Layer 3 framework-level fallback gate when an OS update changes or bypasses
 * `AonManagerWrapper.canShowHideHeadsUp`.
 */
class HeadsUpFilterTracker(
    private val clockMs: () -> Long = defaultClock,
) {
    enum class Source {
        HEADS_UP_MANAGER,
        NOTIFICATION_POSTED,
    }

    enum class FallbackAction {
        PASS_THROUGH,
        BYPASS_AS_VERIFIED,
    }

    data class TrackedNotification(
        val packageName: String,
        val source: Source,
        val timestampMs: Long,
    )

    data class GateEvaluation(
        val packageName: String?,
        val shouldProtect: Boolean,
        val timestampMs: Long,
    )

    data class FallbackDecision(
        val action: FallbackAction,
        val packageName: String?,
        val source: Source?,
        val reason: String,
    )

    private val lock = Any()
    private var lastHeadsUpManagerRecord: TrackedNotification? = null
    private var lastPostedRecord: TrackedNotification? = null
    private var lastGateEval: GateEvaluation? = null

    fun recordGateEvaluation(packageName: String?, shouldProtect: Boolean) {
        val sanitizedPkg = packageName?.trim()?.takeIf { NotificationPackageExtractor.isValidPackageName(it) }
        val now = safeNowMs()
        synchronized(lock) {
            lastGateEval = GateEvaluation(
                packageName = sanitizedPkg,
                shouldProtect = shouldProtect,
                timestampMs = now,
            )
        }
    }

    fun lastGateEvaluation(
        nowMs: Long = safeNowMs(),
        windowMs: Long = GATE_RECENT_WINDOW_MS,
    ): GateEvaluation? {
        synchronized(lock) {
            val eval = lastGateEval ?: return null
            return if (nowMs >= eval.timestampMs && nowMs - eval.timestampMs <= windowMs) {
                eval
            } else {
                null
            }
        }
    }

    fun recordNotification(packageName: String?, source: Source) {
        if (!NotificationPackageExtractor.isValidPackageName(packageName)) return
        val normalized = packageName!!.trim()
        if (source == Source.NOTIFICATION_POSTED && normalized == TargetScope.SYSTEM_UI.packageName) {
            return
        }
        val now = safeNowMs()
        val record = TrackedNotification(
            packageName = normalized,
            source = source,
            timestampMs = now,
        )
        synchronized(lock) {
            when (source) {
                Source.HEADS_UP_MANAGER -> lastHeadsUpManagerRecord = record
                Source.NOTIFICATION_POSTED -> lastPostedRecord = record
            }
        }
    }

    fun resolveActiveNotification(
        nowMs: Long = safeNowMs(),
        maxAgeMs: Long = ACTIVE_WINDOW_MS,
    ): TrackedNotification? {
        synchronized(lock) {
            val managerRec = lastHeadsUpManagerRecord?.takeIf {
                nowMs >= it.timestampMs && nowMs - it.timestampMs <= maxAgeMs
            }
            val postedRec = lastPostedRecord?.takeIf {
                nowMs >= it.timestampMs && nowMs - it.timestampMs <= maxAgeMs
            }
            return when {
                managerRec != null && postedRec != null -> {
                    if (postedRec.timestampMs > managerRec.timestampMs) postedRec else managerRec
                }
                managerRec != null -> managerRec
                else -> postedRec
            }
        }
    }

    fun evaluateAonFallback(
        config: ConfigSnapshot,
        activeManagerPackage: String? = null,
        nowMs: Long = safeNowMs(),
    ): FallbackDecision {
        synchronized(lock) {
            val explicitPkg = activeManagerPackage
                ?.trim()
                ?.takeIf { NotificationPackageExtractor.isValidPackageName(it) }
            val candidate: Pair<String, Source>? = if (explicitPkg != null) {
                explicitPkg to Source.HEADS_UP_MANAGER
            } else {
                resolveActiveNotificationLocked(nowMs, ACTIVE_WINDOW_MS)?.let { it.packageName to it.source }
            }

            val recentGate = lastGateEval?.takeIf {
                nowMs >= it.timestampMs && nowMs - it.timestampMs <= GATE_RECENT_WINDOW_MS
            }
            if (recentGate != null) {
                if (recentGate.shouldProtect) {
                    return FallbackDecision(
                        action = FallbackAction.PASS_THROUGH,
                        packageName = candidate?.first ?: recentGate.packageName,
                        source = candidate?.second,
                        reason = "gate_allowed",
                    )
                }
                if (candidate == null ||
                    recentGate.packageName == null ||
                    candidate.first == recentGate.packageName
                ) {
                    return FallbackDecision(
                        action = FallbackAction.BYPASS_AS_VERIFIED,
                        packageName = candidate?.first ?: recentGate.packageName,
                        source = candidate?.second,
                        reason = "gate_denied_followup",
                    )
                }
            }

            if (!config.masterEnabled || !config.headsUpEnabled) {
                return if (candidate != null) {
                    FallbackDecision(
                        action = FallbackAction.BYPASS_AS_VERIFIED,
                        packageName = candidate.first,
                        source = candidate.second,
                        reason = "heads_up_disabled",
                    )
                } else {
                    FallbackDecision(
                        action = FallbackAction.PASS_THROUGH,
                        packageName = null,
                        source = null,
                        reason = "no_active_notification_for_toggle_bypass",
                    )
                }
            }

            if (config.appFilterMode == AppFilterMode.ALL) {
                return FallbackDecision(
                    action = FallbackAction.PASS_THROUGH,
                    packageName = candidate?.first,
                    source = candidate?.second,
                    reason = "mode_all",
                )
            }

            if (candidate == null) {
                return FallbackDecision(
                    action = FallbackAction.PASS_THROUGH,
                    packageName = null,
                    source = null,
                    reason = "no_recent_notification",
                )
            }

            return if (config.shouldProtectHeadsUpPackage(candidate.first)) {
                FallbackDecision(
                    action = FallbackAction.PASS_THROUGH,
                    packageName = candidate.first,
                    source = candidate.second,
                    reason = "protected_package",
                )
            } else {
                FallbackDecision(
                    action = FallbackAction.BYPASS_AS_VERIFIED,
                    packageName = candidate.first,
                    source = candidate.second,
                    reason = "filtered_out_package",
                )
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            lastHeadsUpManagerRecord = null
            lastPostedRecord = null
            lastGateEval = null
        }
    }

    private fun resolveActiveNotificationLocked(
        nowMs: Long,
        maxAgeMs: Long,
    ): TrackedNotification? {
        val managerRec = lastHeadsUpManagerRecord?.takeIf {
            nowMs >= it.timestampMs && nowMs - it.timestampMs <= maxAgeMs
        }
        val postedRec = lastPostedRecord?.takeIf {
            nowMs >= it.timestampMs && nowMs - it.timestampMs <= maxAgeMs
        }
        return when {
            managerRec != null && postedRec != null -> {
                if (postedRec.timestampMs > managerRec.timestampMs) postedRec else managerRec
            }
            managerRec != null -> managerRec
            else -> postedRec
        }
    }

    private fun safeNowMs(): Long = runCatching { clockMs() }.getOrDefault(0L)

    companion object {
        const val ACTIVE_WINDOW_MS = 1_500L
        const val GATE_RECENT_WINDOW_MS = 800L

        private val defaultClock: () -> Long = {
            runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        }
    }
}
