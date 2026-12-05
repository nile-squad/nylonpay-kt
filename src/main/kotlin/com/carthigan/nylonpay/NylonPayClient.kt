package com.carthigan.nylonpay

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Nylon Pay SDK client for collecting mobile money/bank payments, querying transactions,
 * managing hosted invoices, and performing mobile money/bank payouts.
 *
 * @param apiKey Your Nylon Pay API key (`npk_...`)
 * @param apiSecret Your Nylon Pay API secret (`nps_...`)
 * @param baseUrl API endpoint (default: production)
 * @param timeout Request timeout duration (default: 90s, covers inline resolve windows)
 * @param maxRetries Maximum retry attempts for transient server/network errors (default: 3)
 * @param maxPollInterval Initial polling interval for resolve operations (default: 2s)
 * @param maxPollDuration Optional cap on total polling duration during resolve operations (default: null = wait until terminal)
 */
class NylonPayClient(
    val apiKey: String,
    private val apiSecret: String,
    val baseUrl: String = DEFAULT_BASE_URL,
    val timeout: Duration = Duration.ofSeconds(90),
    val maxRetries: Int = 3,
    val maxPollInterval: Duration = Duration.ofSeconds(2),
    val maxPollDuration: Duration? = null,
) {
    init {
        require(apiKey.isNotBlank()) { "apiKey is required" }
        require(apiKey.startsWith("npk_")) { "apiKey must start with \"npk_\"" }
        require(apiSecret.isNotBlank()) { "apiSecret is required" }
        require(apiSecret.startsWith("nps_")) { "apiSecret must start with \"nps_\"" }
    }

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .build()

    private val secureRandom = SecureRandom()
    private val fingerprint: String = generateFingerprint()

    /**
     * Initiate a payment collection (mobile money or bank).
     *
     * @param amount Amount in smallest currency unit (must be at least 500 UGX for UGX collections)
     * @param phoneNumber Customer phone number (e.g. "0700000000", "+256700000000", or "256700000000")
     * @param reference Your unique transaction reference (UUID). Auto-generated if null or blank.
     * @param customerName Customer display name (default: "Customer")
     * @param customerEmail Optional customer email for receipts
     * @param description Payment description (default: "Payment")
     * @param currency Currency code (default: "UGX", also supports "USD", "KES", etc.)
     * @param method Payment method: "mobileMoney" or "bank" (default: "mobileMoney")
     * @param bank Bank account details (required if method is "bank")
     * @param metadata Optional key-value metadata to attach to the transaction
     * @param tags Optional merchant-defined tags for categorizing the transaction (max 10)
     * @return [PaymentResponse] with status, reference ID, and API message
     */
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
        val (finalReference, operationPayload) = buildCollectPayload(
            amount, phoneNumber, reference, customerName, customerEmail,
            description, currency, method, bank, metadata, tags,
            testOutcome, prompt, sms,
        )

        val data = executeAction(ACTION_COLLECT_PAYMENT, operationPayload)
        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        val message = data["message"] as? String
        val duplicate = data["duplicate"] as? Boolean

        return PaymentResponse(
            status = status,
            reference = ref,
            message = message,
            duplicate = duplicate,
            data = data,
        )
    }

    /**
     * Initiate a payment collection and block until terminal state ("successful", "failed", "cancelled").
     * The server resolves inline when possible; otherwise the client continues polling adaptively.
     *
     * @return [TransactionStatus] with the final resolved transaction state
     */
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
        val (finalReference, operationPayload) = buildCollectPayload(
            amount, phoneNumber, reference, customerName, customerEmail,
            description, currency, method, bank, metadata, tags,
            testOutcome, prompt, sms,
        )

        val data = executeAction(ACTION_COLLECT_PAYMENT_AND_RESOLVE, operationPayload)
        val status = data["status"] as? String ?: "pending"

        if (isTerminalStatus(status)) {
            return mapToTransactionStatus(data, finalReference)
        }

        return pollUntilTerminal(finalReference, pollDuration)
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
     * @return [PhoneVerification] result
     */
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun verifyPhone(phoneNumber: String): PhoneVerification {
        require(phoneNumber.isNotBlank()) { "Phone number is required" }
        val normalized = normalizePhone(phoneNumber)

        val payload = linkedMapOf<String, Any>(
            "phoneNumber" to normalized,
            "_fingerprint" to fingerprint,
        )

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
     *
     * @param amount Amount in smallest currency unit (must be at least 5,000 UGX for UGX payouts)
     * @param phoneNumber Recipient mobile money number
     * @param accountHolderName Recipient account name
     * @param destination Optional specific destination details (e.g. bank transfer)
     * @param reference Your unique transaction reference (UUID). Auto-generated if null or blank.
     * @param description Payout description
     * @param currency Currency code (default: "UGX")
     * @param metadata Custom metadata map
     * @param tags Custom tags list (max 10)
     * @return [PayoutResponse]
     */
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
        val (finalReference, operationPayload) = buildPayoutPayload(
            amount, phoneNumber, accountHolderName, destination,
            reference, description, currency, metadata, tags,
            testOutcome, prompt,
        )

        val data = executeAction(ACTION_MAKE_PAYOUT, operationPayload)
        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        val message = data["message"] as? String
        val duplicate = data["duplicate"] as? Boolean

        return PayoutResponse(
            status = status,
            reference = ref,
            message = message,
            duplicate = duplicate,
            data = data,
        )
    }

    /**
     * Initiate a payout and block until terminal state ("successful", "failed", "cancelled").
     * Non-terminal review holds ("on_hold") continue polling until final resolution.
     */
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
        val (finalReference, operationPayload) = buildPayoutPayload(
            amount, phoneNumber, accountHolderName, destination,
            reference, description, currency, metadata, tags,
            testOutcome, prompt,
        )

        val data = executeAction(ACTION_MAKE_PAYOUT_AND_RESOLVE, operationPayload)
        val status = data["status"] as? String ?: "pending"

        if (isTerminalStatus(status)) {
            return mapToTransactionStatus(data, finalReference)
        }

        return pollUntilTerminal(finalReference, pollDuration)
    }

    /**
     * Create a hosted payment invoice link (allows card and mobile money payments).
     */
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
        val amountInt = requireWholeAmount(amount)
        if (currency == "UGX" || currency.isBlank()) {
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
        if (!customerPhone.isNullOrBlank()) payload["customerPhone"] = normalizePhone(customerPhone, currency)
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
        )
    }

    /**
     * List transactions with optional tag, status, and pagination filters.
     */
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
        @Suppress("UNCHECKED_CAST")
        val resTags = (data["tags"] as? List<*>)?.mapNotNull { it?.toString() } ?: (normTags ?: emptyList())

        val summaries = rawList.mapNotNull { item ->
            val map = item as? Map<String, Any?> ?: return@mapNotNull null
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
    @Throws(NylonPayException::class, IllegalArgumentException::class)
    fun getTransactionsByTag(tag: String, limit: Int? = null, offset: Int? = null): ListTransactionsResponse {
        return listTransactions(tags = listOf(tag), limit = limit, offset = offset)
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
    fun verifyWebhook(
        rawBody: ByteArray,
        signature: String?,
        webhookSecret: String,
        maxTimestampAgeSeconds: Long = 300L,
    ): VerificationResult {
        require(webhookSecret.isNotBlank()) { "webhookSecret is required" }
        return NylonPayWebhookVerifier(webhookSecret, maxTimestampAgeSeconds).verify(rawBody, signature)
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
        val amountInt = requireWholeAmount(amount)
        if (currency == "UGX" || currency.isBlank()) {
            require(amountInt >= 500) { "Collection amount must be at least 500 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        require(phoneNumber.isNotBlank()) { "Customer phone number is required" }
        require(customerName.isNotBlank()) { "Customer name is required" }
        require(description.isNotBlank()) { "Description is required" }
        if (method == "bank") {
            require(bank != null) { "bank details are required when method is \"bank\"" }
        }
        if (sms != null) {
            val trimmed = sms.message.trim()
            require(trimmed.length in 1..160) { "sms.message must be 1 to 160 characters" }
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
        if (sms != null) {
            operationPayload["sms"] = linkedMapOf("message" to sms.message.trim())
        }
        if (!testOutcome.isNullOrBlank()) {
            operationPayload["testOutcome"] = testOutcome
        }
        if (!prompt.isNullOrBlank()) {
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
        val amountInt = requireWholeAmount(amount)
        if (currency == "UGX" || currency.isBlank()) {
            require(amountInt >= 5000) { "Payout amount must be at least 5000 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        require(phoneNumber.isNotBlank()) { "Phone number is required" }
        require(accountHolderName.isNotBlank()) { "Account holder name is required" }

        val normalizedPhone = normalizePhone(phoneNumber, currency)
        require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $phoneNumber" }

        val finalReference = resolveReference(reference)
        val normTags = normalizeTags(tags)

        val destMap = linkedMapOf<String, Any>(
            "accountHolderName" to (destination?.accountHolderName ?: accountHolderName),
            "accountNumber" to (destination?.accountNumber ?: normalizedPhone),
            // The server requires destination.phone on every payout; the
            // recipient number is the default when no explicit phone is given.
            "phone" to normalizePhone(destination?.phone ?: phoneNumber, currency),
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
        if (!testOutcome.isNullOrBlank()) {
            operationPayload["testOutcome"] = testOutcome
        }
        if (!prompt.isNullOrBlank()) {
            operationPayload["prompt"] = prompt
        }

        return finalReference to operationPayload
    }

    private fun pollUntilTerminal(reference: String, maxDuration: Duration?): TransactionStatus {
        val startTime = System.currentTimeMillis()
        val maxDurationMs = maxDuration?.toMillis()
        val baseIntervalMs = maxPollInterval.toMillis()

        while (true) {
            if (maxDurationMs != null && (System.currentTimeMillis() - startTime) >= maxDurationMs) {
                throw NylonPayException(
                    message = "Timed out waiting for transaction status to update",
                    category = "timeout",
                    retryable = true,
                )
            }

            val status = getStatus(reference)
            if (isTerminalStatus(status.status)) {
                return try {
                    getTransaction(reference)
                } catch (_: Exception) {
                    status
                }
            }

            val interval = resolvePollInterval(startTime, baseIntervalMs)
            val jitter = secureRandom.nextInt(250).toLong()
            Thread.sleep(interval + jitter)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun executeAction(
        action: String,
        payload: Map<String, Any>,
    ): Map<String, Any?> {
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
            val request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("x-nylon-key", headers["x-nylon-key"]!!)
                .header("x-nylon-nonce", headers["x-nylon-nonce"]!!)
                .header("x-nylon-timestamp", headers["x-nylon-timestamp"]!!)
                .header("x-nylon-signature", headers["x-nylon-signature"]!!)
                .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                .build()

            try {
                val request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("x-nylon-key", headers["x-nylon-key"]!!)
                    .header("x-nylon-nonce", headers["x-nylon-nonce"]!!)
                    .header("x-nylon-timestamp", headers["x-nylon-timestamp"]!!)
                    .header("x-nylon-signature", headers["x-nylon-signature"]!!)
                    // error-code asks the backend to append
                    // ` -- error-code: <code>` to failures, and to leave it in
                    // place for this client to parse.
                    .header("x-nylon-features", "error-code")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyString, StandardCharsets.UTF_8))
                    .build()

                val response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
                val statusCode = response.statusCode()

                // The size cap is applied during the read, against a running
                // byte count: a Content-Length check cannot bound memory once
                // the body is already buffered, and is a no-op when the server
                // sends no length at all (chunked transfer).
                val responseText = response.body().use { stream ->
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val read = stream.read(chunk)
                        if (read < 0) break
                        total += read
                        if (total > MAX_RESPONSE_BYTES) {
                            throw NylonPayException(
                                message = "Received an invalid response from the server: response size exceeded limit",
                                category = "internal",
                                retryable = false,
                            )
                        }
                        buffer.write(chunk, 0, read)
                    }
                    buffer.toString("UTF-8")
                }

                if (statusCode in RETRYABLE_STATUS_CODES && attempt < maxRetries) {
                    attempt++
                    Thread.sleep(calculateBackoff(attempt))
                    continue
                }

                val root = try {
                    Json.parse(responseText)
                } catch (e: Exception) {
                    throw NylonPayException(
                        message = "Invalid JSON response from server (HTTP $statusCode): $responseText",
                        category = "internal",
                        retryable = false,
                        cause = e,
                    )
                }

                val ok = root["status"] as? Boolean ?: false
                if (!ok) {
                    val message = root["message"] as? String ?: "Nylon Pay request failed with status $statusCode"
                    val (msg, category, code) = parseErrorCategory(message, statusCode)
                    throw NylonPayException(
                        message = msg,
                        category = category,
                        retryable = statusCode in RETRYABLE_STATUS_CODES,
                    ).apply { this.code = code }
                }

                val rawData = root["data"] as? Map<String, Any?> ?: emptyMap()
                val responseSignature = rawData["_responseSignature"] as? String

                // Fail-closed verification: every authenticated response MUST have a valid response signature
                if (responseSignature.isNullOrBlank()) {
                    throw NylonPayException(
                        message = "Could not verify the server response: missing signature",
                        category = "internal",
                        retryable = false,
                    )
                }

                val strippedData = rawData.filterKeys { it != "_responseSignature" }
                if (!verifyResponseSignature(strippedData, responseSignature, apiSecret)) {
                    throw NylonPayException(
                        message = "Could not verify the server response signature",
                        category = "internal",
                        retryable = false,
                    )
                }

                // Response Nonce Binding: verify that response echoes our sent request nonce
                val echoedNonce = strippedData["_requestNonce"] as? String
                if (echoedNonce != headers["x-nylon-nonce"]) {
                    throw NylonPayException(
                        message = "Could not verify the server response: nonce mismatch",
                        category = "internal",
                        retryable = false,
                    )
                }

                return strippedData.filterKeys { it != "_requestNonce" }
            } catch (ex: NylonPayException) {
                throw ex
            } catch (ex: Exception) {
                if (attempt < maxRetries) {
                    attempt++
                    Thread.sleep(calculateBackoff(attempt))
                    continue
                }
                // A DNS or routing failure provably never left this machine,
                // so it is NETWORK; any other connection break may be either
                // side of the link, so it reads as the service being down.
                val text = ex.message ?: ""
                val offline = text.contains("no such host", true) ||
                    text.contains("temporary failure in name resolution", true) ||
                    ex is java.net.UnknownHostException
                throw NylonPayException(
                    message = if (offline) "host has no internet connection" else "Nylon Pay services seem to be down",
                    category = "network",
                    retryable = true,
                    explicitReason = if (offline) "NETWORK" else "SERVICES_DOWN",
                    cause = ex,
                )
            }
        }
    }

    private fun buildAuthHeaders(payload: Map<String, Any>): Map<String, String> {
        val nonce = generateNonce()
        val timestamp = System.currentTimeMillis().toString()
        val signature = createSignature(fingerprint, nonce, timestamp, payload, apiSecret)
        return mapOf(
            "x-nylon-key" to apiKey,
            "x-nylon-nonce" to nonce,
            "x-nylon-timestamp" to timestamp,
            "x-nylon-signature" to signature,
        )
    }

    internal fun calculateBackoff(attempt: Int): Long {
        val base = (1L shl attempt) * 1000L
        val jitter = secureRandom.nextInt(250).toLong()
        return base + jitter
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

        val RETRYABLE_STATUS_CODES = setOf(408, 429, 500, 502, 503, 504)
        val TERMINAL_STATUSES = setOf("successful", "failed", "cancelled", "completed")
        val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\$")

        /**
         * Generate HMAC-SHA256 signature for request signing.
         */
        fun createSignature(
            fingerprint: String,
            nonce: String,
            timestamp: String,
            payload: Any,
            secret: String,
        ): String {
            val canonical = Json.serialize(payload)
            val sigPayload = "$fingerprint.$nonce.$timestamp.$canonical"
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(sigPayload.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        /**
         * Generate webhook verification signature (HMAC-SHA256 over raw body bytes).
         */
        fun createWebhookSignature(rawBody: ByteArray, secret: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(rawBody).joinToString("") { "%02x".format(it) }
        }

        /**
         * Verify server response signature.
         */
        fun verifyResponseSignature(data: Any, signature: String, secret: String): Boolean {
            val canonical = Json.serialize(data)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            val expected = mac.doFinal(canonical.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return constantTimeEquals(expected, signature.trim())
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
         * and a bare 9-digit number (typed without its 0) takes it too — so a
         * Republic of Congo local keeps its 0 (061234567 with XAF becomes
         * 242061234567). International numbers pass through.
         */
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
            @Suppress("UNCHECKED_CAST")
            val metadata = (data["metadata"] as? Map<String, Any?>)?.mapNotNull { (k, v) ->
                if (v != null) k to v.toString() else null
            }?.toMap() ?: emptyMap()
            @Suppress("UNCHECKED_CAST")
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

        /**
         * Split the backend's machine-readable tail off a failure message.
         * The tail is ` -- error-type: <category>` optionally followed by
         * ` -- error-code: <code>` (sent when the client advertises the
         * error-code feature). The tail group must be optional: an anchored
         * category-only pattern matches nothing once a code follows, and every
         * error would degrade to internal, losing the real category.
         */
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
                return Triple(cleanMessage, category, code)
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

        private fun generateFingerprint(): String {
            val components = listOf(
                "type:${System.getProperty("os.name", "unknown")}",
                "platform:${System.getProperty("os.name", "unknown")} ${System.getProperty("os.version", "")}",
                "arch:${System.getProperty("os.arch", "unknown")}",
                "release:${System.getProperty("os.version", "unknown")}",
                "hostname:${runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("unknown")}",
                "java:${System.getProperty("java.version", "unknown")}",
                "implementation:Kotlin",
            ).joinToString("|")
            val digest = MessageDigest.getInstance("SHA-256").digest(components.toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }

    private fun generateNonce(byteLength: Int = 16): String {
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

