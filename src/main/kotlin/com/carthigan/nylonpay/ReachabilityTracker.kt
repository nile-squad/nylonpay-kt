package com.carthigan.nylonpay

import java.net.NoRouteToHostException
import java.net.UnknownHostException

/**
 * Per-client reachability tracker implementing Spec 2.4.0 / Invariant 35.
 *
 * - A recent success (within 5 minutes) skips down-checks.
 * - Memory older than 5 minutes is stale and triggers a fresh check.
 * - On cold start (no memory yet), the signed request itself is the check.
 * - After an unreachable failure, a 15-second re-check pause prevents poll
 *   loops from hammering the server; after 15 seconds, a dedicated unsigned
 *   `POST {}` probe runs before the next signed request.
 */
internal class ReachabilityTracker(
    private val probe: (() -> String?)? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val successFreshMs: Long = DEFAULT_SUCCESS_FRESH_MS,
    private val downRecheckMs: Long = DEFAULT_DOWN_RECHECK_MS,
) {
    private var lastSuccessAt: Long? = null
    private var lastCheckAt: Long? = null
    private var lastFailed: Boolean = false
    private var lastReason: String? = null

    fun beforeSend(): NylonPayException? {
        val action = synchronized(this) {
            val t = nowMs()
            val checkAt = lastCheckAt
            val successAt = lastSuccessAt

            when {
                checkAt != null && (t - checkAt) >= successFreshMs -> CheckAction.PROBE
                !lastFailed && successAt != null && (t - successAt) < successFreshMs -> CheckAction.ALLOW
                lastFailed -> {
                    if (checkAt != null && (t - checkAt) < downRecheckMs) {
                        CheckAction.BLOCKED(lastReason ?: NylonPayException.UNREACHABLE_NYLON_DOWN)
                    } else {
                        CheckAction.PROBE
                    }
                }
                successAt == null -> CheckAction.ALLOW
                else -> CheckAction.PROBE
            }
        }

        return when (action) {
            is CheckAction.ALLOW -> null
            is CheckAction.BLOCKED -> unreachableException(action.reason)
            is CheckAction.PROBE -> runCheck()
        }
    }

    private fun runCheck(): NylonPayException? {
        synchronized(this) {
            lastCheckAt = nowMs()
        }
        val probeFn = probe ?: return null
        val reason = probeFn()
        if (reason == null) {
            noteUp()
            return null
        }
        noteDown(reason)
        return unreachableException(reason)
    }

    @Synchronized
    fun noteUp() {
        val t = nowMs()
        lastSuccessAt = t
        lastCheckAt = t
        lastFailed = false
        lastReason = null
    }

    @Synchronized
    fun noteDown(reason: String) {
        lastFailed = true
        lastReason = reason
        lastCheckAt = nowMs()
    }

    private sealed class CheckAction {
        data object ALLOW : CheckAction()
        data object PROBE : CheckAction()
        data class BLOCKED(val reason: String) : CheckAction()
    }

    companion object {
        const val DEFAULT_SUCCESS_FRESH_MS = 5 * 60 * 1000L
        const val DEFAULT_DOWN_RECHECK_MS = 15_000L
        const val DEFAULT_PROBE_TIMEOUT_MS = 3_000L

        val GATEWAY_DOWN_STATUSES = setOf(502, 503, 504)

        private val HOST_OFFLINE_PATTERN = Regex(
            "no such host|temporary failure in name resolution|name or service not known|" +
                "nodename nor servname|network is unreachable|network is down|" +
                "host is unreachable|no route to host|getaddrinfo|enotfound|enetunreach|ehostunreach",
            RegexOption.IGNORE_CASE,
        )

        fun classifyHttpStatus(statusCode: Int): String? {
            return if (statusCode in GATEWAY_DOWN_STATUSES) {
                NylonPayException.UNREACHABLE_NYLON_DOWN
            } else {
                null
            }
        }

        fun classifyUnreachable(error: Throwable): String {
            var current: Throwable? = error
            val seen = mutableSetOf<Throwable>()
            while (current != null && seen.add(current)) {
                if (current is UnknownHostException || current is NoRouteToHostException) {
                    return NylonPayException.UNREACHABLE_HOST_OFFLINE
                }
                val msg = current.message
                if (msg != null && HOST_OFFLINE_PATTERN.containsMatchIn(msg)) {
                    return NylonPayException.UNREACHABLE_HOST_OFFLINE
                }
                current = current.cause
            }
            return NylonPayException.UNREACHABLE_NYLON_DOWN
        }

        fun unreachableException(reason: String, cause: Throwable? = null): NylonPayException {
            val explicitReason = if (reason == NylonPayException.UNREACHABLE_HOST_OFFLINE) {
                "NETWORK"
            } else {
                "SERVICES_DOWN"
            }
            return NylonPayException(
                message = reason,
                category = "network",
                retryable = true,
                explicitReason = explicitReason,
                cause = cause,
            )
        }
    }
}
