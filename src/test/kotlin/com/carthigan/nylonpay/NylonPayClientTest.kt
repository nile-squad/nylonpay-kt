package com.carthigan.nylonpay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertThrows

class NylonPayClientTest {

    @Test
    fun `createSignature produces consistent HMAC-SHA256`() {
        val sig = NylonPayClient.createSignature(
            fingerprint = "abc123",
            nonce = "deadbeef",
            timestamp = "1700000000000",
            payload = mapOf("amount" to 500, "currency" to "UGX"),
            secret = "test-secret",
        )
        // HMAC-SHA256 hex is always 64 chars
        assertEquals(64, sig.length)
        // Same inputs -> same output
        val sig2 = NylonPayClient.createSignature("abc123", "deadbeef", "1700000000000",
            mapOf("amount" to 500, "currency" to "UGX"), "test-secret")
        assertEquals(sig, sig2)
    }

    @Test
    fun `createWebhookSignature produces consistent HMAC-SHA256`() {
        val body = """{"status":"success","reference":"ref-123"}""".toByteArray()
        val sig = NylonPayClient.createWebhookSignature(body, "webhook-secret")
        assertEquals(64, sig.length)
        val sig2 = NylonPayClient.createWebhookSignature(body, "webhook-secret")
        assertEquals(sig, sig2)
    }

    @Test
    fun `different secrets produce different signatures`() {
        val body = """{"test":true}""".toByteArray()
        val sig1 = NylonPayClient.createWebhookSignature(body, "secret-a")
        val sig2 = NylonPayClient.createWebhookSignature(body, "secret-b")
        assert(sig1 != sig2)
    }

    @Test
    fun `verifyResponseSignature verifies valid signature`() {
        val secret = "test-secret"
        val data = mapOf("reference" to "ref-123", "status" to "successful", "amount" to 1000)
        val canonical = Json.serialize(data)
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val signature = mac.doFinal(canonical.toByteArray()).joinToString("") { "%02x".format(it) }

        assertTrue(NylonPayClient.verifyResponseSignature(data, signature, secret))
        assertFalse(NylonPayClient.verifyResponseSignature(data, "invalid-sig", secret))
    }

    @Test
    fun `normalizePhone handles various formats`() {
        assertEquals("256700000000", NylonPayClient.normalizePhone("+256700000000"))
        assertEquals("256700000000", NylonPayClient.normalizePhone("+256 700 000 000"))
        assertEquals("256700000000", NylonPayClient.normalizePhone("0700000000"))
        assertEquals("256700000000", NylonPayClient.normalizePhone("256700000000"))
    }

    @Test
    fun `isValidPhoneFormat validates phone numbers`() {
        assertTrue(NylonPayClient.isValidPhoneFormat("256700000000"))
        assertFalse(NylonPayClient.isValidPhoneFormat("123"))
        assertFalse(NylonPayClient.isValidPhoneFormat("abc"))
    }

    @Test
    fun `collectPayment validates parameters`() {
        val client = NylonPayClient("test-key", "test-secret")

        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 0, phoneNumber = "+256700000000", reference = "ref-1")
        }

        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 499, phoneNumber = "+256700000000", reference = "ref-1")
        }

        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 500, phoneNumber = "", reference = "ref-1")
        }

        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 500, phoneNumber = "abc", reference = "ref-1")
        }
    }

    @Test
    fun `makePayout validates parameters`() {
        val client = NylonPayClient("test-key", "test-secret")

        assertThrows<IllegalArgumentException> {
            client.makePayout(amount = 4000, phoneNumber = "+256700000000", accountHolderName = "John")
        }

        assertThrows<IllegalArgumentException> {
            client.makePayout(amount = 5000, phoneNumber = "", accountHolderName = "John")
        }

        assertThrows<IllegalArgumentException> {
            client.makePayout(amount = 5000, phoneNumber = "+256700000000", accountHolderName = "")
        }
    }

    @Test
    fun `getStatus and getTransaction validate reference`() {
        val client = NylonPayClient("test-key", "test-secret")

        assertThrows<IllegalArgumentException> {
            client.getStatus("")
        }

        assertThrows<IllegalArgumentException> {
            client.getTransaction("")
        }
    }
}
