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
    ): PaymentResponse {
        val amountInt = amount.toInt()
        if (currency == "UGX") {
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

        val normalizedPhone = normalizePhone(phoneNumber)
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
        pollDuration: Duration? = maxPollDuration,
    ): TransactionStatus {
        val amountInt = amount.toInt()
        if (currency == "UGX") {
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

        val normalizedPhone = normalizePhone(phoneNumber)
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
            PhoneVerification(valid = false, phoneNumber = normalized, message = ex.message)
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
    ): PayoutResponse {
        val amountInt = amount.toInt()
        if (currency == "UGX") {
            require(amountInt >= 5000) { "Payout amount must be at least 5000 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        require(phoneNumber.isNotBlank()) { "Phone number is required" }
        require(accountHolderName.isNotBlank()) { "Account holder name is required" }

        val normalizedPhone = normalizePhone(phoneNumber)
        require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $phoneNumber" }

        val finalReference = resolveReference(reference)
        val normTags = normalizeTags(tags)

        val destMap = linkedMapOf<String, Any>(
            "accountHolderName" to (destination?.accountHolderName ?: accountHolderName),
            "accountNumber" to (destination?.accountNumber ?: normalizedPhone),
        )
        if (destination?.bankName != null) {
            destMap["bankName"] = destination.bankName
        }
        if (destination?.phone != null) {
            destMap["phone"] = normalizePhone(destination.phone)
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
        pollDuration: Duration? = maxPollDuration,
    ): TransactionStatus {
        val amountInt = amount.toInt()
        if (currency == "UGX") {
            require(amountInt >= 5000) { "Payout amount must be at least 5000 UGX" }
        } else {
            require(amountInt > 0) { "amount must be a positive integer" }
        }
        require(phoneNumber.isNotBlank()) { "Phone number is required" }
        require(accountHolderName.isNotBlank()) { "Account holder name is required" }

        val normalizedPhone = normalizePhone(phoneNumber)
        require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $phoneNumber" }

        val finalReference = resolveReference(reference)
        val normTags = normalizeTags(tags)

        val destMap = linkedMapOf<String, Any>(
            "accountHolderName" to (destination?.accountHolderName ?: accountHolderName),
            "accountNumber" to (destination?.accountNumber ?: normalizedPhone),
        )
        if (destination?.bankName != null) {
            destMap["bankName"] = destination.bankName
        }
        if (destination?.phone != null) {
            destMap["phone"] = normalizePhone(destination.phone)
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
        val amountInt = amount.toInt()
        if (currency == "UGX") {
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
        if (!customerPhone.isNullOrBlank()) payload["customerPhone"] = normalizePhone(customerPhone)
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
    fun listTransactions(
        tags: List<String>? = null,
        status: String? = null,
        type: String? = null,
        limit: Int? = null,
        offset: Int? = null,
        createdAfter: String? = null,
        createdBefore: String? = null,
    ): ListTransactionsResponse {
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
    fun getTransactionsByTag(tag: String, limit: Int? = null, offset: Int? = null): ListTransactionsResponse {
        return listTransactions(tags = listOf(tag), limit = limit, offset = offset)
    }

    /**
     * Convenience method to verify incoming webhooks.
     *
     * @param rawBody Raw webhook body bytes
     * @param signature `x-nylon-signature` header value
     * @param maxTimestampAgeSeconds Timestamp freshness tolerance (default: 300s / 5min)
     */
    fun verifyWebhook(
        rawBody: ByteArray,
        signature: String?,
        maxTimestampAgeSeconds: Long = 300L,
    ): VerificationResult {
        return NylonPayWebhookVerifier(apiSecret, maxTimestampAgeSeconds).verify(rawBody, signature)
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
                val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                val statusCode = response.statusCode()

                // Reject oversized responses before parsing
                val contentLength = response.headers().firstValue("content-length").orElse(null)?.toLongOrNull()
                if (contentLength != null && contentLength > MAX_RESPONSE_BYTES) {
                    throw NylonPayException(
                        message = "Received an invalid response from the server: response size exceeded limit",
                        category = "internal",
                        retryable = false,
                    )
                }

                if (statusCode in RETRYABLE_STATUS_CODES && attempt < maxRetries) {
                    attempt++
                    Thread.sleep(calculateBackoff(attempt))
                    continue
                }

                val responseText = response.body()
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
                    val (msg, category) = parseErrorCategory(message, statusCode)
                    throw NylonPayException(
                        message = msg,
                        category = category,
                        retryable = statusCode in RETRYABLE_STATUS_CODES,
                    )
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
                throw NylonPayException(
                    message = "Could not reach Nylon Pay server: ${ex.message}",
                    category = "network",
                    retryable = true,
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

    private fun calculateBackoff(attempt: Int): Long {
        val base = (1L shl attempt) * 500L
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

        const val DEFAULT_BASE_URL = "https://api.nylonpay.nilesquad.com/api/services"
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
         * Normalize phone numbers (e.g. "+256 700 000000" -> "256700000000", "0700000000" -> "256700000000").
         */
        fun normalizePhone(phone: String): String {
            var normalized = phone.replace(Regex("\\s+"), "").removePrefix("+")
            if (normalized.startsWith("0") && normalized.length == 10) {
                normalized = "256" + normalized.substring(1)
            }
            return normalized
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

        private fun parseErrorCategory(message: String, statusCode: Int): Pair<String, String> {
            val errorTypeSuffix = Regex("^(.*?)\\s*--\\s*error-type:\\s*([a-z_]+)\\s*$", RegexOption.IGNORE_CASE)
            val match = errorTypeSuffix.find(message)
            if (match != null) {
                val cleanMessage = match.groupValues[1]
                val category = match.groupValues[2].lowercase()
                return cleanMessage to category
            }
            val defaultCategory = when (statusCode) {
                408 -> "timeout"
                429 -> "rate_limit"
                in 400..499 -> "validation"
                in 500..599 -> "internal"
                else -> "internal"
            }
            return message to defaultCategory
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

