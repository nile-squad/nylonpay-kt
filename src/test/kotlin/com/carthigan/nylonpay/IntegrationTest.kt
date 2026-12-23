package com.carthigan.nylonpay

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * Canonical Integration Test suite (I1-I19) against a live sandbox backend.
 * Runs only when NYLONPAY_API_KEY and NYLONPAY_API_SECRET are configured.
 */
@EnabledIfEnvironmentVariable(named = "NYLONPAY_API_KEY", matches = "npk_.*")
class IntegrationTest {

    private val apiKey: String get() = System.getenv("NYLONPAY_API_KEY") ?: ""
    private val apiSecret: String get() = System.getenv("NYLONPAY_API_SECRET") ?: ""
    private val baseUrl: String get() = System.getenv("NYLONPAY_BASE_URL") ?: NylonPayClient.DEFAULT_BASE_URL
    private val testPhone: String get() = System.getenv("NYLONPAY_TEST_PHONE") ?: "256700000000"

    private fun freshClient(): NylonPayClient = NylonPayClient.create(
        apiKey = apiKey,
        apiSecret = apiSecret,
        baseUrl = baseUrl,
        force = true,
    )

    @Test
    fun `I1 I2 I3 I18 collect payment, getTransaction, idempotency, and metadata round-trip`() {
        val client = freshClient()
        val ref = UUID.randomUUID().toString()
        val meta = mapOf("order_id" to "kt-int-1")

        val first = client.collectPayment(
            amount = 500,
            phoneNumber = testPhone,
            reference = ref,
            customerName = "Integration Test",
            description = "I1 collect",
            metadata = meta,
            testOutcome = "success",
        )
        assertEquals(ref, first.reference)

        val second = client.collectPayment(
            amount = 500,
            phoneNumber = testPhone,
            reference = ref,
            customerName = "Integration Test",
            description = "I3 idempotency",
            metadata = meta,
            testOutcome = "success",
        )
        assertEquals(ref, second.reference)

        val tx = client.getTransaction(reference = ref)
        assertEquals(ref, tx.reference)
        assertEquals("kt-int-1", tx.metadata["order_id"])
    }

    @Test
    fun `I4 I5 I6 payout happy path, getTransaction, and idempotency`() {
        val client = freshClient()
        val ref = UUID.randomUUID().toString()

        val first = client.makePayout(
            amount = 5000,
            phoneNumber = testPhone,
            accountHolderName = "Integration Test",
            reference = ref,
            description = "I4 payout",
            testOutcome = "success",
        )
        assertEquals(ref, first.reference)

        val second = client.makePayout(
            amount = 5000,
            phoneNumber = testPhone,
            accountHolderName = "Integration Test",
            reference = ref,
            description = "I6 idempotency",
            testOutcome = "success",
        )
        assertEquals(ref, second.reference)

        val tx = client.getTransaction(reference = ref)
        assertEquals(ref, tx.reference)
    }

    @Test
    fun `I7 verifyPhone returns result`() {
        val result = freshClient().verifyPhone(testPhone)
        assertTrue(result.phoneNumber.isNotBlank())
    }

    @Test
    fun `I8 I9 I10 I11 I12 key validation and singleton behavior`() {
        assertThrows<IllegalArgumentException> { NylonPayClient.create("", "nps_test") }
        assertThrows<IllegalArgumentException> { NylonPayClient.create("bad_key", "nps_test") }
        assertThrows<IllegalArgumentException> { NylonPayClient.create("npk_test", "") }
        assertThrows<IllegalArgumentException> { NylonPayClient.create("npk_test", "bad_secret") }

        val a = NylonPayClient.create(apiKey, apiSecret, baseUrl)
        val b = NylonPayClient.create(apiKey, apiSecret, baseUrl)
        assertSame(a, b)
    }

    @Test
    fun `I13 unknown reference returns NOT_FOUND`() {
        val ex = assertThrows<NylonPayException> {
            freshClient().getTransaction(reference = UUID.randomUUID().toString())
        }
        assertEquals("NOT_FOUND", ex.reason)
    }

    @Test
    fun `I14 I14b sub-minimum collection and payout amounts rejected`() {
        val client = freshClient()
        assertThrows<IllegalArgumentException> {
            client.collectPayment(amount = 499, phoneNumber = testPhone)
        }
        assertThrows<IllegalArgumentException> {
            client.makePayout(amount = 4999, phoneNumber = testPhone, accountHolderName = "Test")
        }
    }

    @Test
    fun `I16 unknown key yields AUTH reason`() {
        val unknown = NylonPayClient.create(
            apiKey = "npk_test_unknown_key_0000",
            apiSecret = "nps_test_unknown_secret_0000",
            baseUrl = baseUrl,
            force = true,
        )
        val ex = assertThrows<NylonPayException> {
            unknown.getStatus(UUID.randomUUID().toString())
        }
        assertEquals("AUTH", ex.reason)
    }

    @Test
    fun `I17 I19 collectPaymentAndResolve and PaymentInstance reach terminal state`() {
        val client = freshClient()
        val resolved = client.collectPaymentAndResolve(
            amount = 500,
            phoneNumber = testPhone,
            customerName = "Integration Test",
            description = "I17 resolve",
            testOutcome = "success",
        )
        assertNotNull(resolved.id)
        assertEquals(500L, resolved.amount)

        val instance = client.collectPaymentAsync(
            amount = 500,
            phoneNumber = testPhone,
            customerName = "Integration Test",
            description = "I19 polling",
            testOutcome = "success",
        )
        val tx = instance.waitForCompletion()
        assertNotNull(tx)
        assertEquals("successful", tx.status)
    }
}
