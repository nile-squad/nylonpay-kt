# Nylon Pay Kotlin & Java SDK

[![JitPack](https://jitpack.io/v/nile-squad/nylonpay-kt.svg)](https://jitpack.io/#nile-squad/nylonpay-kt)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

Official Kotlin & Java SDK for the [Nylon Pay](https://nylonpay.com) payment
platform (mobile money and bank transfers across Uganda, Kenya, Tanzania,
Rwanda, DR Congo, and Republic of Congo).

Implements the Nylon Pay SDK Spec (v2.9.1) with zero third-party runtime
dependencies on JVM 11+.

## Features

- **Collect Payments:** Mobile money and bank collections, with optional custom
  success SMS (`CollectSms`), sandbox `testOutcome`, and sandbox `prompt = "pin"`.
- **Event-Driven `PaymentInstance` & Blocking Resolve:** `collectPaymentAsync` /
  `makePayoutAsync` (`on`, `once`, `off`, `waitForCompletion`, `close`) plus
  `collectPaymentAndResolve` / `makePayoutAndResolve` with adaptive polling and
  `onDelayed = "wait" | "return"`.
- **Payouts & Withdrawals:** Mobile money and bank disbursements across all
  supported markets.
- **Hosted Invoices:** Create hosted payment links (`createInvoice`, live-mode
  only, Level 2 verification required).
- **Transaction Queries & Tag Filtering:** `getStatus`, `getTransaction`,
  `listTransactions`, and `getTransactionsByTag`.
- **Phone Verification:** Pre-validate accounts and retrieve registered names
  (`verifyPhone` with optional `purpose`).
- **Webhook Verification:** Constant-time dual HMAC-SHA-512 (v2, 128 lowercase
  hex) and HMAC-SHA-256 (v1, 64 lowercase hex) verification over raw bytes,
  canonical lowercase-hex enforcement, and timestamp replay protection.
- **Security & Reliability:** RFC 8785 (JCS) request signing (V1-V7), fail-closed
  response signature and `_requestNonce` binding, streaming 10 MB response cap,
  exponential backoff with fresh per-attempt signing, reachability tracker
  (5-minute freshness, 15-second down re-check pause), global `onError` handler,
  lifecycle hooks (`SdkHooks`), and thread-safe singleton factory
  (`NylonPayClient.create`).

## Installation

### Maven Central (2.0.0+, recommended)

#### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation("com.nylonpay:nylonpay-sdk:2.0.0")
}
```

#### Maven (`pom.xml`)

```xml
<dependency>
    <groupId>com.nylonpay</groupId>
    <artifactId>nylonpay-sdk</artifactId>
    <version>2.0.0</version>
</dependency>
```

### JitPack (legacy / v1.1.0)

Version `v1.1.0` remains available via JitPack under package `com.carthigan.nylonpay`:

```kotlin
repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation("com.github.nile-squad:nylonpay-kt:v1.1.0")
}
```

## Quick Start (Kotlin)

```kotlin
import com.nylonpay.CollectSms
import com.nylonpay.NylonPayClient
import com.nylonpay.PaymentEvent

val client = NylonPayClient.create(
    apiKey = System.getenv("NYLONPAY_API_KEY"),       // npk_...
    apiSecret = System.getenv("NYLONPAY_API_SECRET"), // nps_...
    onError = { err ->
        if (err.reason == "SERVICES_DOWN") {
            println("Nylon Pay unavailable: ${err.message}")
        }
    },
)

// 1. Collect & block until terminal state
val resolvedTx = client.collectPaymentAndResolve(
    amount = 5000,
    currency = "UGX",
    phoneNumber = "0700000000", // Normalized by currency (UGX 256, KES 254, XAF 242, etc.)
    customerName = "John Doe",
    description = "Quick checkout",
    sms = CollectSms("Thanks for paying Order #1234."),
)
println("Final status: ${resolvedTx.status}")

// 2. Event-driven collection via PaymentInstance
val instance = client.collectPaymentAsync(
    amount = 5000,
    currency = "UGX",
    phoneNumber = "0700000000",
    customerName = "John Doe",
    description = "Order #1234",
)
instance
    .on(PaymentEvent.PROCESSING) { println("In flight: ${it.reference}") }
    .on(PaymentEvent.SUCCESS) { println("Paid: ${it.transaction?.id}") }
    .on(PaymentEvent.ERROR) { println("Error [${it.reason}]: ${it.error}") }
val completed = instance.waitForCompletion()

// 3. Make a payout (minimum 5,000 UGX; other markets have no Nylon floor)
val payout = client.makePayout(
    amount = 50000,
    currency = "UGX",
    phoneNumber = "0770000000",
    accountHolderName = "Jane Doe",
    description = "Reward payout",
)
println("Payout reference: ${payout.reference}")

// 4. Create a hosted invoice (live mode, Level 2 verification)
val invoice = client.createInvoice(
    amount = 25000,
    currency = "UGX",
    customerEmail = "customer@example.com",
    customerName = "Alice",
    description = "Monthly subscription",
)
println("Payment link: ${invoice.paymentLink}")
```

## Quick Start (Java)

```java
import com.nylonpay.NylonPayClient;
import com.nylonpay.NylonPayWebhookVerifier;
import com.nylonpay.PaymentEvent;
import com.nylonpay.PaymentInstance;
import com.nylonpay.TransactionStatus;
import com.nylonpay.VerificationResult;

NylonPayClient client = NylonPayClient.create(
    System.getenv("NYLONPAY_API_KEY"),    // npk_...
    System.getenv("NYLONPAY_API_SECRET")  // nps_...
);

// 1. Collect and block until terminal state
TransactionStatus tx = client.collectPaymentAndResolve(5000, "0700000000");
System.out.println("Final status: " + tx.getStatus());

// 2. Event-driven collection with clean Java void lambdas
PaymentInstance payment = client.collectPaymentAsync(5000, "0700000000");
payment.on(PaymentEvent.SUCCESS, event ->
    System.out.println("Paid: " + event.getReference())
);
payment.waitForCompletion();

// 3. Verify incoming webhooks using your webhook secret
NylonPayWebhookVerifier verifier = new NylonPayWebhookVerifier(
    System.getenv("NYLONPAY_WEBHOOK_SECRET")
);
VerificationResult result = verifier.verify(rawBodyBytes, signatureHeader);
```

## Webhook Verification

```kotlin
import com.nylonpay.NylonPayWebhookVerifier

val verifier = NylonPayWebhookVerifier(
    webhookSecret = System.getenv("NYLONPAY_WEBHOOK_SECRET"), // NOT apiSecret
    maxTimestampAgeSeconds = 300L,
)

val result = verifier.verify(rawBodyBytes, request.headers["x-nylon-signature"])
if (result.valid) {
    val deliveryId = result.deliveryId
    // Handle idempotently
}
```

`maxTimestampAgeSeconds = 0L` enforces zero seconds of tolerance (maximum
strictness). Pass `NylonPayWebhookVerifier.DISABLE_FRESHNESS_CHECK` (`-1L`) to
opt out deliberately.

## Supported Currencies

Live payment currencies: `UGX`, `KES`, `TZS`, `RWF`, `CDF`, and `XAF` (also
accepts `USD`, `EUR`, `GBP`). Local phone numbers are normalized using the
payment currency's dial code (`UGX: 256`, `KES: 254`, `TZS: 255`, `RWF: 250`,
`CDF: 243`, `XAF: 242` keeping its leading `0`).

## Configuration Options

| Parameter | Type | Default | Description |
|---|---|---|---|
| `apiKey` | `String` | Required | API key starting with `npk_` |
| `apiSecret` | `String` | Required | API secret starting with `nps_` |
| `baseUrl` | `String` | `https://api.nylonpay.com/api/services` | `NylonPayClient.LEGACY_BASE_URL` also exported |
| `timeout` | `Duration` | `90s` | Per-attempt HTTP timeout |
| `maxRetries` | `Int` | `3` | Automatic retries on 408, 429, 5xx, network errors |
| `maxPollInterval` | `Duration` | `2s` | Base polling interval (doubles up to 15s) |
| `maxPollDuration` | `Duration?` | `null` | Optional polling time cap (`null` = poll until terminal) |
| `maxPollAttempts` | `Int?` | `null` | Optional poll count cap (`null` = poll until terminal) |
| `onDelayed` | `String` | `"wait"` | `"wait"` or `"return"` when `delayed = true` |
| `hooks` | `SdkHooks?` | `null` | `beforeCollect`, `afterCollect`, `beforePayout`, `afterPayout` |
| `onError` | `SdkErrorHandler?` | `null` | Global error handler invoked once per final error |

## Error Handling

Branch on `NylonPayException.reason` (ALL-CAPS): `AUTH`, `VALIDATION`, `LIMIT`,
`RATE_LIMIT`, `ACCOUNT`, `PROVIDER`, `DUPLICATE`, `NOT_FOUND`, `INTERNAL`,
`NETWORK`, `SERVICES_DOWN`, `TIMEOUT`. `category` and `code` remain available.

```kotlin
try {
    client.collectPayment(500, "0700000000")
} catch (e: NylonPayException) {
    println("Reason: ${e.reason}, retryable=${e.retryable}, message=${e.message}")
}
```

## License

MIT License. See [LICENSE](./LICENSE).
