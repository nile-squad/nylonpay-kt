package com.nylonpay

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Verifies Nylon Pay webhook signatures and timestamps.
 *
 * @param webhookSecret Your webhook signing secret (from Nylon dashboard)
 * @param maxTimestampAgeSeconds Maximum age of webhook timestamp in seconds (default: 300 = 5 min)
 */
class NylonPayWebhookVerifier @JvmOverloads constructor(
    private val webhookSecret: String,
    private val maxTimestampAgeSeconds: Long = 300L,
) {
    /**
     * Verify a webhook request.
     *
     * @param rawBody Raw request body bytes
     * @param signature Value of the `x-nylon-signature` header
     * @return [VerificationResult] with validity, delivery ID, and error message
     */
    fun verify(
        rawBody: ByteArray,
        signature: String?,
    ): VerificationResult {
        if (webhookSecret.isBlank()) {
            return VerificationResult(valid = false, deliveryId = null, error = "Webhook secret not configured")
        }

        if (signature.isNullOrBlank()) {
            return VerificationResult(valid = false, deliveryId = null, error = "Missing x-nylon-signature header")
        }

        if (signature != signature.lowercase()) {
            return VerificationResult(valid = false, deliveryId = null, error = "Invalid signature: non-canonical format")
        }

        val expected = when {
            NylonPayClient.CANONICAL_HEX_128.matches(signature) ->
                NylonPayClient.createWebhookSignatureV2(rawBody, webhookSecret)
            NylonPayClient.CANONICAL_HEX_64.matches(signature) ->
                NylonPayClient.createWebhookSignature(rawBody, webhookSecret)
            else ->
                return VerificationResult(valid = false, deliveryId = null, error = "Invalid signature")
        }
        if (!NylonPayClient.constantTimeEquals(expected, signature)) {
            return VerificationResult(valid = false, deliveryId = null, error = "Invalid signature")
        }

        val root = try {
            Json.parse(String(rawBody, StandardCharsets.UTF_8))
        } catch (e: Exception) {
            return VerificationResult(valid = false, deliveryId = null, error = "Invalid webhook JSON")
        }

        val deliveryId = root["delivery_id"] as? String

        if (maxTimestampAgeSeconds == DISABLE_FRESHNESS_CHECK) {
            return VerificationResult(valid = true, deliveryId = deliveryId)
        }
        if (maxTimestampAgeSeconds < 0L) {
            return VerificationResult(valid = false, deliveryId = deliveryId, error = "Invalid maxTimestampAgeSeconds")
        }

        val timestampRaw = root["timestamp"]
        val timestampEpochSeconds = extractTimestampEpochSeconds(timestampRaw)
            ?: return VerificationResult(valid = false, deliveryId = deliveryId, error = "Missing or invalid timestamp")

        val now = Instant.now().epochSecond
        val age = kotlin.math.abs(now - timestampEpochSeconds)
        if (age > maxTimestampAgeSeconds) {
            return VerificationResult(valid = false, deliveryId = deliveryId, error = "Timestamp too old (>${maxTimestampAgeSeconds}s)")
        }

        return VerificationResult(valid = true, deliveryId = deliveryId)
    }

    private fun extractTimestampEpochSeconds(value: Any?): Long? {
        if (value == null) return null
        if (value is Number) {
            val raw = value.toLong()
            return if (raw > 1_000_000_000_000L) raw / 1000 else raw
        }
        if (value is String) {
            value.toLongOrNull()?.let { raw ->
                return if (raw > 1_000_000_000_000L) raw / 1000 else raw
            }
            value.toDoubleOrNull()?.let { raw ->
                val asLong = raw.toLong()
                return if (asLong > 1_000_000_000_000L) asLong / 1000 else asLong
            }
            return try {
                OffsetDateTime.parse(value).toInstant().epochSecond
            } catch (_: DateTimeParseException) {
                try {
                    Instant.parse(value).epochSecond
                } catch (_: DateTimeParseException) {
                    null
                }
            }
        }
        return null
    }

    companion object {
        const val DISABLE_FRESHNESS_CHECK: Long = -1L
    }
}
