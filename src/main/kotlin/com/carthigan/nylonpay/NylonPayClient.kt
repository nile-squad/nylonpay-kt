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
 * Nylon Pay SDK client for collecting mobile money payments, querying transactions,
 * and performing mobile money payouts in Uganda (UGX).
 *
 * @param apiKey Your Nylon Pay API key (`npk_...`)
 * @param apiSecret Your Nylon Pay API secret (`nps_...`)
 * @param baseUrl API endpoint (default: production)
 * @param timeout Request timeout duration (default: 30s)
 * @param maxRetries Maximum retry attempts for transient server/network errors (default: 3)
 */
class NylonPayClient(
    private val apiKey: String,
    private val apiSecret: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeout: Duration = Duration.ofSeconds(30),
    private val maxRetries: Int = 3,
) {
    init {
        require(apiKey.isNotBlank()) { "apiKey is required" }
        require(apiSecret.isNotBlank()) { "apiSecret is required" }
    }

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(timeout)
        .build()

    private val secureRandom = SecureRandom()
    private val fingerprint: String = generateFingerprint()

    /**
     * Initiate a mobile money collection.
     *
     * @param amount Amount in UGX (must be at least 500 UGX)
     * @param phoneNumber Customer phone number (e.g. "0700000000", "+256700000000", or "256700000000")
     * @param reference Your unique transaction reference (UUID). Auto-generated if null or blank.
     * @param customerName Customer display name (default: "Customer")
     * @param description Payment description (default: "Payment")
     * @return [PaymentResponse] with status, reference ID, and API message
     * @throws NylonPayException if validation fails, the API rejects the collection, or network fails
     */
    fun collectPayment(
        amount: Number,
        phoneNumber: String,
        reference: String? = null,
        customerName: String = "Customer",
        description: String = "Payment",
    ): PaymentResponse {
        val amountInt = amount.toInt()
        require(amountInt >= 500) { "Collection amount must be at least 500 UGX" }
        require(phoneNumber.isNotBlank()) { "Customer phone number is required" }
        require(customerName.isNotBlank()) { "Customer name is required" }
        require(description.isNotBlank()) { "Description is required" }

        val normalizedPhone = normalizePhone(phoneNumber)
        require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $phoneNumber" }

        val finalReference = if (reference.isNullOrBlank()) UUID.randomUUID().toString() else reference

        val operationPayload = linkedMapOf<String, Any>(
            "amount" to amountInt,
            "currency" to "UGX",
            "customer" to linkedMapOf(
                "name" to customerName,
                "phoneNumber" to normalizedPhone,
            ),
            "description" to description,
            "method" to "mobileMoney",
            "reference" to finalReference,
            "_fingerprint" to fingerprint,
        )

        val data = executeAction(ACTION_COLLECT_PAYMENT, operationPayload)
        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        val message = data["message"] as? String

        return PaymentResponse(
            status = status,
            reference = ref,
            message = message,
            data = data,
        )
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
        val status = data["status"] as? String ?: "pending"
        val amount = (data["amount"] as? Number)?.toLong()
        val currency = data["currency"] as? String ?: "UGX"
        val failureReason = data["failureReason"] as? String

        return TransactionStatus(
            reference = reference,
            status = status,
            amount = amount,
            currency = currency,
            failureReason = failureReason,
            rawData = data,
        )
    }

    /**
     * Get full transaction details.
     *
     * @param reference Transaction reference UUID
     * @return [TransactionStatus] with complete details
     */
    fun getTransaction(reference: String): TransactionStatus {
        require(reference.isNotBlank()) { "Transaction reference is required" }

        val payload = linkedMapOf<String, Any>(
            "reference" to reference,
            "_fingerprint" to fingerprint,
        )

        val data = executeAction(ACTION_GET_TRANSACTION, payload)
        val status = data["status"] as? String ?: "pending"
        val amount = (data["amount"] as? Number)?.toLong()
        val currency = data["currency"] as? String ?: "UGX"
        val failureReason = data["failureReason"] as? String

        return TransactionStatus(
            reference = reference,
            status = status,
            amount = amount,
            currency = currency,
            failureReason = failureReason,
            rawData = data,
        )
    }

    /**
     * Verify if a phone number is registered on mobile money.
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
            val valid = data["valid"] as? Boolean ?: true
            val operator = data["operator"] as? String
            val msg = data["message"] as? String
            PhoneVerification(valid = valid, phoneNumber = normalized, operator = operator, message = msg)
        } catch (ex: NylonPayException) {
            PhoneVerification(valid = false, phoneNumber = normalized, message = ex.message)
        }
    }

    /**
     * Initiate a mobile money payout (withdrawal / disbursement).
     *
     * @param amount Amount in UGX (must be at least 5,000 UGX)
     * @param phoneNumber Recipient mobile money number
     * @param accountHolderName Recipient account name
     * @param reference Your unique transaction reference (UUID). Auto-generated if null or blank.
     * @param description Payout description
     * @return [PayoutResponse]
     */
    fun makePayout(
        amount: Number,
        phoneNumber: String,
        accountHolderName: String,
        reference: String? = null,
        description: String = "Payout",
    ): PayoutResponse {
        val amountInt = amount.toInt()
        require(amountInt >= 5000) { "Payout amount must be at least 5000 UGX" }
        require(phoneNumber.isNotBlank()) { "Phone number is required" }
        require(accountHolderName.isNotBlank()) { "Account holder name is required" }

        val normalizedPhone = normalizePhone(phoneNumber)
        require(isValidPhoneFormat(normalizedPhone)) { "Invalid phone number format: $phoneNumber" }

        val finalReference = if (reference.isNullOrBlank()) UUID.randomUUID().toString() else reference

        val operationPayload = linkedMapOf<String, Any>(
            "amount" to amountInt,
            "currency" to "UGX",
            "customer" to linkedMapOf(
                "name" to accountHolderName,
                "phoneNumber" to normalizedPhone,
            ),
            "destination" to linkedMapOf(
                "accountHolderName" to accountHolderName,
                "accountNumber" to normalizedPhone,
            ),
            "description" to description,
            "method" to "mobileMoney",
            "reference" to finalReference,
            "_fingerprint" to fingerprint,
        )

        val data = executeAction(ACTION_MAKE_PAYOUT, operationPayload)
        val status = data["status"] as? String ?: "pending"
        val ref = data["reference"] as? String ?: finalReference
        val message = data["message"] as? String

        return PayoutResponse(
            status = status,
            reference = ref,
            message = message,
            data = data,
        )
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

                if (responseSignature != null) {
                    val strippedData = rawData.filterKeys { it != "_responseSignature" }
                    if (!verifyResponseSignature(strippedData, responseSignature, apiSecret)) {
                        throw NylonPayException(
                            message = "Could not verify server response signature",
                            category = "internal",
                            retryable = false,
                        )
                    }
                    return strippedData
                }

                return rawData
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
        private const val SDK_SERVICE = "sdk"
        private const val ACTION_COLLECT_PAYMENT = "sdk-collect-payment"
        private const val ACTION_GET_STATUS = "sdk-get-status"
        private const val ACTION_GET_TRANSACTION = "sdk-get-transaction"
        private const val ACTION_VERIFY_PHONE = "sdk-verify-phone"
        private const val ACTION_MAKE_PAYOUT = "sdk-make-payout"
        private const val DEFAULT_BASE_URL = "https://api.nylonpay.nilesquad.com/api/services"

        private val RETRYABLE_STATUS_CODES = setOf(408, 429, 500, 502, 503, 504)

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
         * Normalize Ugandan phone numbers (e.g. "+256 700 000000" -> "256700000000", "0700000000" -> "256700000000").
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

        private fun constantTimeEquals(a: String, b: String): Boolean {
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
