package com.nylonpay

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Nylon Pay SDK client for collecting mobile money/bank payments, querying transactions,
 * managing hosted invoices, and performing mobile money/bank payouts.
 *
 * Implements the Nylon Pay SDK Spec (v2.9.1).
 *
 * @param apiKey Your Nylon Pay API key (`npk_...`)
 * @param apiSecret Your Nylon Pay API secret (`nps_...`)
 * @param baseUrl API endpoint (default: [DEFAULT_BASE_URL])
 * @param timeout Request timeout duration (default: 90s, covers inline resolve windows)
 * @param maxRetries Maximum retry attempts for transient server/network errors (default: 3)
 * @param maxPollInterval Initial polling interval for resolve operations (default: 2s)
 * @param maxPollDuration Optional cap on total polling duration during resolve operations (default: null = wait until terminal)
 * @param maxPollAttempts Optional cap on poll attempts during resolve operations (default: null = wait until terminal)
 * @param onDelayed Behavior when a payment is flagged delayed: `"wait"` (default) or `"return"`
 * @param hooks Optional lifecycle hooks (`beforeCollect`, `afterCollect`, `beforePayout`, `afterPayout`)
 * @param onError Optional global error handler invoked once per final operation error
 */
class NylonPayClient @JvmOverloads constructor(
    val apiKey: String,
    private val apiSecret: String,
    val baseUrl: String = DEFAULT_BASE_URL,
    val timeout: Duration = Duration.ofSeconds(90),
    val maxRetries: Int = 3,
    val maxPollInterval: Duration = Duration.ofSeconds(2),
    val maxPollDuration: Duration? = null,
    val maxPollAttempts: Int? = null,
    val onDelayed: String = "wait",
    val hooks: SdkHooks? = null,
    val onError: SdkErrorHandler? = null,
) {
    init {
        require(apiKey.isNotBlank()) { "apiKey is required" }
        require(apiKey.startsWith("npk_")) { "apiKey must start with \"npk_\"" }
        require(apiSecret.isNotBlank()) { "apiSecret is required" }
        require(apiSecret.startsWith("nps_")) { "apiSecret must start with \"nps_\"" }
        require(onDelayed == "wait" || onDelayed == "return") { "onDelayed must be \"wait\" or \"return\"" }
    }

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .build()

    private val secureRandom = SecureRandom()
    private val fingerprint: String = generateFingerprint()

    /** Internal hooks for unit/security testing without live network calls. */
    internal var transportOverride: ((url: String, body: String, headers: Map<String, String>, timeout: Duration) -> RawHttpResponse)? = null
    internal var maxResponseBytes: Long = MAX_RESPONSE_BYTES
    internal var reachability: ReachabilityTracker = ReachabilityTracker(probe = { probeReachability() })

    override fun toString(): String = "NylonPayClient(apiKey=$apiKey, baseUrl=$baseUrl)"

    /**
     * Initiate a payment collection (mobile money or bank).
     *
     * @return [PaymentResponse] with status, reference ID, and API message
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun collectPayment(
        amount: Number,
        phoneNumber: String,
        reference: String? = null,
        customerName: String = "Customer",
        customerEmail: String? = null,
        description: String = "Payment",
        currency: String = "UGX",
        method: String = "mobileMoney",
        bank: BankDetails? = null,
        metadata: Map<String, String>? = null,
        tags: List<String>? = null,
        testOutcome: String? = null,
        prompt: String? = null,
        sms: CollectSms? = null,
    ): PaymentResponse {
        val (finalReference, rawPayload, wirePayload) = prepareCollectWithHooks(
            amount, phoneNumber, reference, customerName, customerEmail,
            description, currency, method, bank, metadata, tags,
            testOutcome, prompt, sms,
        )

        val data = try {
            executeAction(ACTION_COLLECT_PAYMENT, wirePayload)
        } catch (ex: NylonPayException) {
            runAfterHook(hooks?.afterCollect, HookResult(finalReference, error = ex), wirePayload, rawPayload)
            throw ex
        }

        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        val message = data["message"] as? String
        val duplicate = data["duplicate"] as? Boolean

        runAfterHook(hooks?.afterCollect, HookResult(ref, status = status), wirePayload, rawPayload)

        return PaymentResponse(
            status = status,
            reference = ref,
            message = message,
            duplicate = duplicate,
            data = data,
        )
    }

    /**
     * Initiate a payment collection and return an event-driven [PaymentInstance]
     * that polls in the background until terminal state (Spec PaymentInstance contract).
     *
     * Throws [IllegalArgumentException] synchronously on invalid input.
     * Server-side initiation errors are emitted as [PaymentEvent.ERROR] on the returned instance.
     */
    @JvmOverloads
    @Throws(IllegalArgumentException::class)
    fun collectPaymentAsync(
        amount: Number,
        phoneNumber: String,
        reference: String? = null,
        customerName: String = "Customer",
        customerEmail: String? = null,
        description: String = "Payment",
        currency: String = "UGX",
        method: String = "mobileMoney",
        bank: BankDetails? = null,
        metadata: Map<String, String>? = null,
        tags: List<String>? = null,
        testOutcome: String? = null,
        prompt: String? = null,
        sms: CollectSms? = null,
    ): PaymentInstance {
        val (finalReference, rawPayload, wirePayload) = prepareCollectWithHooks(
            amount, phoneNumber, reference, customerName, customerEmail,
            description, currency, method, bank, metadata, tags,
            testOutcome, prompt, sms,
        )

        return try {
            val data = executeAction(ACTION_COLLECT_PAYMENT, wirePayload)
            val status = data["status"] as? String ?: "pending"
            val ref = data["reference"] as? String ?: finalReference
            runAfterHook(hooks?.afterCollect, HookResult(ref, status = status), wirePayload, rawPayload)
            newPaymentInstance(ref, status, initialError = null)
        } catch (ex: NylonPayException) {
            runAfterHook(hooks?.afterCollect, HookResult(finalReference, error = ex), wirePayload, rawPayload)
            newPaymentInstance(finalReference, "pending", initialError = ex)
        }
    }

    /**
     * Initiate a payment collection and block until terminal state ("successful", "failed", "cancelled").
     * The server resolves inline when possible; otherwise the client continues polling adaptively.
     *
     * @return [TransactionStatus] with the final resolved transaction state
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun collectPaymentAndResolve(
        amount: Number,
        phoneNumber: String,
        reference: String? = null,
        customerName: String = "Customer",
        customerEmail: String? = null,
        description: String = "Payment",
        currency: String = "UGX",
        method: String = "mobileMoney",
        bank: BankDetails? = null,
        metadata: Map<String, String>? = null,
        tags: List<String>? = null,
        testOutcome: String? = null,
        prompt: String? = null,
        sms: CollectSms? = null,
        pollDuration: Duration? = maxPollDuration,
    ): TransactionStatus {
        val (finalReference, rawPayload, wirePayload) = prepareCollectWithHooks(
            amount, phoneNumber, reference, customerName, customerEmail,
            description, currency, method, bank, metadata, tags,
            testOutcome, prompt, sms,
        )

        val data = try {
            executeAction(ACTION_COLLECT_PAYMENT_AND_RESOLVE, wirePayload)
        } catch (ex: NylonPayException) {
            runAfterHook(hooks?.afterCollect, HookResult(finalReference, error = ex), wirePayload, rawPayload)
            throw ex
        }

        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        runAfterHook(hooks?.afterCollect, HookResult(ref, status = status), wirePayload, rawPayload)

        if (isTerminalStatus(status)) {
            return mapToTransactionStatus(data, ref)
        }

        return pollUntilTerminal(ref, pollDuration)
    }

    /**
     * Get the real-time status of a payment.
     *
     * @param reference Transaction reference UUID
     * @return [TransactionStatus] with current payment status
     */
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun getStatus(reference: String): TransactionStatus {
        require(reference.isNotBlank()) { "Transaction reference is required" }

        val payload = linkedMapOf<String, Any>(
            "reference" to reference,
            "_fingerprint" to fingerprint,
        )

        val data = executeAction(ACTION_GET_STATUS, payload)
        return mapToTransactionStatus(data, reference)
    }

    /**
     * Get full transaction details by reference or database ID.
     *
     * @param reference Transaction reference UUID (optional if id provided)
     * @param id Transaction ID (optional if reference provided)
     * @return [TransactionStatus] with complete details
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun getTransaction(reference: String? = null, id: String? = null): TransactionStatus {
        require(!reference.isNullOrBlank() || !id.isNullOrBlank()) { "Transaction reference or id is required" }

        val payload = linkedMapOf<String, Any>(
            "_fingerprint" to fingerprint,
        )
        if (!reference.isNullOrBlank()) {
            payload["reference"] = reference
        }
        if (!id.isNullOrBlank()) {
            payload["id"] = id
        }

        val data = executeAction(ACTION_GET_TRANSACTION, payload)
        return mapToTransactionStatus(data, reference ?: id ?: "")
    }

    /**
     * Verify if a phone number is registered on mobile money and retrieve account details.
     *
     * @param phoneNumber Phone number to verify
     * @param purpose Optional routing hint: `"collection"` or `"payout"`
     * @return [PhoneVerification] result
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun verifyPhone(phoneNumber: String, purpose: String? = null): PhoneVerification {
        require(phoneNumber.isNotBlank()) { "Phone number is required" }
        if (purpose != null) {
            require(purpose == "collection" || purpose == "payout") {
                "purpose must be \"collection\" or \"payout\""
            }
        }
        val normalized = normalizePhone(phoneNumber)
        require(isValidPhoneFormat(normalized)) { "Invalid phone number format: $phoneNumber" }

        val payload = linkedMapOf<String, Any>(
            "phoneNumber" to normalized,
            "_fingerprint" to fingerprint,
        )
        if (purpose != null) {
            payload["purpose"] = purpose
        }

        return try {
            val data = executeAction(ACTION_VERIFY_PHONE, payload)
            val valid = (data["valid"] as? Boolean) ?: (data["verified"] as? Boolean) ?: true
            val customerName = (data["customerName"] as? String) ?: (data["name"] as? String)
            val operator = data["operator"] as? String
            val msg = data["message"] as? String
            PhoneVerification(
                valid = valid,
                phoneNumber = normalized,
                customerName = customerName,
                operator = operator,
                message = msg,
            )
        } catch (ex: NylonPayException) {
            if (ex.category == "validation") {
                PhoneVerification(valid = false, phoneNumber = normalized, message = ex.message)
            } else {
                throw ex
            }
        }
    }

    /**
     * Initiate a payout (withdrawal / disbursement) to mobile money or bank account.
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun makePayout(
        amount: Number,
        phoneNumber: String,
        accountHolderName: String,
        destination: Destination? = null,
        reference: String? = null,
        description: String = "Payout",
        currency: String = "UGX",
        metadata: Map<String, String>? = null,
        tags: List<String>? = null,
        testOutcome: String? = null,
        prompt: String? = null,
    ): PayoutResponse {
        val (finalReference, rawPayload, wirePayload) = preparePayoutWithHooks(
            amount, phoneNumber, accountHolderName, destination,
            reference, description, currency, metadata, tags,
            testOutcome, prompt,
        )

        val data = try {
            executeAction(ACTION_MAKE_PAYOUT, wirePayload)
        } catch (ex: NylonPayException) {
            runAfterHook(hooks?.afterPayout, HookResult(finalReference, error = ex), wirePayload, rawPayload)
            throw ex
        }

        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        val message = data["message"] as? String
        val duplicate = data["duplicate"] as? Boolean

        runAfterHook(hooks?.afterPayout, HookResult(ref, status = status), wirePayload, rawPayload)

        return PayoutResponse(
            status = status,
            reference = ref,
            message = message,
            duplicate = duplicate,
            data = data,
        )
    }

    /**
     * Initiate a payout and return an event-driven [PaymentInstance]
     * that polls in the background until terminal state (Spec PaymentInstance contract).
     */
    @JvmOverloads
    @Throws(IllegalArgumentException::class)
    fun makePayoutAsync(
        amount: Number,
        phoneNumber: String,
        accountHolderName: String,
        destination: Destination? = null,
        reference: String? = null,
        description: String = "Payout",
        currency: String = "UGX",
        metadata: Map<String, String>? = null,
        tags: List<String>? = null,
        testOutcome: String? = null,
        prompt: String? = null,
    ): PaymentInstance {
        val (finalReference, rawPayload, wirePayload) = preparePayoutWithHooks(
            amount, phoneNumber, accountHolderName, destination,
            reference, description, currency, metadata, tags,
            testOutcome, prompt,
        )

        return try {
            val data = executeAction(ACTION_MAKE_PAYOUT, wirePayload)
            val status = data["status"] as? String ?: "pending"
            val ref = data["reference"] as? String ?: finalReference
            runAfterHook(hooks?.afterPayout, HookResult(ref, status = status), wirePayload, rawPayload)
            newPaymentInstance(ref, status, initialError = null)
        } catch (ex: NylonPayException) {
            runAfterHook(hooks?.afterPayout, HookResult(finalReference, error = ex), wirePayload, rawPayload)
            newPaymentInstance(finalReference, "pending", initialError = ex)
        }
    }

    /**
     * Initiate a payout and block until terminal state ("successful", "failed", "cancelled").
     * Non-terminal review holds ("on_hold") continue polling until final resolution.
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun makePayoutAndResolve(
        amount: Number,
        phoneNumber: String,
        accountHolderName: String,
        destination: Destination? = null,
        reference: String? = null,
        description: String = "Payout",
        currency: String = "UGX",
        metadata: Map<String, String>? = null,
        tags: List<String>? = null,
        testOutcome: String? = null,
        prompt: String? = null,
        pollDuration: Duration? = maxPollDuration,
    ): TransactionStatus {
        val (finalReference, rawPayload, wirePayload) = preparePayoutWithHooks(
            amount, phoneNumber, accountHolderName, destination,
            reference, description, currency, metadata, tags,
            testOutcome, prompt,
        )

        val data = try {
            executeAction(ACTION_MAKE_PAYOUT_AND_RESOLVE, wirePayload)
        } catch (ex: NylonPayException) {
            runAfterHook(hooks?.afterPayout, HookResult(finalReference, error = ex), wirePayload, rawPayload)
            throw ex
        }

        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        runAfterHook(hooks?.afterPayout, HookResult(ref, status = status), wirePayload, rawPayload)

        if (isTerminalStatus(status)) {
            return mapToTransactionStatus(data, ref)
        }

        return pollUntilTerminal(ref, pollDuration)
    }

    /**
     * Create a hosted payment invoice link. Requires Level 2 verification and live keys.
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun createInvoice(
        amount: Number,
        customerEmail: String,
        currency: String = "UGX",
        customerName: String? = null,
        customerPhone: String? = null,
        description: String? = null,
        dueDate: String? = null,
        items: List<InvoiceItem>? = null,
        merchantReference: String? = null,
        metadata: Map<String, String>? = null,
        tags: List<String>? = null,
    ): InvoiceResponse {
        validateCurrency(currency)
        val amountInt = requireWholeAmount(amount)
        if (currency.equals("UGX", ignoreCase = true) || currency.isBlank()) {
            require(amountInt >= 500) { "Collection amount must be at least 500 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        require(customerEmail.isNotBlank()) { "customerEmail is required" }

        if (items != null) {
            require(items.size <= 50) { "items must not exceed 50" }
            for (item in items) {
                require(item.quantity > 0) { "item quantity must be a positive integer" }
                require(item.unitPrice > 0) { "item unitPrice must be a positive integer" }
            }
        }

        val normTags = normalizeTags(tags)

        val payload = linkedMapOf<String, Any>(
            "amount" to amountInt,
            "currency" to currency,
            "customerEmail" to customerEmail,
            "_fingerprint" to fingerprint,
        )
        if (!customerName.isNullOrBlank()) payload["customerName"] = customerName
        if (!customerPhone.isNullOrBlank()) {
            val normalizedPhone = normalizePhone(customerPhone, currency)
            require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $customerPhone" }
            payload["customerPhone"] = normalizedPhone
        }
        if (!description.isNullOrBlank()) payload["description"] = description
        if (!dueDate.isNullOrBlank()) payload["dueDate"] = dueDate
        if (!merchantReference.isNullOrBlank()) payload["merchantReference"] = merchantReference
        if (!metadata.isNullOrEmpty()) payload["metadata"] = metadata
        if (!normTags.isNullOrEmpty()) payload["tags"] = normTags
        if (items != null) {
            payload["items"] = items.map { item ->
                linkedMapOf(
                    "name" to item.name,
                    "quantity" to item.quantity,
                    "unitPrice" to item.unitPrice,
                )
            }
        }

        val data = executeAction(ACTION_CREATE_INVOICE, payload)
        val id = data["id"] as? String ?: ""
        val invoiceNumber = data["invoiceNumber"] as? String ?: ""
        val paymentLink = data["paymentLink"] as? String ?: ""
        val url = data["url"] as? String
        val amountStr = data["amount"]?.toString() ?: amountInt.toString()
        val curr = data["currency"] as? String ?: currency
        val status = data["status"] as? String ?: "issued"

        return InvoiceResponse(
            id = id,
            invoiceNumber = invoiceNumber,
            paymentLink = paymentLink,
            amount = amountStr,
            currency = curr,
            status = status,
            rawData = data,
            url = url,
        )
    }

    /**
     * List transactions with optional tag, status, type, date, and pagination filters.
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun listTransactions(
        tags: List<String>? = null,
        status: String? = null,
        type: String? = null,
        limit: Int? = null,
        offset: Int? = null,
        createdAfter: String? = null,
        createdBefore: String? = null,
    ): ListTransactionsResponse {
        if (limit != null) require(limit in 1..100) { "limit must be between 1 and 100" }
        if (offset != null) require(offset >= 0) { "offset must be a non-negative integer" }
        val normTags = normalizeTags(tags)
        val payload = linkedMapOf<String, Any>(
            "_fingerprint" to fingerprint,
        )
        if (!normTags.isNullOrEmpty()) payload["tags"] = normTags
        if (!status.isNullOrBlank()) payload["status"] = status
        if (!type.isNullOrBlank()) payload["type"] = type
        if (limit != null) payload["limit"] = limit
        if (offset != null) payload["offset"] = offset
        if (!createdAfter.isNullOrBlank()) payload["createdAfter"] = createdAfter
        if (!createdBefore.isNullOrBlank()) payload["createdBefore"] = createdBefore

        val data = executeAction(ACTION_LIST_TRANSACTIONS, payload)
        val rawList = data["transactions"] as? List<*> ?: emptyList<Any>()
        val count = (data["count"] as? Number)?.toInt() ?: rawList.size
        val lim = (data["limit"] as? Number)?.toInt() ?: (limit ?: 20)
        val off = (data["offset"] as? Number)?.toInt() ?: (offset ?: 0)
        val resTags = (data["tags"] as? List<*>)?.mapNotNull { it?.toString() } ?: (normTags ?: emptyList())

        val summaries = rawList.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            TransactionSummary(
                id = map["id"]?.toString() ?: "",
                reference = map["reference"]?.toString() ?: "",
                amount = (map["amount"] as? Number)?.toLong(),
                currency = map["currency"]?.toString(),
                status = map["status"]?.toString() ?: "pending",
                type = map["type"]?.toString(),
                method = map["method"]?.toString(),
                mode = map["mode"]?.toString(),
                tags = (map["tags"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList(),
                createdAt = map["createdAt"]?.toString(),
                updatedAt = map["updatedAt"]?.toString(),
            )
        }

        return ListTransactionsResponse(
            transactions = summaries,
            count = count,
            limit = lim,
            offset = off,
            tags = resTags,
            rawData = data,
        )
    }

    /**
     * List transactions carrying a specific tag.
     */
    @JvmOverloads
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun getTransactionsByTag(
        tag: String,
        limit: Int? = null,
        offset: Int? = null,
        status: String? = null,
        type: String? = null,
        createdAfter: String? = null,
        createdBefore: String? = null,
    ): ListTransactionsResponse {
        require(tag.isNotBlank()) { "tag is required" }
        return listTransactions(
            tags = listOf(tag),
            status = status,
            type = type,
            limit = limit,
            offset = offset,
            createdAfter = createdAfter,
            createdBefore = createdBefore,
        )
    }

    /**
     * Convenience method to verify incoming webhooks.
     *
     * @param rawBody Raw webhook body bytes
     * @param signature `x-nylon-signature` header value
     * @param webhookSecret The merchant's WEBHOOK secret from the Nylon Pay
     *   dashboard. This is NOT the API secret: signing with the API secret
     *   makes every webhook fail verification.
     * @param maxTimestampAgeSeconds Timestamp freshness tolerance (default: 300s / 5min)
     */
    @JvmOverloads
    fun verifyWebhook(
        rawBody: ByteArray,
        signature: String?,
        webhookSecret: String,
        maxTimestampAgeSeconds: Long = 300L,
    ): VerificationResult {
        require(webhookSecret.isNotBlank()) { "webhookSecret is required" }
        return NylonPayWebhookVerifier(webhookSecret, maxTimestampAgeSeconds).verify(rawBody, signature)
    }

    private fun newPaymentInstance(
        reference: String,
        initialStatus: String,
        initialError: NylonPayException?,
    ): PaymentInstance = PaymentInstance(
        reference = reference,
        initialStatus = initialStatus,
        fetchStatus = { ref -> getStatus(ref) },
        fetchTransaction = { ref -> getTransaction(reference = ref) },
        pollInterval = maxPollInterval,
        maxPollDuration = maxPollDuration,
        maxPollAttempts = maxPollAttempts,
        onDelayed = onDelayed,
        initialError = initialError,
    )

    private fun prepareCollectWithHooks(
        amount: Number,
        phoneNumber: String,
        reference: String?,
        customerName: String,
        customerEmail: String?,
        description: String,
        currency: String,
        method: String,
        bank: BankDetails?,
        metadata: Map<String, String>?,
        tags: List<String>?,
        testOutcome: String?,
        prompt: String?,
        sms: CollectSms?,
    ): Triple<String, Map<String, Any>, Map<String, Any>> {
        val (ref, payload) = buildCollectPayload(
            amount, phoneNumber, reference, customerName, customerEmail,
            description, currency, method, bank, metadata, tags,
            testOutcome, prompt, sms,
        )
        val rawSnapshot = payload.toMap()
        val mutated = runBeforeHook(hooks?.beforeCollect, payload)
        if (mutated == null) {
            return Triple(ref, rawSnapshot, payload)
        }
        val merged = LinkedHashMap<String, Any>(mutated)
        if (!merged.containsKey("reference") || (merged["reference"] as? String).isNullOrBlank()) {
            merged["reference"] = ref
        }
        val revalidated = revalidateCollectPayload(merged)
        val finalRef = revalidated["reference"] as String
        return Triple(finalRef, rawSnapshot, revalidated)
    }

    private fun preparePayoutWithHooks(
        amount: Number,
        phoneNumber: String,
        accountHolderName: String,
        destination: Destination?,
        reference: String?,
        description: String,
        currency: String,
        metadata: Map<String, String>?,
        tags: List<String>?,
        testOutcome: String?,
        prompt: String?,
    ): Triple<String, Map<String, Any>, Map<String, Any>> {
        val (ref, payload) = buildPayoutPayload(
            amount, phoneNumber, accountHolderName, destination,
            reference, description, currency, metadata, tags,
            testOutcome, prompt,
        )
        val rawSnapshot = payload.toMap()
        val mutated = runBeforeHook(hooks?.beforePayout, payload)
        if (mutated == null) {
            return Triple(ref, rawSnapshot, payload)
        }
        val merged = LinkedHashMap<String, Any>(mutated)
        if (!merged.containsKey("reference") || (merged["reference"] as? String).isNullOrBlank()) {
            merged["reference"] = ref
        }
        val revalidated = revalidatePayoutPayload(merged)
        val finalRef = revalidated["reference"] as String
        return Triple(finalRef, rawSnapshot, revalidated)
    }

    private fun runBeforeHook(
        hook: SdkHook<(Map<String, Any>) -> Map<String, Any>?>?,
        payload: Map<String, Any>,
    ): Map<String, Any>? {
        if (hook == null || !hook.enabled) return null
        return try {
            hook.fn(LinkedHashMap(payload))
        } catch (ex: Throwable) {
            runCatching { hook.onError(ex) }
            null
        }
    }

    private fun runAfterHook(
        hook: SdkHook<(HookResult, AfterHookInput<Map<String, Any>>) -> Unit>?,
        result: HookResult,
        wirePayload: Map<String, Any>,
        rawPayload: Map<String, Any>,
    ) {
        if (hook == null || !hook.enabled) return
        val wireClean = wirePayload.filterKeys { it != "_fingerprint" }
        val rawClean = rawPayload.filterKeys { it != "_fingerprint" }
        try {
            hook.fn(result, AfterHookInput(wire = wireClean, raw = rawClean))
        } catch (ex: Throwable) {
            runCatching { hook.onError(ex) }
        }
    }

    private fun revalidateCollectPayload(payload: Map<String, Any>): Map<String, Any> {
        val currency = payload["currency"] as? String ?: "UGX"
        validateCurrency(currency)
        val amount = payload["amount"] as? Number ?: throw IllegalArgumentException("amount is required")
        val amountInt = requireWholeAmount(amount)
        if (currency.equals("UGX", ignoreCase = true) || currency.isBlank()) {
            require(amountInt >= 500) { "Collection amount must be at least 500 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        val ref = resolveReference(payload["reference"] as? String)
        validateTestOutcome(payload["testOutcome"] as? String)
        validateSandboxPrompt(payload["prompt"] as? String)
        val desc = payload["description"] as? String ?: ""
        require(desc.isNotBlank()) { "Description is required" }
        val method = payload["method"] as? String ?: "mobileMoney"
        if (method == "bank") {
            require(payload["bank"] != null) { "bank details are required when method is \"bank\"" }
        }
        val customer = (payload["customer"] as? Map<*, *>)
            ?: throw IllegalArgumentException("customer is required")
        val custName = customer["name"] as? String ?: ""
        val custPhone = customer["phoneNumber"] as? String ?: ""
        require(custName.isNotBlank()) { "Customer name is required" }
        require(custPhone.isNotBlank()) { "Customer phone number is required" }
        val normPhone = normalizePhone(custPhone, currency)
        require(isValidPhoneFormat(normPhone)) { "Invalid phone number format: $custPhone" }

        val result = LinkedHashMap<String, Any>(payload)
        result["amount"] = amountInt
        result["reference"] = ref
        result["_fingerprint"] = fingerprint
        val updatedCustomer = linkedMapOf<String, Any>(
            "name" to custName,
            "phoneNumber" to normPhone,
        )
        (customer["email"] as? String)?.takeIf { it.isNotBlank() }?.let { updatedCustomer["email"] = it }
        result["customer"] = updatedCustomer

        val smsObj = payload["sms"] as? Map<*, *>
        if (smsObj != null) {
            val smsMsg = (smsObj["message"] as? String)?.trim() ?: ""
            require(smsMsg.length in 1..SMS_MESSAGE_MAX_LENGTH) {
                "sms.message must be 1 to $SMS_MESSAGE_MAX_LENGTH characters"
            }
            result["sms"] = linkedMapOf("message" to smsMsg)
        }
        return result
    }

    private fun revalidatePayoutPayload(payload: Map<String, Any>): Map<String, Any> {
        val currency = payload["currency"] as? String ?: "UGX"
        validateCurrency(currency)
        val amount = payload["amount"] as? Number ?: throw IllegalArgumentException("amount is required")
        val amountInt = requireWholeAmount(amount)
        if (currency.equals("UGX", ignoreCase = true) || currency.isBlank()) {
            require(amountInt >= 5000) { "Payout amount must be at least 5000 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        val ref = resolveReference(payload["reference"] as? String)
        validateTestOutcome(payload["testOutcome"] as? String)
        validateSandboxPrompt(payload["prompt"] as? String)
        val desc = payload["description"] as? String ?: ""
        require(desc.isNotBlank()) { "Description is required" }

        val customer = (payload["customer"] as? Map<*, *>)
            ?: throw IllegalArgumentException("customer is required")
        val custName = customer["name"] as? String ?: ""
        val custPhone = customer["phoneNumber"] as? String ?: ""
        require(custName.isNotBlank()) { "Customer name is required" }
        require(custPhone.isNotBlank()) { "Customer phone number is required" }
        val normCustPhone = normalizePhone(custPhone, currency)
        require(isValidPhoneFormat(normCustPhone)) { "Invalid phone number format: $custPhone" }

        val dest = (payload["destination"] as? Map<*, *>)
            ?: throw IllegalArgumentException("destination is required")
        val holder = dest["accountHolderName"] as? String ?: ""
        val accNum = dest["accountNumber"] as? String ?: ""
        val destPhone = dest["phone"] as? String ?: ""
        require(holder.isNotBlank()) { "destination.accountHolderName is required" }
        require(accNum.isNotBlank()) { "destination.accountNumber is required" }
        require(destPhone.isNotBlank()) { "destination.phone is required" }
        val normDestPhone = normalizePhone(destPhone, currency)
        require(isValidPhoneFormat(normDestPhone)) { "Invalid phone number format: $destPhone" }

        val result = LinkedHashMap<String, Any>(payload)
        result["amount"] = amountInt
        result["reference"] = ref
        result["_fingerprint"] = fingerprint
        result["customer"] = linkedMapOf("name" to custName, "phoneNumber" to normCustPhone)
        val updatedDest = linkedMapOf<String, Any>(
            "accountHolderName" to holder,
            "accountNumber" to accNum,
            "phone" to normDestPhone,
        )
        (dest["bankName"] as? String)?.takeIf { it.isNotBlank() }?.let { updatedDest["bankName"] = it }
        result["destination"] = updatedDest
        return result
    }

    private fun buildCollectPayload(
        amount: Number,
        phoneNumber: String,
        reference: String?,
        customerName: String,
        customerEmail: String?,
        description: String,
        currency: String,
        method: String,
        bank: BankDetails?,
        metadata: Map<String, String>?,
        tags: List<String>?,
        testOutcome: String?,
        prompt: String?,
        sms: CollectSms?,
    ): Pair<String, Map<String, Any>> {
        validateCurrency(currency)
        val amountInt = requireWholeAmount(amount)
        if (currency.equals("UGX", ignoreCase = true) || currency.isBlank()) {
            require(amountInt >= 500) { "Collection amount must be at least 500 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        validateTestOutcome(testOutcome)
        validateSandboxPrompt(prompt)
        require(phoneNumber.isNotBlank()) { "Customer phone number is required" }
        require(customerName.isNotBlank()) { "Customer name is required" }
        require(description.isNotBlank()) { "Description is required" }
        if (method == "bank") {
            require(bank != null) { "bank details are required when method is \"bank\"" }
        }
        val trimmedSms = if (sms != null) {
            val trimmed = sms.message.trim()
            require(trimmed.length in 1..SMS_MESSAGE_MAX_LENGTH) {
                "sms.message must be 1 to $SMS_MESSAGE_MAX_LENGTH characters"
            }
            trimmed
        } else {
            null
        }

        val normalizedPhone = normalizePhone(phoneNumber, currency)
        require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $phoneNumber" }

        val finalReference = resolveReference(reference)
        val normTags = normalizeTags(tags)

        val customerMap = linkedMapOf<String, Any>(
            "name" to customerName,
            "phoneNumber" to normalizedPhone,
        )
        if (!customerEmail.isNullOrBlank()) {
            customerMap["email"] = customerEmail
        }

        val operationPayload = linkedMapOf<String, Any>(
            "amount" to amountInt,
            "currency" to currency,
            "customer" to customerMap,
            "description" to description,
            "method" to method,
            "reference" to finalReference,
            "_fingerprint" to fingerprint,
        )
        if (bank != null) {
            operationPayload["bank"] = linkedMapOf(
                "accountNumber" to bank.accountNumber,
                "bankName" to bank.bankName,
            )
        }
        if (!metadata.isNullOrEmpty()) {
            operationPayload["metadata"] = metadata
        }
        if (!normTags.isNullOrEmpty()) {
            operationPayload["tags"] = normTags
        }
        if (trimmedSms != null) {
            operationPayload["sms"] = linkedMapOf("message" to trimmedSms)
        }
        if (testOutcome != null) {
            operationPayload["testOutcome"] = testOutcome
        }
        if (prompt != null) {
            operationPayload["prompt"] = prompt
        }

        return finalReference to operationPayload
    }

    private fun buildPayoutPayload(
        amount: Number,
        phoneNumber: String,
        accountHolderName: String,
        destination: Destination?,
        reference: String?,
        description: String,
        currency: String,
        metadata: Map<String, String>?,
        tags: List<String>?,
        testOutcome: String?,
        prompt: String?,
    ): Pair<String, Map<String, Any>> {
        validateCurrency(currency)
        val amountInt = requireWholeAmount(amount)
        if (currency.equals("UGX", ignoreCase = true) || currency.isBlank()) {
            require(amountInt >= 5000) { "Payout amount must be at least 5000 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        validateTestOutcome(testOutcome)
        validateSandboxPrompt(prompt)
        require(phoneNumber.isNotBlank()) { "Phone number is required" }
        require(accountHolderName.isNotBlank()) { "Account holder name is required" }
        require(description.isNotBlank()) { "Description is required" }

        val normalizedPhone = normalizePhone(phoneNumber, currency)
        require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $phoneNumber" }

        val destPhoneRaw = destination?.phone ?: phoneNumber
        require(destPhoneRaw.isNotBlank()) { "destination.phone is required" }
        val normalizedDestPhone = normalizePhone(destPhoneRaw, currency)
        require(isValidPhoneFormat(normalizedDestPhone)) { "Invalid destination phone format: $destPhoneRaw" }

        val finalReference = resolveReference(reference)
        val normTags = normalizeTags(tags)

        val destMap = linkedMapOf<String, Any>(
            "accountHolderName" to (destination?.accountHolderName ?: accountHolderName),
            "accountNumber" to (destination?.accountNumber ?: normalizedPhone),
            "phone" to normalizedDestPhone,
        )
        if (destination?.bankName != null) {
            destMap["bankName"] = destination.bankName
        }

        val operationPayload = linkedMapOf<String, Any>(
            "amount" to amountInt,
            "currency" to currency,
            "customer" to linkedMapOf(
                "name" to accountHolderName,
                "phoneNumber" to normalizedPhone,
            ),
            "destination" to destMap,
            "description" to description,
            "method" to if (destination?.bankName != null) "bank" else "mobileMoney",
            "reference" to finalReference,
            "_fingerprint" to fingerprint,
        )
        if (!metadata.isNullOrEmpty()) {
            operationPayload["metadata"] = metadata
        }
        if (!normTags.isNullOrEmpty()) {
            operationPayload["tags"] = normTags
        }
        if (testOutcome != null) {
            operationPayload["testOutcome"] = testOutcome
        }
        if (prompt != null) {
            operationPayload["prompt"] = prompt
        }

        return finalReference to operationPayload
    }

    private fun pollUntilTerminal(reference: String, maxDuration: Duration?): TransactionStatus {
        val startTime = System.currentTimeMillis()
        val maxDurationMs = maxDuration?.toMillis()
        val baseIntervalMs = maxPollInterval.toMillis().coerceAtLeast(1L)
        var attempts = 0

        while (true) {
            if (maxPollAttempts != null && attempts >= maxPollAttempts) {
                fail(
                    NylonPayException(
                        message = "Timed out waiting for the transaction status to update",
                        category = "timeout",
                        retryable = true,
                        explicitReason = "TIMEOUT",
                    ),
                )
            }
            if (maxDurationMs != null && (System.currentTimeMillis() - startTime) >= maxDurationMs) {
                fail(
                    NylonPayException(
                        message = "Timed out waiting for the transaction status to update",
                        category = "timeout",
                        retryable = true,
                        explicitReason = "TIMEOUT",
                    ),
                )
            }

            attempts++
            val status = getStatus(reference)
            if (status.reference != reference) {
                fail(
                    NylonPayException(
                        message = "Received a status update for a different transaction",
                        category = "internal",
                        retryable = false,
                        explicitReason = "INTERNAL",
                    ),
                )
            }
            if (isTerminalStatus(status.status)) {
                return try {
                    getTransaction(reference = reference)
                } catch (_: Exception) {
                    status
                }
            }
            if (status.delayed == true && onDelayed == "return") {
                return try {
                    getTransaction(reference = reference)
                } catch (_: Exception) {
                    status
                }
            }

            val interval = resolvePollInterval(startTime, baseIntervalMs)
            val jitterBound = interval.coerceAtMost(250L).toInt().coerceAtLeast(1)
            val jitter = secureRandom.nextInt(jitterBound).toLong()
            Thread.sleep(interval + jitter)
        }
    }

    private fun probeReachability(): String? {
        val probeTimeout = Duration.ofMillis(ReachabilityTracker.DEFAULT_PROBE_TIMEOUT_MS)
        val probeHeaders = mapOf("Content-Type" to "application/json")
        return try {
            val statusCode = if (transportOverride != null) {
                transportOverride!!.invoke(baseUrl, "{}", probeHeaders, probeTimeout).statusCode
            } else {
                val request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl))
                    .timeout(probeTimeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .build()
                httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            }
            ReachabilityTracker.classifyHttpStatus(statusCode)
        } catch (ex: Throwable) {
            ReachabilityTracker.classifyUnreachable(ex)
        }
    }

    private fun reportError(ex: NylonPayException) {
        val handler = onError ?: return
        runCatching { handler.onError(ex) }
    }

    private fun fail(ex: NylonPayException): Nothing {
        reportError(ex)
        throw ex
    }

    private fun executeHttp(
        bodyString: String,
        headers: Map<String, String>,
    ): RawHttpResponse {
        val override = transportOverride
        if (override != null) {
            val resp = override(baseUrl, bodyString, headers, timeout)
            val contentLength = resp.headers.entries
                .firstOrNull { it.key.equals("content-length", ignoreCase = true) }
                ?.value?.toLongOrNull()
            if (contentLength != null && contentLength > maxResponseBytes) {
                throw ResponseOversizedException()
            }
            if (resp.body.toByteArray(StandardCharsets.UTF_8).size > maxResponseBytes) {
                throw ResponseOversizedException()
            }
            return resp
        }

        val reqBuilder = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl))
            .timeout(timeout)
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val request = reqBuilder
            .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
        val statusCode = response.statusCode()
        val declaredLen = response.headers().firstValueAsLong("content-length")
        if (declaredLen.isPresent && declaredLen.asLong > maxResponseBytes) {
            runCatching { response.body().close() }
            throw ResponseOversizedException()
        }

        // Enforce response size cap while streaming, bounding peak memory even
        // when the server sends chunked responses with no Content-Length.
        val responseText = response.body().use { stream ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = stream.read(chunk)
                if (read < 0) break
                total += read
                if (total > maxResponseBytes) {
                    throw ResponseOversizedException()
                }
                buffer.write(chunk, 0, read)
            }
            buffer.toString("UTF-8")
        }

        val flatHeaders = response.headers().map().mapValues { it.value.firstOrNull() ?: "" }
        return RawHttpResponse(statusCode = statusCode, body = responseText, headers = flatHeaders)
    }

    private class ResponseOversizedException : RuntimeException("oversized")

    @Suppress("UNCHECKED_CAST")
    private fun executeAction(
        action: String,
        payload: Map<String, Any>,
    ): Map<String, Any?> {
        val blocked = reachability.beforeSend()
        if (blocked != null) {
            fail(blocked)
        }

        val envelope = linkedMapOf<String, Any>(
            "intent" to "execute",
            "service" to SDK_SERVICE,
            "action" to action,
            "payload" to payload,
        )

        val bodyString = Json.serialize(envelope)
        var attempt = 0

        while (true) {
            val headers = buildAuthHeaders(payload)

            try {
                val rawResp = executeHttp(bodyString, headers)
                val statusCode = rawResp.statusCode
                val responseText = rawResp.body

                val gatewayReason = ReachabilityTracker.classifyHttpStatus(statusCode)
                if (gatewayReason == null) {
                    reachability.noteUp()
                }

                if (statusCode !in 200..299) {
                    if (statusCode in RETRYABLE_STATUS_CODES && attempt < maxRetries) {
                        val waitMs = calculateBackoff(attempt)
                        attempt++
                        Thread.sleep(waitMs)
                        continue
                    }

                    if (gatewayReason != null) {
                        reachability.noteDown(gatewayReason)
                        fail(ReachabilityTracker.unreachableException(gatewayReason))
                    }

                    val errorMessage = try {
                        val parsedErr = Json.parse(responseText)
                        (parsedErr["message"] as? String)?.takeIf { it.isNotBlank() } ?: "HTTP $statusCode"
                    } catch (_: Exception) {
                        "HTTP $statusCode"
                    }
                    val (msg, category, code) = parseErrorCategory(errorMessage, statusCode)
                    fail(
                        NylonPayException(
                            message = msg,
                            category = category,
                            retryable = statusCode in RETRYABLE_STATUS_CODES,
                        ).apply { this.code = code },
                    )
                }

                // HTTP 200: non-JSON or missing `status` is a single non-retryable INTERNAL error.
                val root = try {
                    Json.parse(responseText)
                } catch (e: Exception) {
                    fail(
                        NylonPayException(
                            message = "Received an invalid response from the server",
                            category = "internal",
                            retryable = false,
                            explicitReason = "INTERNAL",
                            cause = e,
                        ),
                    )
                }

                if (!root.containsKey("status")) {
                    fail(
                        NylonPayException(
                            message = "Received an invalid response from the server",
                            category = "internal",
                            retryable = false,
                            explicitReason = "INTERNAL",
                        ),
                    )
                }

                val ok = root["status"] as? Boolean ?: false
                if (!ok) {
                    val message = root["message"] as? String ?: "Request failed"
                    val (msg, category, code) = parseErrorCategory(message, statusCode)
                    fail(
                        NylonPayException(
                            message = msg,
                            category = category,
                            retryable = false,
                        ).apply { this.code = code },
                    )
                }

                val rawData = root["data"] as? Map<String, Any?> ?: emptyMap()
                val responseSignature = rawData["_responseSignature"] as? String

                // Fail-closed response verification (Spec D15 & D21, Invariants 19, 24, 30).
                if (responseSignature.isNullOrBlank()) {
                    fail(
                        NylonPayException(
                            message = "Could not verify the server response",
                            category = "internal",
                            retryable = false,
                            explicitReason = "INTERNAL",
                        ),
                    )
                }

                val strippedData = rawData.filterKeys { it != "_responseSignature" }
                if (!verifyResponseSignature(strippedData, responseSignature, apiSecret)) {
                    fail(
                        NylonPayException(
                            message = "Could not verify the server response",
                            category = "internal",
                            retryable = false,
                            explicitReason = "INTERNAL",
                        ),
                    )
                }

                val echoedNonce = strippedData["_requestNonce"] as? String
                if (echoedNonce != headers["x-nylon-nonce"]) {
                    fail(
                        NylonPayException(
                            message = "Could not verify the server response",
                            category = "internal",
                            retryable = false,
                            explicitReason = "INTERNAL",
                        ),
                    )
                }

                return strippedData.filterKeys { it != "_requestNonce" }
            } catch (_: ResponseOversizedException) {
                fail(
                    NylonPayException(
                        message = "Received an invalid response from the server",
                        category = "internal",
                        retryable = false,
                        explicitReason = "INTERNAL",
                    ),
                )
            } catch (ex: NylonPayException) {
                throw ex
            } catch (ex: Exception) {
                if (attempt < maxRetries) {
                    val waitMs = calculateBackoff(attempt)
                    attempt++
                    Thread.sleep(waitMs)
                    continue
                }

                if (ex is HttpTimeoutException) {
                    reachability.noteDown(NylonPayException.UNREACHABLE_NYLON_DOWN)
                    fail(
                        NylonPayException(
                            message = "The request timed out",
                            category = "timeout",
                            retryable = true,
                            explicitReason = "TIMEOUT",
                            cause = ex,
                        ),
                    )
                }

                val downReason = ReachabilityTracker.classifyUnreachable(ex)
                reachability.noteDown(downReason)
                fail(ReachabilityTracker.unreachableException(downReason, cause = ex))
            }
        }
    }

    private fun buildAuthHeaders(payload: Map<String, Any>): Map<String, String> {
        val nonce = generateNonce()
        val timestamp = System.currentTimeMillis().toString()
        val signature = createSignature(fingerprint, nonce, timestamp, payload, apiSecret)
        return linkedMapOf(
            "Content-Type" to "application/json",
            "x-nylon-key" to apiKey,
            "x-nylon-nonce" to nonce,
            "x-nylon-timestamp" to timestamp,
            "x-nylon-signature" to signature,
            "x-nylon-features" to "error-code",
        )
    }

    internal fun calculateBackoff(attempt: Int): Long {
        val base = (1L shl attempt) * 1000L
        val jitter = secureRandom.nextInt(500).toLong()
        return base + jitter
    }

    private fun generateNonce(byteLength: Int = 16): String {
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val SDK_SERVICE = "sdk"
        const val ACTION_COLLECT_PAYMENT = "sdk-collect-payment"
        const val ACTION_COLLECT_PAYMENT_AND_RESOLVE = "sdk-collect-payment-and-resolve"
        const val ACTION_MAKE_PAYOUT = "sdk-make-payout"
        const val ACTION_MAKE_PAYOUT_AND_RESOLVE = "sdk-make-payout-and-resolve"
        const val ACTION_GET_STATUS = "sdk-get-status"
        const val ACTION_GET_TRANSACTION = "sdk-get-transaction"
        const val ACTION_VERIFY_PHONE = "sdk-verify-phone"
        const val ACTION_CREATE_INVOICE = "sdk-create-invoice"
        const val ACTION_LIST_TRANSACTIONS = "sdk-list-transactions"

        const val DEFAULT_BASE_URL = "https://api.nylonpay.com/api/services"

        /** The original address, still served for old releases. */
        const val LEGACY_BASE_URL = "https://api.nylonpay.nilesquad.com/api/services"
        const val MAX_RESPONSE_BYTES = 10 * 1024 * 1024L // 10 MB
        const val SMS_MESSAGE_MAX_LENGTH = 160

        val RETRYABLE_STATUS_CODES = setOf(408, 429, 500, 502, 503, 504)
        val TERMINAL_STATUSES = setOf("successful", "failed", "cancelled", "completed")
        val SUPPORTED_CURRENCIES = setOf("USD", "EUR", "GBP", "KES", "UGX", "TZS", "RWF", "CDF", "XAF")
        val FAILURE_CODES = setOf(
            "provider_rejection",
            "customer_timeout",
            "insufficient_balance",
            "invalid_number",
            "internal_error",
            "limit_exceeded",
            "cancelled",
            "pin_invalid",
            "prompt_expired",
        )
        val SANDBOX_TEST_OUTCOMES = setOf("success", "fail") + FAILURE_CODES
        val SANDBOX_PROMPTS = setOf("pin")

        val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\$")
        internal val CANONICAL_HEX_64 = Regex("^[0-9a-f]{64}\$")
        internal val CANONICAL_HEX_128 = Regex("^[0-9a-f]{128}\$")

        private val instances = ConcurrentHashMap<String, NylonPayClient>()

        private fun cacheKey(apiKey: String, apiSecret: String, baseUrl: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(apiSecret.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(16)
            return "$apiKey:$baseUrl:$digest"
        }

        /**
         * Thread-safe singleton factory (Spec Invariant 27, S13).
         * Reuses one client per `(apiKey, sha256(apiSecret), baseUrl)` unless `force = true`.
         */
        @JvmStatic
        @JvmOverloads
        fun create(
            apiKey: String,
            apiSecret: String,
            baseUrl: String = DEFAULT_BASE_URL,
            timeout: Duration = Duration.ofSeconds(90),
            maxRetries: Int = 3,
            maxPollInterval: Duration = Duration.ofSeconds(2),
            maxPollDuration: Duration? = null,
            maxPollAttempts: Int? = null,
            onDelayed: String = "wait",
            hooks: SdkHooks? = null,
            onError: SdkErrorHandler? = null,
            force: Boolean = false,
        ): NylonPayClient {
            // Validate eagerly even on cache hit.
            require(apiKey.isNotBlank()) { "apiKey is required" }
            require(apiKey.startsWith("npk_")) { "apiKey must start with \"npk_\"" }
            require(apiSecret.isNotBlank()) { "apiSecret is required" }
            require(apiSecret.startsWith("nps_")) { "apiSecret must start with \"nps_\"" }

            val key = cacheKey(apiKey, apiSecret, baseUrl)
            if (force) {
                val fresh = NylonPayClient(
                    apiKey = apiKey,
                    apiSecret = apiSecret,
                    baseUrl = baseUrl,
                    timeout = timeout,
                    maxRetries = maxRetries,
                    maxPollInterval = maxPollInterval,
                    maxPollDuration = maxPollDuration,
                    maxPollAttempts = maxPollAttempts,
                    onDelayed = onDelayed,
                    hooks = hooks,
                    onError = onError,
                )
                instances[key] = fresh
                return fresh
            }
            return instances.computeIfAbsent(key) {
                NylonPayClient(
                    apiKey = apiKey,
                    apiSecret = apiSecret,
                    baseUrl = baseUrl,
                    timeout = timeout,
                    maxRetries = maxRetries,
                    maxPollInterval = maxPollInterval,
                    maxPollDuration = maxPollDuration,
                    maxPollAttempts = maxPollAttempts,
                    onDelayed = onDelayed,
                    hooks = hooks,
                    onError = onError,
                )
            }
        }

        internal fun clearCache() {
            instances.clear()
        }

        @JvmStatic
        fun validateCurrency(currency: String) {
            if (currency.isNotBlank()) {
                require(currency.uppercase() in SUPPORTED_CURRENCIES) {
                    "Unsupported currency: $currency"
                }
            }
        }

        @JvmStatic
        fun validateTestOutcome(testOutcome: String?) {
            if (testOutcome != null) {
                require(testOutcome in SANDBOX_TEST_OUTCOMES) {
                    "testOutcome must be \"success\", \"fail\", or a Nylon failure code"
                }
            }
        }

        @JvmStatic
        fun validateSandboxPrompt(prompt: String?) {
            if (prompt != null) {
                require(prompt in SANDBOX_PROMPTS) {
                    "prompt must be \"pin\""
                }
            }
        }

        /**
         * Generate HMAC-SHA256 signature for request signing.
         */
        @JvmStatic
        fun createSignature(
            fingerprint: String,
            nonce: String,
            timestamp: String,
            payload: Any,
            secret: String,
        ): String {
            return createSignatureWithAlgorithm(fingerprint, nonce, timestamp, payload, secret, "HmacSHA256")
        }

        /**
         * Generate post-quantum-aligned HMAC-SHA-512 (v2, 128 lowercase hex) signature for request signing.
         */
        @JvmStatic
        fun createSignatureV2(
            fingerprint: String,
            nonce: String,
            timestamp: String,
            payload: Any,
            secret: String,
        ): String {
            return createSignatureWithAlgorithm(fingerprint, nonce, timestamp, payload, secret, "HmacSHA512")
        }

        private fun createSignatureWithAlgorithm(
            fingerprint: String,
            nonce: String,
            timestamp: String,
            payload: Any,
            secret: String,
            algorithm: String,
        ): String {
            val canonical = Json.serialize(payload)
            val sigPayload = "$fingerprint.$nonce.$timestamp.$canonical"
            val mac = Mac.getInstance(algorithm)
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), algorithm))
            return mac.doFinal(sigPayload.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        /**
         * Generate webhook verification signature (HMAC-SHA256 over raw body bytes).
         */
        @JvmStatic
        fun createWebhookSignature(rawBody: ByteArray, secret: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(rawBody).joinToString("") { "%02x".format(it) }
        }

        /**
         * Generate v2 webhook verification signature (HMAC-SHA-512 over raw body bytes).
         */
        @JvmStatic
        fun createWebhookSignatureV2(rawBody: ByteArray, secret: String): String {
            val mac = Mac.getInstance("HmacSHA512")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA512"))
            return mac.doFinal(rawBody).joinToString("") { "%02x".format(it) }
        }

        /**
         * Verify server response signature. Supports both 128-char lowercase hex
         * HMAC-SHA-512 (v2) and 64-char lowercase hex HMAC-SHA-256 (v1) with
         * constant-time comparison (Spec Invariant 28, S16).
         */
        @JvmStatic
        fun verifyResponseSignature(data: Any, signature: String, secret: String): Boolean {
            val algorithm = when {
                CANONICAL_HEX_128.matches(signature) -> "HmacSHA512"
                CANONICAL_HEX_64.matches(signature) -> "HmacSHA256"
                else -> return false
            }
            val canonical = Json.serialize(data)
            val mac = Mac.getInstance(algorithm)
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), algorithm))
            val expected = mac.doFinal(canonical.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return constantTimeEquals(expected, signature)
        }

        /**
         * Dial code per payment currency. Every supported market uses 9-digit
         * national numbers; an unknown or blank currency means Uganda.
         */
        val DIAL_BY_CURRENCY = mapOf(
            "CDF" to "243",
            "KES" to "254",
            "RWF" to "250",
            "TZS" to "255",
            "UGX" to "256",
            "XAF" to "242",
            "ZMW" to "260",
        )

        /**
         * Normalize a phone number to international digits without a leading
         * "+". Strips whitespace and a leading "+", then expands local
         * numbers: leading "0" with 10 digits takes the currency's dial code,
         * and a bare 9-digit number takes it too (Republic of Congo locals keep
         * their leading 0: `061234567` with XAF becomes `242061234567`).
         */
        @JvmStatic
        @JvmOverloads
        fun normalizePhone(phone: String, currency: String = "UGX"): String {
            var normalized = phone.replace(Regex("\\s+"), "").removePrefix("+")
            val dial = DIAL_BY_CURRENCY[currency.uppercase()] ?: "256"
            if (normalized.startsWith("0") && normalized.length == 10) {
                normalized = dial + normalized.substring(1)
            } else if (normalized.length == 9 && normalized.all { it.isDigit() }) {
                normalized = dial + normalized
            }
            return normalized
        }

        /**
         * Reject a non-integer amount instead of truncating it: 500.75 must
         * fail validation, not silently become 500. Returns the whole amount
         * as a Long.
         */
        fun requireWholeAmount(amount: Number): Long {
            val value = amount.toDouble()
            require(!value.isNaN() && !value.isInfinite()) { "amount must be a number" }
            val whole = value.toLong()
            require(whole.toDouble() == value) { "amount must be a whole number" }
            return whole
        }

        fun isValidPhoneFormat(phone: String): Boolean {
            return Regex("^\\d{9,15}\$").matches(phone)
        }

        fun resolveReference(reference: String?): String {
            if (reference.isNullOrBlank()) {
                return UUID.randomUUID().toString()
            }
            require(UUID_REGEX.matches(reference)) { "reference must be a valid UUID" }
            return reference
        }

        fun normalizeTags(tags: List<String>?): List<String>? {
            if (tags == null) return null
            require(tags.size <= 10) { "tags must not exceed 10" }
            return tags.map { tag ->
                val trimmed = tag.trim().lowercase()
                require(trimmed.isNotEmpty() && trimmed.length <= 50) { "each tag must be between 1 and 50 characters" }
                trimmed
            }
        }

        fun isTerminalStatus(status: String): Boolean {
            return status.lowercase() in TERMINAL_STATUSES
        }

        fun resolvePollInterval(pollStartTimeMs: Long, baseIntervalMs: Long): Long {
            val elapsed = System.currentTimeMillis() - pollStartTimeMs
            val twoMinutes = 2 * 60 * 1000L
            if (elapsed < twoMinutes) {
                return baseIntervalMs
            }
            val periods = ((elapsed - twoMinutes) / twoMinutes) + 1
            val factor = 1L shl periods.coerceAtMost(30).toInt()
            return (baseIntervalMs * factor).coerceAtMost(15_000L)
        }

        fun mapToTransactionStatus(data: Map<String, Any?>, fallbackReference: String = ""): TransactionStatus {
            val reference = data["reference"] as? String ?: fallbackReference
            val status = data["status"] as? String ?: "pending"
            val id = data["id"] as? String
            val amount = (data["amount"] as? Number)?.toLong()
            val currency = data["currency"] as? String ?: "UGX"
            val type = data["type"] as? String
            val method = data["method"] as? String
            val description = data["description"] as? String
            val phone = data["phone"] as? String
            val email = data["email"] as? String
            val failureReason = data["failureReason"] as? String
            val failureCategory = data["failureCategory"] as? String
            val failureCode = data["failureCode"] as? String
            val statusText = data["statusText"] as? String
            val operatorTid = data["operatorTid"] as? String
            val duplicate = data["duplicate"] as? Boolean
            val delayed = data["delayed"] as? Boolean
            val createdAt = data["createdAt"] as? String
            val updatedAt = data["updatedAt"] as? String
            val metadata = (data["metadata"] as? Map<*, *>)?.mapNotNull { (k, v) ->
                if (k != null && v != null) k.toString() to v.toString() else null
            }?.toMap() ?: emptyMap()
            val tags = (data["tags"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()

            return TransactionStatus(
                reference = reference,
                status = status,
                id = id,
                amount = amount,
                currency = currency,
                type = type,
                method = method,
                description = description,
                phone = phone,
                email = email,
                failureReason = failureReason,
                failureCategory = failureCategory,
                failureCode = failureCode,
                statusText = statusText,
                operatorTid = operatorTid,
                duplicate = duplicate,
                delayed = delayed,
                createdAt = createdAt,
                updatedAt = updatedAt,
                metadata = metadata,
                tags = tags,
                rawData = data,
            )
        }

        internal fun parseErrorCategory(message: String, statusCode: Int): Triple<String, String, String?> {
            val errorTypeSuffix = Regex(
                "^(.*?)\\s*--\\s*error-type:\\s*([a-z_]+)(?:\\s*--\\s*error-code:\\s*([a-z0-9_]+))?\\s*$",
                RegexOption.IGNORE_CASE,
            )
            val match = errorTypeSuffix.find(message)
            if (match != null) {
                val cleanMessage = match.groupValues[1]
                val category = match.groupValues[2].lowercase()
                val code = match.groupValues[3].ifBlank { null }
                if (category in NylonPayException.CATEGORY_TO_REASON) {
                    return Triple(cleanMessage, category, code)
                }
            }
            val defaultCategory = when (statusCode) {
                408 -> "timeout"
                429 -> "rate_limit"
                in 400..499 -> "validation"
                in 500..599 -> "internal"
                else -> "internal"
            }
            return Triple(message, defaultCategory, null)
        }

        fun constantTimeEquals(a: String, b: String): Boolean {
            if (a.length != b.length) return false
            var result = 0
            for (i in a.indices) {
                result = result or (a[i].code xor b[i].code)
            }
            return result == 0
        }

        /**
         * Stable 64-char lowercase hex fingerprint matching Spec D4
         * (`type|platform|arch|release|hostname`, no language/runtime version).
         */
        internal fun generateFingerprint(): String {
            val osName = System.getProperty("os.name", "unknown")
            val components = listOf(
                "type:$osName",
                "platform:${osName.lowercase()}",
                "arch:${System.getProperty("os.arch", "unknown")}",
                "release:${System.getProperty("os.version", "unknown")}",
                "hostname:${runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("unknown")}",
            ).joinToString("|")
            val digest = MessageDigest.getInstance("SHA-256").digest(components.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
