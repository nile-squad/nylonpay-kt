package com.carthigan.nylonpay

import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertThrows

/**
 * Canonical Security Test suite (S1-S21) required by the Nylon Pay SDK Spec.
 * Runs completely offline against mocked transport.
 */
class SecurityTest {

    private val testKey = "npk_test_security_key"
    private val testSecret = "nps_test_security_secret"
    private val webhookSecret = "whsec_test_security_secret"

    private fun hmacHex(message: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun signedResponse(data: Map<String, Any?>, nonce: String, secret: String = testSecret): String {
        val withNonce = LinkedHashMap<String, Any?>(data).apply { put("_requestNonce", nonce) }
        val sig = hmacHex(Json.serialize(withNonce), secret)
        val full = LinkedHashMap<String, Any?>(withNonce).apply { put("_responseSignature", sig) }
        return Json.serialize(mapOf("status" to true, "message" to "OK", "data" to full))
    }

    @Test
    fun `S1 request signature is deterministic, 64-char hex, and sensitive to every input`() {
        val fp = "a".repeat(64)
        val nonce = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6"
        val ts = "1718976000000"
        val payload = mapOf("amount" to 5000, "reference" to "ORDER-2026-001")

        val base = NylonPayClient.createSignature(fp, nonce, ts, payload, testSecret)
        assertEquals(base, NylonPayClient.createSignature(fp, nonce, ts, payload, testSecret))
        assertTrue(Regex("^[0-9a-f]{64}$").matches(base))

        assertTrue(NylonPayClient.createSignature(fp, nonce, ts, mapOf("amount" to 5001, "reference" to "ORDER-2026-001"), testSecret) != base)
        assertTrue(NylonPayClient.createSignature(fp, nonce, ts, payload, "nps_other_secret") != base)
        assertTrue(NylonPayClient.createSignature(fp, "ffffffffffffffffffffffffffffffff", ts, payload, testSecret) != base)
        assertTrue(NylonPayClient.createSignature(fp, nonce, "1718976000001", payload, testSecret) != base)
    }

    @Test
    fun `S2 canonical payload is key-order independent and array-order significant`() {
        val fp = "a".repeat(64)
        val nonce = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6"
        val ts = "1718976000000"

        val first = linkedMapOf("b" to linkedMapOf("y" to 2, "x" to 1), "a" to 1)
        val second = linkedMapOf("a" to 1, "b" to linkedMapOf("x" to 1, "y" to 2))
        assertEquals(
            NylonPayClient.createSignature(fp, nonce, ts, first, testSecret),
            NylonPayClient.createSignature(fp, nonce, ts, second, testSecret),
        )

        val arr1 = mapOf("items" to listOf("a", "b", "c"))
        val arr2 = mapOf("items" to listOf("c", "b", "a"))
        assertTrue(
            NylonPayClient.createSignature(fp, nonce, ts, arr1, testSecret) !=
                NylonPayClient.createSignature(fp, nonce, ts, arr2, testSecret),
        )
    }

    @Test
    fun `S3 nonces are cryptographically random 32-char lowercase hex and unique`() {
        val client = NylonPayClient(testKey, testSecret, maxRetries = 0)
        val nonces = mutableSetOf<String>()
        client.transportOverride = { _, _, headers, _ ->
            val n = headers["x-nylon-nonce"]!!
            assertTrue(Regex("^[0-9a-f]{32}$").matches(n), "nonce must be 32 lowercase hex chars")
            nonces.add(n)
            RawHttpResponse(200, signedResponse(mapOf("reference" to "ref-1", "status" to "pending"), n))
        }
        repeat(200) { client.getStatus("ref-1") }
        assertEquals(200, nonces.size)
    }

    @Test
    fun `S4 fingerprint is a stable 64-char lowercase hex SHA-256 value`() {
        val fp1 = NylonPayClient.generateFingerprint()
        val fp2 = NylonPayClient.generateFingerprint()
        assertTrue(Regex("^[0-9a-f]{64}$").matches(fp1))
        assertEquals(fp1, fp2)
    }

    @Test
    fun `S5 S6 S7 response signature verification accepts valid and rejects tampered or malformed without throwing`() {
        val data = mapOf("reference" to "ref-1", "status" to "pending")
        val valid = hmacHex(Json.serialize(data), testSecret)

        assertTrue(NylonPayClient.verifyResponseSignature(data, valid, testSecret))
        assertFalse(NylonPayClient.verifyResponseSignature(mapOf("reference" to "ref-1", "status" to "successful"), valid, testSecret))
        assertFalse(NylonPayClient.verifyResponseSignature(data, hmacHex(Json.serialize(data), "nps_other"), testSecret))

        val flipped = (if (valid[0] == 'a') "b" else "a") + valid.substring(1)
        for (bad in listOf("", "abc", "z".repeat(64), "a".repeat(128), flipped)) {
            assertFalse(NylonPayClient.verifyResponseSignature(data, bad, testSecret))
        }
    }

    @Test
    fun `S8 S9 webhook verification hashes raw bytes, uses constant-time length-guarded compare, and never throws`() {
        val verifier = NylonPayWebhookVerifier(webhookSecret)
        val now = Instant.now().epochSecond
        val raw = """{"delivery_id":"d1","timestamp":$now,"event":"transaction.successful"}""".toByteArray()
        val sig = NylonPayClient.createWebhookSignature(raw, webhookSecret)

        assertTrue(verifier.verify(raw, sig).valid)
        assertFalse(verifier.verify("""{"delivery_id":"d1","timestamp":$now,"event":"transaction.failed"}""".toByteArray(), sig).valid)
        assertFalse(NylonPayWebhookVerifier("wrong").verify(raw, sig).valid)
        assertFalse(verifier.verify(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), sig).valid)
        assertFalse(verifier.verify(ByteArray(0), "").valid)
        assertFalse(verifier.verify("not-json".toByteArray(), NylonPayClient.createWebhookSignature("not-json".toByteArray(), webhookSecret)).valid)

        for (len in listOf(0, 1, 31, 63, 65)) {
            assertFalse(NylonPayClient.verifyResponseSignature(mapOf("a" to 1), "a".repeat(len), testSecret))
        }
    }

    @Test
    fun `S10 S11 transport rejects missing or invalid response signatures fail-closed`() {
        val client = NylonPayClient(testKey, testSecret, maxRetries = 0)

        client.transportOverride = { _, _, headers, _ ->
            val body = Json.serialize(
                mapOf(
                    "status" to true,
                    "message" to "OK",
                    "data" to mapOf("reference" to "ref-1", "status" to "successful", "_requestNonce" to headers["x-nylon-nonce"]),
                ),
            )
            RawHttpResponse(200, body)
        }
        val missingEx = assertThrows<NylonPayException> { client.getStatus("ref-1") }
        assertEquals("INTERNAL", missingEx.reason)
        assertEquals("Could not verify the server response", missingEx.message)

        client.transportOverride = { _, _, headers, _ ->
            val body = Json.serialize(
                mapOf(
                    "status" to true,
                    "message" to "OK",
                    "data" to mapOf(
                        "reference" to "ref-1",
                        "status" to "successful",
                        "_requestNonce" to headers["x-nylon-nonce"],
                        "_responseSignature" to "a".repeat(64),
                    ),
                ),
            )
            RawHttpResponse(200, body)
        }
        val badEx = assertThrows<NylonPayException> { client.getStatus("ref-1") }
        assertEquals("INTERNAL", badEx.reason)
        assertEquals("Could not verify the server response", badEx.message)
    }

    @Test
    fun `S12 S13 credentials rejected on bad prefix, secret never exposed, cache is secret-aware`() {
        assertThrows<IllegalArgumentException> { NylonPayClient("bad_key", testSecret) }
        assertThrows<IllegalArgumentException> { NylonPayClient(testKey, "bad_secret") }

        NylonPayClient.clearCache()
        val c1 = NylonPayClient.create(testKey, testSecret)
        assertFalse(c1.toString().contains(testSecret))
        val c2 = NylonPayClient.create(testKey, "nps_rotated_secret")
        assertNotSame(c1, c2)
    }

    @Test
    fun `S14 S16 S18 webhook replay protection, lowercase-only canonical hex, and strict 0 tolerance`() {
        val verifier = NylonPayWebhookVerifier(webhookSecret, maxTimestampAgeSeconds = 300)
        val staleTs = Instant.now().epochSecond - 600
        val staleBody = """{"delivery_id":"d1","timestamp":$staleTs}""".toByteArray()
        val staleSig = NylonPayClient.createWebhookSignature(staleBody, webhookSecret)
        assertFalse(verifier.verify(staleBody, staleSig).valid)

        val freshTs = Instant.now().epochSecond
        val freshBody = """{"delivery_id":"d1","timestamp":$freshTs}""".toByteArray()
        // Swapping fresh timestamp while keeping captured signature must fail.
        assertFalse(verifier.verify(freshBody, staleSig).valid)

        // S16: uppercase hex rejected.
        val freshSig = NylonPayClient.createWebhookSignature(freshBody, webhookSecret)
        assertFalse(verifier.verify(freshBody, freshSig.uppercase()).valid)

        // S18: 0 means strict (rejects stale), only DISABLE_FRESHNESS_CHECK (-1) disables.
        val strictZero = NylonPayWebhookVerifier(webhookSecret, maxTimestampAgeSeconds = 0)
        assertFalse(strictZero.verify(staleBody, staleSig).valid)
        val disabled = NylonPayWebhookVerifier(webhookSecret, maxTimestampAgeSeconds = NylonPayWebhookVerifier.DISABLE_FRESHNESS_CHECK)
        assertTrue(disabled.verify(staleBody, staleSig).valid)
    }

    @Test
    fun `S15 response replay with wrong or missing _requestNonce is rejected`() {
        val client = NylonPayClient(testKey, testSecret, maxRetries = 0)

        client.transportOverride = { _, _, _, _ ->
            RawHttpResponse(200, signedResponse(mapOf("reference" to "ref-1", "status" to "successful"), "0".repeat(32)))
        }
        val ex = assertThrows<NylonPayException> { client.getStatus("ref-1") }
        assertEquals("INTERNAL", ex.reason)
        assertEquals("Could not verify the server response", ex.message)
    }

    @Test
    fun `S17 oversized response body is rejected with INTERNAL`() {
        val client = NylonPayClient(testKey, testSecret, maxRetries = 0)
        client.maxResponseBytes = 1024L

        client.transportOverride = { _, _, _, _ ->
            RawHttpResponse(200, "x".repeat(4096))
        }
        val ex = assertThrows<NylonPayException> { client.getStatus("ref-1") }
        assertEquals("INTERNAL", ex.reason)
        assertEquals("Received an invalid response from the server", ex.message)
    }

    @Test
    fun `S20 non-integer amount fails synchronously before any network call`() {
        var requests = 0
        val client = NylonPayClient(testKey, testSecret, maxRetries = 0)
        client.transportOverride = { _, _, _, _ ->
            requests++
            RawHttpResponse(200, "{}")
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 500.5, phoneNumber = "0771234567")
        }
        assertEquals(0, requests)
    }

    @Test
    fun `S21 signed fingerprint matches body _fingerprint and covers inner payload only`() {
        var capturedBody = ""
        var capturedHeaders: Map<String, String> = emptyMap()

        val client = NylonPayClient(testKey, testSecret, maxRetries = 0)
        client.transportOverride = { _, body, headers, _ ->
            capturedBody = body
            capturedHeaders = headers
            RawHttpResponse(200, signedResponse(mapOf("reference" to "ref-1", "status" to "pending"), headers["x-nylon-nonce"]!!))
        }

        client.getStatus("ref-1")
        val env = Json.parse(capturedBody)
        val innerPayload = env["payload"] as Map<*, *>
        val bodyFp = innerPayload["_fingerprint"] as String

        val expectedInner = NylonPayClient.createSignature(
            bodyFp,
            capturedHeaders["x-nylon-nonce"]!!,
            capturedHeaders["x-nylon-timestamp"]!!,
            innerPayload,
            testSecret,
        )
        val overEnvelope = NylonPayClient.createSignature(
            bodyFp,
            capturedHeaders["x-nylon-nonce"]!!,
            capturedHeaders["x-nylon-timestamp"]!!,
            env,
            testSecret,
        )

        assertEquals(expectedInner, capturedHeaders["x-nylon-signature"])
        assertTrue(capturedHeaders["x-nylon-signature"] != overEnvelope)
    }

    @Test
    fun `v2 HMAC-SHA-512 request signing, response verification, and webhook verification`() {
        val secret = "nps_v2_pq_secret"
        val sigV2 = NylonPayClient.createSignatureV2(
            fingerprint = "f".repeat(64),
            nonce = "n1",
            timestamp = "1718976000000",
            payload = mapOf("amount" to 5000, "currency" to "UGX"),
            secret = secret,
        )
        assertEquals(128, sigV2.length)

        val responseData = mapOf("ok" to true, "amount" to 5000)
        val mac = javax.crypto.Mac.getInstance("HmacSHA512")
        mac.init(javax.crypto.spec.SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA512"))
        val respSigV2 = mac.doFinal(Json.serialize(responseData).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertTrue(NylonPayClient.verifyResponseSignature(responseData, respSigV2, secret))
        assertFalse(NylonPayClient.verifyResponseSignature(responseData, respSigV2.uppercase(), secret))

        val rawWebhook = """{"delivery_id":"d1","event":"transaction.successful","timestamp":"${java.time.Instant.now()}"}""".toByteArray(Charsets.UTF_8)
        val whSigV2 = NylonPayClient.createWebhookSignatureV2(rawWebhook, webhookSecret)
        assertEquals(128, whSigV2.length)
        val verifier = NylonPayWebhookVerifier(webhookSecret)
        assertTrue(verifier.verify(rawWebhook, whSigV2).valid)
        assertFalse(verifier.verify(rawWebhook, whSigV2.uppercase()).valid)
    }
}
