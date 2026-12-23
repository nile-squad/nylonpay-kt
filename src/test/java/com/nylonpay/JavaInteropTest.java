package com.nylonpay;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaInteropTest {

    private static final String API_KEY = "npk_test_java_interop";
    private static final String API_SECRET = "nps_test_java_interop_secret";
    private static final String WEBHOOK_SECRET = "whsec_java_test";

    @Test
    void constructorsAndShortFactoryOverloadsWorkFromJava() {
        NylonPayClient fromFactory = NylonPayClient.create(API_KEY, API_SECRET);
        NylonPayClient fromCtor = new NylonPayClient(API_KEY, API_SECRET);

        assertNotNull(fromFactory);
        assertNotNull(fromCtor);
        assertEquals(API_KEY, fromFactory.getApiKey());
        assertEquals(NylonPayClient.DEFAULT_BASE_URL, fromCtor.getBaseUrl());
    }

    @Test
    void staticHelpersAndCryptoWorkFromJava() {
        assertEquals("256771234567", NylonPayClient.normalizePhone("0771234567"));
        assertEquals("254710000000", NylonPayClient.normalizePhone("0710000000", "KES"));

        String fp = "a".repeat(64);
        String nonce = "b".repeat(32);
        String ts = "1718976000000";
        Map<String, Object> payload = Map.of("amount", 5000, "currency", "UGX");

        String sigV1 = NylonPayClient.createSignature(fp, nonce, ts, payload, API_SECRET);
        String sigV2 = NylonPayClient.createSignatureV2(fp, nonce, ts, payload, API_SECRET);
        assertEquals(64, sigV1.length());
        assertEquals(128, sigV2.length());

        String canonicalRespSig = NylonPayClient.createWebhookSignature(
            "{\"amount\":5000,\"currency\":\"UGX\"}".getBytes(StandardCharsets.UTF_8),
            API_SECRET
        );
        assertTrue(NylonPayClient.verifyResponseSignature(payload, canonicalRespSig, API_SECRET));
        assertFalse(NylonPayClient.verifyResponseSignature(payload, "bad", API_SECRET));
    }

    @Test
    void webhookVerifierDefaultOverloadAcceptsV1AndV2Signatures() {
        NylonPayWebhookVerifier verifier = new NylonPayWebhookVerifier(WEBHOOK_SECRET);
        String body = "{\"delivery_id\":\"dlv-java-1\",\"event\":\"transaction.successful\",\"timestamp\":\""
            + Instant.now().toString()
            + "\"}";
        byte[] raw = body.getBytes(StandardCharsets.UTF_8);

        String sigV1 = NylonPayClient.createWebhookSignature(raw, WEBHOOK_SECRET);
        String sigV2 = NylonPayClient.createWebhookSignatureV2(raw, WEBHOOK_SECRET);

        VerificationResult resV1 = verifier.verify(raw, sigV1);
        VerificationResult resV2 = verifier.verify(raw, sigV2);

        assertTrue(resV1.getValid());
        assertEquals("dlv-java-1", resV1.getDeliveryId());
        assertTrue(resV2.getValid());
        assertEquals("dlv-java-1", resV2.getDeliveryId());
    }

    @Test
    void modelsAndSamLambdasWorkCleanlyFromJava() {
        Destination destination = new Destination("Jane Doe", "0771234567");
        CollectSms sms = new CollectSms("Paid!");
        BankDetails bank = new BankDetails("1234567890", "Stanbic");
        InvoiceItem item = new InvoiceItem("Widget", 2, 2500L);

        assertEquals("Jane Doe", destination.getAccountHolderName());
        assertEquals("Paid!", sms.getMessage());
        assertEquals("Stanbic", bank.getBankName());
        assertEquals(2500L, item.getUnitPrice());

        AtomicReference<String> capturedReason = new AtomicReference<>();
        SdkErrorHandler errorHandler = err -> capturedReason.set(err.getReason());
        PaymentEventHandler eventHandler = evt -> {
            assertNotNull(evt.getReference());
        };
        assertNotNull(errorHandler);
        assertNotNull(eventHandler);

        NylonPayClient client = NylonPayClient.create(
            API_KEY,
            API_SECRET,
            "http://127.0.0.1:1",
            java.time.Duration.ofSeconds(10),
            0,
            java.time.Duration.ofSeconds(1),
            null,
            null,
            "wait",
            null,
            errorHandler,
            true
        );
        assertNotNull(client);
    }

    @Test
    void shortOverloadsEnforceClientSideValidationWithoutNetwork() {
        NylonPayClient client = NylonPayClient.create(API_KEY, API_SECRET);

        assertThrows(IllegalArgumentException.class, () -> client.collectPayment(100, "0771234567"));
        assertThrows(IllegalArgumentException.class, () -> client.makePayout(1000, "0771234567", "Jane"));
        assertThrows(IllegalArgumentException.class, () -> client.createInvoice(100, "jane@example.com"));
        assertThrows(IllegalArgumentException.class, client::getTransaction);
    }
}
