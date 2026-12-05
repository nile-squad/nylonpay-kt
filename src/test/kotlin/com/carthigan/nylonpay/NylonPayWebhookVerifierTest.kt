package com.carthigan.nylonpay

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NylonPayWebhookVerifierTest {

    private val secret = "webhook_secret_12345"
    private val verifier = NylonPayWebhookVerifier(secret, maxTimestampAgeSeconds = 300)

    @Test
    fun `verify valid webhook with current timestamp`() {
        val now = Instant.now().epochSecond
        val bodyStr = """{"delivery_id":"del_abc123","timestamp":$now,"status":"success","reference":"ref_789"}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret)

        val result = verifier.verify(rawBody, signature)
        assertTrue(result.valid)
        assertEquals("del_abc123", result.deliveryId)
        assertEquals(null, result.error)
    }

    @Test
    fun `verify valid webhook with millisecond timestamp`() {
        val nowMillis = Instant.now().toEpochMilli()
        val bodyStr = """{"delivery_id":"del_ms_123","timestamp":$nowMillis,"status":"success"}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret)

        val result = verifier.verify(rawBody, signature)
        assertTrue(result.valid)
        assertEquals("del_ms_123", result.deliveryId)
    }

    @Test
    fun `verify valid webhook with ISO-8601 string timestamp`() {
        val iso = Instant.now().toString()
        val bodyStr = """{"delivery_id":"del_iso_123","timestamp":"$iso","status":"success"}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret)

        val result = verifier.verify(rawBody, signature)
        assertTrue(result.valid)
        assertEquals("del_iso_123", result.deliveryId)
    }

    @Test
    fun `reject when webhook secret is blank`() {
        val unconfiguredVerifier = NylonPayWebhookVerifier("")
        val rawBody = """{"timestamp":1700000000}""".toByteArray()
        val result = unconfiguredVerifier.verify(rawBody, "some-sig")
        assertFalse(result.valid)
        assertEquals("Webhook secret not configured", result.error)
    }

    @Test
    fun `reject when signature header is missing or blank`() {
        val rawBody = """{"timestamp":1700000000}""".toByteArray()
        val result = verifier.verify(rawBody, null)
        assertFalse(result.valid)
        assertEquals("Missing x-nylon-signature header", result.error)

        val result2 = verifier.verify(rawBody, "   ")
        assertFalse(result2.valid)
        assertEquals("Missing x-nylon-signature header", result2.error)
    }

    @Test
    fun `reject invalid signature`() {
        val now = Instant.now().epochSecond
        val bodyStr = """{"delivery_id":"del_123","timestamp":$now}"""
        val rawBody = bodyStr.toByteArray()

        val result = verifier.verify(rawBody, "invalid_signature_hex")
        assertFalse(result.valid)
        assertEquals("Invalid signature", result.error)
    }

    @Test
    fun `reject stale timestamp`() {
        val oldTimestamp = Instant.now().epochSecond - 600 // 10 minutes ago (> 300s)
        val bodyStr = """{"delivery_id":"del_old","timestamp":$oldTimestamp}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret)

        val result = verifier.verify(rawBody, signature)
        assertFalse(result.valid)
        assertEquals("del_old", result.deliveryId)
        assertTrue(result.error?.contains("Timestamp too old") == true)
    }

    @Test
    fun `reject missing or invalid timestamp`() {
        val bodyStr = """{"delivery_id":"del_no_ts"}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret)

        val result = verifier.verify(rawBody, signature)
        assertFalse(result.valid)
        assertEquals("Missing or invalid timestamp", result.error)
    }

    @Test
    fun `reject non-canonical uppercase signature`() {
        val now = Instant.now().epochSecond
        val bodyStr = """{"delivery_id":"del_case","timestamp":$now}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret).uppercase()

        val result = verifier.verify(rawBody, signature)
        assertFalse(result.valid)
        assertEquals("Invalid signature: non-canonical format", result.error)
    }

    @Test
    fun `maxTimestampAgeSeconds is 0 means zero-second tolerance (rejects stale timestamp)`() {
        val zeroToleranceVerifier = NylonPayWebhookVerifier(secret, maxTimestampAgeSeconds = 0)
        val staleTimestamp = Instant.now().epochSecond - 5
        val bodyStr = """{"delivery_id":"del_stale","timestamp":$staleTimestamp}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret)

        val result = zeroToleranceVerifier.verify(rawBody, signature)
        assertFalse(result.valid)
        assertTrue(result.error?.contains("Timestamp too old") == true)
    }

    @Test
    fun `allow any timestamp when maxTimestampAgeSeconds is DISABLE_FRESHNESS_CHECK (-1)`() {
        val unconstrainedVerifier = NylonPayWebhookVerifier(secret, maxTimestampAgeSeconds = NylonPayWebhookVerifier.DISABLE_FRESHNESS_CHECK)
        val oldTimestamp = 1600000000L
        val bodyStr = """{"delivery_id":"del_any_ts","timestamp":$oldTimestamp}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, secret)

        val result = unconstrainedVerifier.verify(rawBody, signature)
        assertTrue(result.valid)
        assertEquals("del_any_ts", result.deliveryId)
    }

    @Test
    fun `client verifyWebhook convenience method works`() {
        val client = NylonPayClient("npk_test_key", "nps_secret_123")
        val now = Instant.now().epochSecond
        val bodyStr = """{"delivery_id":"del_client","timestamp":$now}"""
        val rawBody = bodyStr.toByteArray()
        val signature = NylonPayClient.createWebhookSignature(rawBody, "webhook_secret_456")

        val result = client.verifyWebhook(rawBody, signature, "webhook_secret_456")
        assertTrue(result.valid)
        assertEquals("del_client", result.deliveryId)

        // The API secret is not the webhook secret: a delivery signed with it
        // must fail verification, never pass.
        val signedWithApiSecret = NylonPayClient.createWebhookSignature(rawBody, "nps_secret_123")
        val wrongSecretResult = client.verifyWebhook(rawBody, signedWithApiSecret, "webhook_secret_456")
        assertFalse(wrongSecretResult.valid)
    }
}
