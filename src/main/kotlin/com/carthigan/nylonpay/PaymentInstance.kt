package com.carthigan.nylonpay

import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Event-driven payment handle returned by [NylonPayClient.collectPaymentAsync]
 * and [NylonPayClient.makePayoutAsync].
 *
 * Implements the PaymentInstance contract from the Nylon Pay SDK spec:
 * - Immutable [reference]
 * - Chainable [on], [once], [off] event subscriptions with late-subscriber replay
 * - Single-flight jittered polling with backoff (2s base, doubles every 2m, 15s cap)
 * - Optional [maxPollDuration], [maxPollAttempts], and [onDelayed] ("wait" | "return")
 * - [waitForCompletion] resolves with the full [TransactionStatus] on success
 *   (or delayed pending when `onDelayed == "return"`), or `null` on failure,
 *   cancellation, timeout, or error. Never throws.
 */
class PaymentInstance internal constructor(
    val reference: String,
    initialStatus: String,
    private val fetchStatus: (String) -> TransactionStatus,
    private val fetchTransaction: (String) -> TransactionStatus,
    private val pollInterval: Duration = Duration.ofSeconds(2),
    private val maxPollDuration: Duration? = null,
    private val maxPollAttempts: Int? = null,
    private val onDelayed: String = "wait",
    initialError: NylonPayException? = null,
) {
    private val lock = Any()
    private val done = CountDownLatch(1)
    private val closed = AtomicBoolean(false)
    private val random = SecureRandom()

    @Volatile
    private var currentStatus: String = normalizeStatus(initialStatus)

    @Volatile
    private var finalTransaction: TransactionStatus? = null

    @Volatile
    private var finalError: NylonPayException? = null

    private var resolved: Boolean = false
    private var earlyReturn: Boolean = false
    private var lastStatusEvent: PaymentEvent? = null
    private val fired = mutableMapOf<PaymentEvent, EventData>()

    private data class Subscription(val handler: PaymentEventHandler, val once: Boolean)
    private val listeners = mutableMapOf<PaymentEvent, MutableList<Subscription>>()

    private val worker: Thread

    /** Current observed transaction status. */
    val status: String get() = currentStatus

    /** Full transaction record once resolved (available even on failure/cancellation). */
    val transaction: TransactionStatus? get() = finalTransaction

    /** Last error if the instance resolved with an error. */
    val error: NylonPayException? get() = finalError

    init {
        worker = Thread({
            if (initialError != null) {
                resolveWithError(initialError)
            } else {
                runPollLoop()
            }
        }, "nylonpay-poll-$reference").apply {
            isDaemon = true
            start()
        }
    }

    /** Register a handler for [event]. Replays immediately if already fired. */
    fun on(event: PaymentEvent, handler: PaymentEventHandler): PaymentInstance {
        subscribe(event, handler, once = false)
        return this
    }

    /** Register a handler that fires at most once, then unsubscribes. */
    fun once(event: PaymentEvent, handler: PaymentEventHandler): PaymentInstance {
        subscribe(event, handler, once = true)
        return this
    }

    /** Remove a previously registered handler (added via [on] or [once]). */
    fun off(event: PaymentEvent, handler: PaymentEventHandler): PaymentInstance {
        synchronized(lock) {
            listeners[event]?.removeAll { it.handler == handler }
        }
        return this
    }

    /**
     * Block until a terminal state is reached (or delayed return / cap / close).
     * Returns the full [TransactionStatus] on success (or delayed early return),
     * or `null` on failure, cancellation, timeout, or error. Never throws.
     */
    fun waitForCompletion(): TransactionStatus? {
        try {
            done.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        synchronized(lock) {
            if (earlyReturn) return finalTransaction
            if (finalError != null) return null
            val tx = finalTransaction ?: return null
            return if (tx.status.equals("successful", ignoreCase = true)) tx else null
        }
    }

    /** Stop polling and release the background polling thread. Safe to call repeatedly. */
    fun close() {
        if (closed.compareAndSet(false, true)) {
            worker.interrupt()
            resolveWithError(
                NylonPayException(
                    message = "The request was cancelled before it completed",
                    category = "timeout",
                    retryable = false,
                    explicitReason = "TIMEOUT",
                ),
            )
        }
    }

    private fun subscribe(event: PaymentEvent, handler: PaymentEventHandler, once: Boolean) {
        val replay: EventData? = synchronized(lock) {
            val already = fired[event]
            if (already == null) {
                listeners.getOrPut(event) { mutableListOf() }.add(Subscription(handler, once))
            }
            already
        }
        if (replay != null) {
            invokeSafe(handler, replay)
        }
    }

    private fun runPollLoop() {
        if (NylonPayClient.isTerminalStatus(currentStatus)) {
            handleTerminal(currentStatus)
            return
        }

        // Emit processing once for initial non-terminal state (pending/processing/on_hold).
        val initialEvent = statusToEvent(currentStatus)
        if (initialEvent != null) {
            synchronized(lock) { lastStatusEvent = initialEvent }
            emit(initialEvent, null, null)
        }

        val startMs = System.currentTimeMillis()
        val maxDurMs = maxPollDuration?.toMillis()
        val baseIntervalMs = pollInterval.toMillis().coerceAtLeast(1L)
        var attempts = 0

        while (!closed.get()) {
            val elapsedMs = System.currentTimeMillis() - startMs
            if (maxPollAttempts != null && attempts >= maxPollAttempts) {
                resolveWithError(
                    NylonPayException(
                        message = "Timed out waiting for the transaction status to update",
                        category = "timeout",
                        retryable = true,
                        explicitReason = "TIMEOUT",
                    ),
                )
                return
            }
            if (maxDurMs != null && elapsedMs >= maxDurMs) {
                resolveWithError(
                    NylonPayException(
                        message = "Timed out waiting for the transaction status to update",
                        category = "timeout",
                        retryable = true,
                        explicitReason = "TIMEOUT",
                    ),
                )
                return
            }

            val interval = NylonPayClient.resolvePollInterval(startMs, baseIntervalMs)
            val jitterBound = interval.coerceAtMost(250L).toInt().coerceAtLeast(1)
            val delayMs = interval + random.nextInt(jitterBound).toLong()
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                return
            }

            if (closed.get()) return
            attempts++

            val pollResult = try {
                fetchStatus(reference)
            } catch (ex: NylonPayException) {
                if (ex.reason == "NOT_FOUND" || ex.category == "not_found") {
                    continue
                }
                resolveWithError(ex)
                return
            } catch (ex: Throwable) {
                resolveWithError(
                    NylonPayException(
                        message = ex.message ?: "Could not check transaction status",
                        category = "internal",
                        retryable = false,
                        explicitReason = "INTERNAL",
                        cause = ex,
                    ),
                )
                return
            }

            if (handleStatus(pollResult)) {
                return
            }
        }
    }

    private fun handleStatus(statusResp: TransactionStatus): Boolean {
        var referenceMismatch = false
        synchronized(lock) {
            if (resolved) return true
            if (statusResp.reference != reference) {
                referenceMismatch = true
            } else {
                currentStatus = normalizeStatus(statusResp.status)
            }
        }
        if (referenceMismatch) {
            resolveWithError(
                NylonPayException(
                    message = "Received a status update for a different transaction",
                    category = "internal",
                    retryable = false,
                    explicitReason = "INTERNAL",
                ),
            )
            return true
        }

        val next = currentStatus
        if (statusResp.delayed == true && onDelayed == "return" && !NylonPayClient.isTerminalStatus(next)) {
            returnPendingEarly(statusResp)
            return true
        }

        if (NylonPayClient.isTerminalStatus(next)) {
            handleTerminal(next)
            return true
        }

        val event = statusToEvent(next) ?: return false
        val isDuplicate = synchronized(lock) {
            val dup = (event == lastStatusEvent)
            if (!dup) lastStatusEvent = event
            dup
        }
        if (!isDuplicate) {
            emit(event, null, null)
        }
        return false
    }

    private fun handleTerminal(terminalStatus: String) {
        val fullTx = try {
            fetchTransaction(reference)
        } catch (ex: NylonPayException) {
            resolveWithError(ex)
            return
        } catch (ex: Throwable) {
            resolveWithError(
                NylonPayException(
                    message = ex.message ?: "Could not fetch transaction record",
                    category = "internal",
                    retryable = false,
                    explicitReason = "INTERNAL",
                    cause = ex,
                ),
            )
            return
        }

        val normalized = normalizeStatus(terminalStatus)
        val shouldEmit = synchronized(lock) {
            if (resolved) {
                false
            } else {
                finalTransaction = fullTx
                currentStatus = normalized
                true
            }
        }
        if (!shouldEmit) return

        val event = statusToEvent(normalized) ?: PaymentEvent.ERROR
        emit(event, fullTx, null)
        finish()
    }

    private fun returnPendingEarly(fallback: TransactionStatus) {
        val tx = try {
            fetchTransaction(reference)
        } catch (_: Throwable) {
            fallback
        }
        synchronized(lock) {
            if (resolved) return
            finalTransaction = tx
            earlyReturn = true
        }
        finish()
    }

    private fun resolveWithError(err: NylonPayException) {
        val shouldEmit = synchronized(lock) {
            if (resolved) {
                false
            } else {
                finalError = err
                true
            }
        }
        if (!shouldEmit) return
        emit(PaymentEvent.ERROR, null, err)
        finish()
    }

    private fun finish() {
        synchronized(lock) {
            if (resolved) return
            resolved = true
        }
        done.countDown()
    }

    private fun buildEventData(
        event: PaymentEvent,
        tx: TransactionStatus?,
        err: NylonPayException?,
    ): EventData = EventData(
        event = event,
        reference = reference,
        transaction = tx,
        error = err?.message,
        reason = err?.reason,
        category = err?.category,
        code = err?.code,
        retryable = err?.retryable,
        timestamp = Instant.now().toString(),
    )

    private fun emit(event: PaymentEvent, tx: TransactionStatus?, err: NylonPayException?) {
        val data = buildEventData(event, tx, err)
        val handlers = synchronized(lock) {
            if (fired.containsKey(event)) {
                return
            }
            fired[event] = data
            takeHandlersLocked(event)
        }
        handlers.forEach { invokeSafe(it, data) }
    }

    private fun takeHandlersLocked(event: PaymentEvent): List<PaymentEventHandler> {
        val subs = listeners[event] ?: return emptyList()
        val handlers = subs.map { it.handler }
        subs.removeAll { it.once }
        return handlers
    }

    private fun invokeSafe(handler: PaymentEventHandler, data: EventData) {
        runCatching { handler(data) }
    }

    companion object {
        private fun normalizeStatus(raw: String): String {
            return when (raw.lowercase()) {
                "completed" -> "successful"
                "under_review" -> "on_hold"
                else -> raw.lowercase()
            }
        }

        private fun statusToEvent(status: String): PaymentEvent? = when (status.lowercase()) {
            "pending", "processing", "on_hold", "under_review" -> PaymentEvent.PROCESSING
            "successful", "completed" -> PaymentEvent.SUCCESS
            "failed" -> PaymentEvent.FAILED
            "cancelled" -> PaymentEvent.CANCELLED
            else -> null
        }
    }
}
