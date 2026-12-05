package com.carthigan.nylonpay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
    fun `constructor validates credentials prefix (S12)`() {
        assertThrows<IllegalArgumentException> {
            NylonPayClient("", "nps_secret")
        }
        assertThrows<IllegalArgumentException> {
            NylonPayClient("invalid_key", "nps_secret")
        }
        assertThrows<IllegalArgumentException> {
            NylonPayClient("npk_key", "")
        }
        assertThrows<IllegalArgumentException> {
            NylonPayClient("npk_key", "invalid_secret")
        }

        val client = NylonPayClient("npk_test_key", "nps_test_secret")
        assertEquals("npk_test_key", client.apiKey)
    }

    @Test
    fun `resolveReference validates UUID format`() {
        val validUuid = "550e8400-e29b-41d4-a716-446655440000"
        assertEquals(validUuid, NylonPayClient.resolveReference(validUuid))

        // Auto-generates valid UUID on null or blank
        val generated = NylonPayClient.resolveReference(null)
        assertTrue(NylonPayClient.UUID_REGEX.matches(generated))

        val generatedBlank = NylonPayClient.resolveReference("   ")
        assertTrue(NylonPayClient.UUID_REGEX.matches(generatedBlank))

        // Rejects non-UUID strings
        assertThrows<IllegalArgumentException> {
            NylonPayClient.resolveReference("not-a-uuid")
        }
    }

    @Test
    fun `normalizeTags normalizes to lowercase and validates limits`() {
        val tags = listOf(" VIP ", "Promo-2026", "MOBILE")
        val normalized = NylonPayClient.normalizeTags(tags)
        assertEquals(listOf("vip", "promo-2026", "mobile"), normalized)

        assertNull(NylonPayClient.normalizeTags(null))

        // Rejects more than 10 tags
        assertThrows<IllegalArgumentException> {
            NylonPayClient.normalizeTags((1..11).map { "tag$it" })
        }

        // Rejects tags longer than 50 chars
        assertThrows<IllegalArgumentException> {
            NylonPayClient.normalizeTags(listOf("a".repeat(51)))
        }
    }

    @Test
    fun `collectPayment validates parameters`() {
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

        // Rejects non-UUID custom reference
        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 500, phoneNumber = "+256700000000", reference = "ref-1")
        }

        // Requires bank details when method is bank
        assertThrows<IllegalArgumentException> {
            client.collectPayment(
                amount = 500,
                phoneNumber = "+256700000000",
                reference = validUuid,
                method = "bank",
                bank = null,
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

        assertThrows<IllegalArgumentException> {
            client.getStatus("")
        }

        assertThrows<IllegalArgumentException> {
            client.getTransaction(reference = null, id = null)
        }

        assertThrows<IllegalArgumentException> {
            client.getTransaction(reference = "", id = "")
        }
    }

    @Test
    fun `listTransactions validates limit and offset ranges`() {
        val client = NylonPayClient("npk_test", "nps_test")

        assertThrows<IllegalArgumentException> {
            client.listTransactions(limit = 0)
        }

        assertThrows<IllegalArgumentException> {
            client.listTransactions(limit = 101)
        }

        assertThrows<IllegalArgumentException> {
            client.listTransactions(offset = -1)
        }
    }
}

    @Test
    fun `normalizePhone takes the payment currency dial code`() {
        // A 9-digit local number typed without its 0 takes the dial code.
        assertEquals("255712345678", NylonPayClient.normalizePhone("712345678", "TZS"))
        // A Republic of Congo local keeps its leading 0.
        assertEquals("242061234567", NylonPayClient.normalizePhone("061234567", "XAF"))
        // Kenya locals take 254.
        assertEquals("254710000000", NylonPayClient.normalizePhone("0710000000", "KES"))
        // International numbers pass through.
        assertEquals("254710000000", NylonPayClient.normalizePhone("+254 710 000 000", "KES"))
        // Unknown or blank currency means Uganda.
        assertEquals("256771234567", NylonPayClient.normalizePhone("0771234567", "GBP"))
        assertEquals("256771234567", NylonPayClient.normalizePhone("0771234567"))
    }

    @Test
    fun `requireWholeAmount rejects a fractional amount instead of truncating`() {
        // 500.75 must fail validation, not silently become 500.
        assertThrows<IllegalArgumentException> {
            NylonPayClient.requireWholeAmount(500.75)
        }
        assertEquals(500L, NylonPayClient.requireWholeAmount(500))
        assertEquals(500L, NylonPayClient.requireWholeAmount(500.0))
    }

    @Test
    fun `exception reason is uppercase and derived from category`() {
        assertEquals("PROVIDER", NylonPayException("rejected", category = "provider").reason)
        assertEquals("NOT_FOUND", NylonPayException("missing", category = "not_found").reason)
        assertEquals("VALIDATION", NylonPayException("bad input", category = "validation").reason)
        // An explicit reason wins: a connection break that is not a DNS
        // failure reads as the service being down, not this host being offline.
        val down = NylonPayException("Nylon Pay services seem to be down", category = "network", explicitReason = "SERVICES_DOWN")
        assertEquals("SERVICES_DOWN", down.reason)
        assertEquals("network", down.category)
    }

    @Test
    fun `parseErrorCategory reads past an error-code tail`() {
        // Clients advertising the error-code feature receive the code after the
        // category; the category must survive instead of degrading to internal.
        val (msg, category, code) = NylonPayClient.parseErrorCategory(
            "Payer declined -- error-type: provider -- error-code: pin_invalid",
            400,
        )
        assertEquals("Payer declined", msg)
        assertEquals("provider", category)
        assertEquals("pin_invalid", code)

        // The plain tail still parses.
        val (msg2, category2, code2) = NylonPayClient.parseErrorCategory(
            "Rejected -- error-type: account",
            400,
        )
        assertEquals("Rejected", msg2)
        assertEquals("account", category2)
        assertNull(code2)
    }

    @Test
    fun `backoff base is one second per the spec`() {
        val client = NylonPayClient("npk_test", "nps_test")
        val delay = client.calculateBackoff(0)
        // base 1000ms + jitter under 250ms.
        assertTrue(delay in 1000L..1249L, "backoff(0) = $delay, want 1000..1249")
    }
