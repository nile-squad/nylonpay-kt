package com.carthigan.nylonpay

import java.net.ConnectException
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertThrows

class NylonPayClientTest {

    private fun signResponse(data: Map<String, Any?>, nonce: String, secret: String): String {
        val withNonce = LinkedHashMap<String, Any?>(data).apply { put("_requestNonce", nonce) }
        val canonical = Json.serialize(withNonce)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val sig = mac.doFinal(canonical.toByteArray()).joinToString("") { "%02x".format(it) }
        val full = LinkedHashMap<String, Any?>(withNonce).apply { put("_responseSignature", sig) }
        return Json.serialize(mapOf("status" to true, "message" to "OK", "data" to full))
    }

    @Test
    fun `createSignature produces consistent HMAC-SHA256`() {
        val sig = NylonPayClient.createSignature(
            fingerprint = "abc123",
            nonce = "deadbeef",
            timestamp = "1700000000000",
            payload = mapOf("amount" to 500, "currency" to "UGX"),
            secret = "test-secret",
        )
        assertEquals(64, sig.length)
        val sig2 = NylonPayClient.createSignature(
            "abc123",
            "deadbeef",
            "1700000000000",
            mapOf("amount" to 500, "currency" to "UGX"),
            "test-secret",
        )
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
        assertTrue(sig1 != sig2)
    }

    @Test
    fun `verifyResponseSignature verifies valid signature and rejects non-canonical`() {
        val secret = "test-secret"
        val data = mapOf("reference" to "ref-123", "status" to "successful", "amount" to 1000)
        val canonical = Json.serialize(data)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val signature = mac.doFinal(canonical.toByteArray()).joinToString("") { "%02x".format(it) }

        assertTrue(NylonPayClient.verifyResponseSignature(data, signature, secret))
        assertFalse(NylonPayClient.verifyResponseSignature(data, signature.uppercase(), secret))
        assertFalse(NylonPayClient.verifyResponseSignature(data, "$signature ", secret))
        assertFalse(NylonPayClient.verifyResponseSignature(data, "invalid-sig", secret))
    }

    @Test
    fun `normalizePhone handles various formats and multi-market currencies`() {
        assertEquals("256700000000", NylonPayClient.normalizePhone("+256700000000"))
        assertEquals("256700000000", NylonPayClient.normalizePhone("+256 700 000 000"))
        assertEquals("256700000000", NylonPayClient.normalizePhone("0700000000"))
        assertEquals("256700000000", NylonPayClient.normalizePhone("256700000000"))
        assertEquals("255712345678", NylonPayClient.normalizePhone("712345678", "TZS"))
        assertEquals("242061234567", NylonPayClient.normalizePhone("061234567", "XAF"))
        assertEquals("254710000000", NylonPayClient.normalizePhone("0710000000", "KES"))
        assertEquals("254710000000", NylonPayClient.normalizePhone("+254 710 000 000", "KES"))
        assertEquals("256771234567", NylonPayClient.normalizePhone("0771234567", "GBP"))
    }

    @Test
    fun `isValidPhoneFormat validates phone numbers`() {
        assertTrue(NylonPayClient.isValidPhoneFormat("256700000000"))
        assertFalse(NylonPayClient.isValidPhoneFormat("123"))
        assertFalse(NylonPayClient.isValidPhoneFormat("abc"))
    }

    @Test
    fun `constructor validates credentials prefix (S12)`() {
        assertThrows<IllegalArgumentException> { NylonPayClient("", "nps_secret") }
        assertThrows<IllegalArgumentException> { NylonPayClient("invalid_key", "nps_secret") }
        assertThrows<IllegalArgumentException> { NylonPayClient("npk_key", "") }
        assertThrows<IllegalArgumentException> { NylonPayClient("npk_key", "invalid_secret") }

        val client = NylonPayClient("npk_test_key", "nps_test_secret")
        assertEquals("npk_test_key", client.apiKey)
    }

    @Test
    fun `resolveReference validates UUID format`() {
        val validUuid = "550e8400-e29b-41d4-a716-446655440000"
        assertEquals(validUuid, NylonPayClient.resolveReference(validUuid))

        val generated = NylonPayClient.resolveReference(null)
        assertTrue(NylonPayClient.UUID_REGEX.matches(generated))

        val generatedBlank = NylonPayClient.resolveReference("   ")
        assertTrue(NylonPayClient.UUID_REGEX.matches(generatedBlank))

        assertThrows<IllegalArgumentException> { NylonPayClient.resolveReference("not-a-uuid") }
    }

    @Test
    fun `normalizeTags normalizes to lowercase and validates limits`() {
        val tags = listOf(" VIP ", "Promo-2026", "MOBILE")
        assertEquals(listOf("vip", "promo-2026", "mobile"), NylonPayClient.normalizeTags(tags))
        assertNull(NylonPayClient.normalizeTags(null))

        assertThrows<IllegalArgumentException> {
            NylonPayClient.normalizeTags((1..11).map { "tag$it" })
        }
        assertThrows<IllegalArgumentException> {
            NylonPayClient.normalizeTags(listOf("a".repeat(51)))
        }
    }

    @Test
    fun `collectPayment validates parameters including testOutcome prompt sms and currency`() {
        val client = NylonPayClient("npk_test", "nps_test")
        val validUuid = "550e8400-e29b-41d4-a716-446655440000"

        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 0, phoneNumber = "+256700000000", reference = validUuid)
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 499, phoneNumber = "+256700000000", reference = validUuid)
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 500, phoneNumber = "", reference = validUuid)
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 500, phoneNumber = "abc", reference = validUuid)
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 500, phoneNumber = "+256700000000", reference = "ref-1")
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(
                amount = 500,
                phoneNumber = "+256700000000",
                reference = validUuid,
                method = "bank",
                bank = null,
            )
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(
                amount = 500,
                phoneNumber = "+256700000000",
                reference = validUuid,
                currency = "XYZ",
            )
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(
                amount = 500,
                phoneNumber = "+256700000000",
                reference = validUuid,
                testOutcome = "invalid_outcome",
            )
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(
                amount = 500,
                phoneNumber = "+256700000000",
                reference = validUuid,
                prompt = "otp",
            )
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(
                amount = 500,
                phoneNumber = "+256700000000",
                reference = validUuid,
                sms = CollectSms("   "),
            )
        }
        assertThrows<IllegalArgumentException> {
            client.collectPayment(
                amount = 500,
                phoneNumber = "+256700000000",
                reference = validUuid,
                sms = CollectSms("a".repeat(161)),
            )
        }
    }

    @Test
    fun `makePayout validates parameters`() {
        val client = NylonPayClient("npk_test", "nps_test")
        val validUuid = "550e8400-e29b-41d4-a716-446655440000"

        assertThrows<IllegalArgumentException> {
            client.makePayout(amount = 4000, phoneNumber = "+256700000000", accountHolderName = "John", reference = validUuid)
        }
        assertThrows<IllegalArgumentException> {
            client.makePayout(amount = 5000, phoneNumber = "", accountHolderName = "John", reference = validUuid)
        }
        assertThrows<IllegalArgumentException> {
            client.makePayout(amount = 5000, phoneNumber = "+256700000000", accountHolderName = "", reference = validUuid)
        }
        assertThrows<IllegalArgumentException> {
            client.makePayout(
                amount = 5000,
                phoneNumber = "+256700000000",
                accountHolderName = "John",
                reference = validUuid,
                testOutcome = "bogus",
            )
        }
        assertThrows<IllegalArgumentException> {
            client.makePayout(
                amount = 5000,
                phoneNumber = "+256700000000",
                accountHolderName = "John",
                reference = validUuid,
                prompt = "sms",
            )
        }
    }

    @Test
    fun `createInvoice validates parameters`() {
        val client = NylonPayClient("npk_test", "nps_test")

        assertThrows<IllegalArgumentException> {
            client.createInvoice(amount = 400, customerEmail = "test@example.com")
        }
        assertThrows<IllegalArgumentException> {
            client.createInvoice(amount = 500, customerEmail = "")
        }
        assertThrows<IllegalArgumentException> {
            client.createInvoice(
                amount = 500,
                customerEmail = "test@example.com",
                items = listOf(InvoiceItem("Item", quantity = 0, unitPrice = 500)),
            )
        }
        assertThrows<IllegalArgumentException> {
            client.createInvoice(
                amount = 500,
                customerEmail = "test@example.com",
                items = listOf(InvoiceItem("Item", quantity = 1, unitPrice = -100)),
            )
        }
    }

    @Test
    fun `getStatus and getTransaction validate reference`() {
        val client = NylonPayClient("npk_test", "nps_test")

        assertThrows<IllegalArgumentException> { client.getStatus("") }
        assertThrows<IllegalArgumentException> { client.getTransaction(reference = null, id = null) }
        assertThrows<IllegalArgumentException> { client.getTransaction(reference = "", id = "") }
    }

    @Test
    fun `listTransactions validates limit and offset ranges`() {
        val client = NylonPayClient("npk_test", "nps_test")

        assertThrows<IllegalArgumentException> { client.listTransactions(limit = 0) }
        assertThrows<IllegalArgumentException> { client.listTransactions(limit = 101) }
        assertThrows<IllegalArgumentException> { client.listTransactions(offset = -1) }
    }

    @Test
    fun `requireWholeAmount rejects a fractional amount instead of truncating`() {
        assertThrows<IllegalArgumentException> { NylonPayClient.requireWholeAmount(500.75) }
        assertEquals(500L, NylonPayClient.requireWholeAmount(500))
        assertEquals(500L, NylonPayClient.requireWholeAmount(500.0))
    }

    @Test
    fun `exception reason is uppercase and derived from category`() {
        assertEquals("PROVIDER", NylonPayException("rejected", category = "provider").reason)
        assertEquals("NOT_FOUND", NylonPayException("missing", category = "not_found").reason)
        assertEquals("VALIDATION", NylonPayException("bad input", category = "validation").reason)
        val down = NylonPayException("Nylon Pay services seem to be down", category = "network", explicitReason = "SERVICES_DOWN")
        assertEquals("SERVICES_DOWN", down.reason)
        assertEquals("network", down.category)
        assertEquals("unreachable", down.code)
    }

    @Test
    fun `parseErrorCategory reads past an error-code tail`() {
        val (msg, category, code) = NylonPayClient.parseErrorCategory(
            "Payer declined -- error-type: provider -- error-code: pin_invalid",
            400,
        )
        assertEquals("Payer declined", msg)
        assertEquals("provider", category)
        assertEquals("pin_invalid", code)

        val (msg2, category2, code2) = NylonPayClient.parseErrorCategory(
            "Rejected -- error-type: account",
            400,
        )
        assertEquals("Rejected", msg2)
        assertEquals("account", category2)
        assertNull(code2)
    }

    @Test
    fun `backoff base is one second with up to 500ms jitter per spec`() {
        val client = NylonPayClient("npk_test", "nps_test")
        val delay = client.calculateBackoff(0)
        assertTrue(delay in 1000L..1499L, "backoff(0) = $delay, want 1000..1499")
    }

    @Test
    fun `gateway 502 503 504 returns SERVICES_DOWN and triggers reachability pause and onError`() {
        val calls = AtomicInteger(0)
        val reported = mutableListOf<NylonPayException>()
        val client = NylonPayClient(
            apiKey = "npk_test",
            apiSecret = "nps_test",
            maxRetries = 0,
            onError = { err ->
                reported.add(err)
                throw RuntimeException("handler error must be contained")
            },
        )
        client.transportOverride = { _, _, _, _ ->
            calls.incrementAndGet()
            RawHttpResponse(503, "<html>Service Unavailable</html>")
        }

        val ex1 = assertThrows<NylonPayException> { client.getStatus("ref-1") }
        assertEquals("SERVICES_DOWN", ex1.reason)
        assertEquals(NylonPayException.UNREACHABLE_NYLON_DOWN, ex1.message)
        assertTrue(ex1.retryable)

        // Second call immediately inside the 15s pause must skip the network.
        val ex2 = assertThrows<NylonPayException> { client.getStatus("ref-2") }
        assertEquals("SERVICES_DOWN", ex2.reason)
        assertEquals(1, calls.get())
        assertEquals(2, reported.size)
    }

    @Test
    fun `non-JSON 200 response returns single non-retryable INTERNAL error without raw body`() {
        val calls = AtomicInteger(0)
        val client = NylonPayClient(apiKey = "npk_test", apiSecret = "nps_test", maxRetries = 2)
        client.transportOverride = { _, _, _, _ ->
            calls.incrementAndGet()
            RawHttpResponse(200, "<html>unexpected proxy body</html>")
        }

        val ex = assertThrows<NylonPayException> { client.getStatus("ref-1") }
        assertEquals("INTERNAL", ex.reason)
        assertFalse(ex.retryable)
        assertEquals("Received an invalid response from the server", ex.message)
        assertEquals(1, calls.get())
    }

    @Test
    fun `reachability classifies DNS as NETWORK and connection refused as SERVICES_DOWN`() {
        assertEquals(
            NylonPayException.UNREACHABLE_HOST_OFFLINE,
            ReachabilityTracker.classifyUnreachable(UnknownHostException("api.nylonpay.com")),
        )
        assertEquals(
            NylonPayException.UNREACHABLE_NYLON_DOWN,
            ReachabilityTracker.classifyUnreachable(ConnectException("Connection refused")),
        )
    }

    @Test
    fun `singleton factory create caches by key secret and baseUrl and supports force`() {
        NylonPayClient.clearCache()
        val a = NylonPayClient.create("npk_test_a", "nps_secret_1")
        val b = NylonPayClient.create("npk_test_a", "nps_secret_1")
        val rotated = NylonPayClient.create("npk_test_a", "nps_secret_2")
        val forced = NylonPayClient.create("npk_test_a", "nps_secret_1", force = true)

        assertSame(a, b)
        assertNotSame(a, rotated)
        assertNotSame(a, forced)
    }

    @Test
    fun `lifecycle hooks mutate revalidate and contain errors`() {
        val secret = "nps_secret_hooks"
        val hookErrors = mutableListOf<Throwable>()
        val afterSeen = AtomicReference<HookResult?>(null)
        var sentDescription: String? = null

        val client = NylonPayClient(
            apiKey = "npk_test",
            apiSecret = secret,
            maxRetries = 0,
            hooks = SdkHooks(
                beforeCollect = SdkHook(
                    fn = { payload ->
                        LinkedHashMap(payload).apply { put("description", "Hooked description") }
                    },
                    onError = { hookErrors.add(it) },
                ),
                afterCollect = SdkHook(
                    fn = { res, _ ->
                        afterSeen.set(res)
                        throw IllegalStateException("after hook failure must be contained")
                    },
                    onError = { hookErrors.add(it) },
                ),
            ),
        )
        client.transportOverride = { _, body, headers, _ ->
            val env = Json.parse(body)
            val payload = env["payload"] as Map<*, *>
            sentDescription = payload["description"] as? String
            val ref = payload["reference"] as String
            RawHttpResponse(200, signResponse(mapOf("reference" to ref, "status" to "pending"), headers["x-nylon-nonce"]!!, secret))
        }

        val resp = client.collectPayment(amount = 5000, phoneNumber = "0771234567")
        assertEquals("pending", resp.status)
        assertEquals("Hooked description", sentDescription)
        assertNotNull(afterSeen.get())
        assertTrue(afterSeen.get()!!.isOk)
        assertEquals(1, hookErrors.size)
    }

    @Test
    fun `PaymentInstance emits processing then success and waitForCompletion returns transaction`() {
        val secret = "nps_secret_pi"
        val ref = "550e8400-e29b-41d4-a716-446655440000"
        val pollCount = AtomicInteger(0)

        val client = NylonPayClient(
            apiKey = "npk_test",
            apiSecret = secret,
            maxRetries = 0,
            maxPollInterval = Duration.ofMillis(10),
        )
        client.transportOverride = { _, body, headers, _ ->
            val env = Json.parse(body)
            val nonce = headers["x-nylon-nonce"]!!
            val data: Map<String, Any?> = when (env["action"]) {
                NylonPayClient.ACTION_COLLECT_PAYMENT -> mapOf("reference" to ref, "status" to "pending")
                NylonPayClient.ACTION_GET_STATUS -> {
                    val n = pollCount.incrementAndGet()
                    mapOf("reference" to ref, "status" to if (n >= 2) "successful" else "processing")
                }
                NylonPayClient.ACTION_GET_TRANSACTION -> mapOf(
                    "id" to "txn_1",
                    "reference" to ref,
                    "status" to "successful",
                    "amount" to 5000,
                    "currency" to "UGX",
                )
                else -> emptyMap()
            }
            RawHttpResponse(200, signResponse(data, nonce, secret))
        }

        val events = mutableListOf<PaymentEvent>()
        val instance = client.collectPaymentAsync(
            amount = 5000,
            phoneNumber = "0771234567",
            reference = ref,
            testOutcome = "pin_invalid",
        )
        instance
            .on(PaymentEvent.PROCESSING) { events.add(it.event) }
            .on(PaymentEvent.SUCCESS) { events.add(it.event) }

        val tx = instance.waitForCompletion()
        assertNotNull(tx)
        assertEquals("successful", tx.status)
        assertEquals(ref, tx.reference)
        assertTrue(PaymentEvent.PROCESSING in events)
        assertTrue(PaymentEvent.SUCCESS in events)
    }

    @Test
    fun `verifyPhone forwards optional purpose parameter`() {
        val secret = "nps_secret_vp"
        var capturedPurpose: String? = null
        val client = NylonPayClient(apiKey = "npk_test", apiSecret = secret, maxRetries = 0)
        client.transportOverride = { _, body, headers, _ ->
            val env = Json.parse(body)
            val payload = env["payload"] as Map<*, *>
            capturedPurpose = payload["purpose"] as? String
            RawHttpResponse(
                200,
                signResponse(
                    mapOf("phoneNumber" to "256771234567", "customerName" to "Jane", "verified" to true),
                    headers["x-nylon-nonce"]!!,
                    secret,
                ),
            )
        }

        val res = client.verifyPhone("0771234567", purpose = "payout")
        assertTrue(res.valid)
        assertEquals("payout", capturedPurpose)
    }
}
