# Nylon Pay Kotlin & Java SDK

[![JitPack](https://jitpack.io/v/Carthigan-Open-Source/nylon-pay-sdk.svg)](https://jitpack.io/#Carthigan-Open-Source/nylon-pay-sdk)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

Production-grade, zero-dependency Kotlin/Java SDK for the [Nylon Pay](https://nylonpay.nilesquad.com) mobile money payment API (Uganda mobile money: MTN MoMo & Airtel Money).

## Features

- 📱 **Collect Payments** — Mobile money collections in UGX (MTN / Airtel)
- 💸 **Payouts & Withdrawals** — Mobile money disbursement / transfer to customer numbers
- 🔍 **Transaction Lookup & Real-time Status** — Query payments by reference ID
- 📞 **Phone Verification** — Validate mobile money registered phone numbers
- 🔐 **Webhook Verification** — HMAC-SHA256 signature check + delivery ID idempotency + timestamp replay protection
- ✍️ **Deterministic Request Signing** — Canonical JSON ordering + HMAC-SHA256 headers (`x-nylon-key`, `x-nylon-nonce`, `x-nylon-timestamp`, `x-nylon-signature`)
- 🛡️ **Response Integrity** — Validates server `_responseSignature` automatically
- 🔄 **Smart Retries** — Automatic exponential backoff + jitter for transient network/server glitches
- 📦 **Zero External Dependencies** — Uses only Java 11+ standard library (`java.net.http`, `javax.crypto`, `java.time`)

---

## Installation

### Option 1: JitPack (Recommended)

#### Gradle (Kotlin DSL)
```kotlin
repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation("com.github.Carthigan-Open-Source:nylon-pay-sdk:1.0.0")
}
```

#### Gradle (Groovy)
```groovy
repositories {
    mavenCentral()
    maven { url 'https://jitpack.io' }
}

dependencies {
    implementation 'com.github.Carthigan-Open-Source:nylon-pay-sdk:1.0.0'
}
```

#### Maven (`pom.xml`)
```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>

<dependency>
    <groupId>com.github.Carthigan-Open-Source</groupId>
    <artifactId>nylon-pay-sdk</artifactId>
    <version>1.0.0</version>
</dependency>
```

---

## Quick Start (Kotlin)

```kotlin
import com.carthigan.nylonpay.NylonPayClient

val client = NylonPayClient(
    apiKey = "npk_your_api_key",
    apiSecret = "nps_your_api_secret",
)

// 1. Collect Mobile Money Payment (Min: 500 UGX)
val payment = client.collectPayment(
    amount = 500,
    phoneNumber = "0700000000", // Automatically normalized to 256700000000
    customerName = "John Doe",
    description = "KaCinema Subscription",
)

println("Status: ${payment.status}")       // "pending" / "successful"
println("Reference: ${payment.reference}") // UUID reference to track payment

// 2. Check Payment Status
val status = client.getStatus(payment.reference)
println("Current Status: ${status.status}")

// 3. Make a Payout / Disbursement (Min: 5,000 UGX)
val payout = client.makePayout(
    amount = 5000,
    phoneNumber = "0770000000",
    accountHolderName = "Jane Doe",
    description = "Referral Reward",
)
println("Payout Reference: ${payout.reference}")
```

---

## Quick Start (Java)

```java
import com.carthigan.nylonpay.NylonPayClient;
import com.carthigan.nylonpay.PaymentResponse;
import com.carthigan.nylonpay.TransactionStatus;

public class Main {
    public static void main(String[] args) {
        NylonPayClient client = new NylonPayClient(
            "npk_your_api_key",
            "nps_your_api_secret"
        );

        PaymentResponse response = client.collectPayment(
            500,
            "0700000000",
            null, // auto-generates UUID
            "John Doe",
            "Subscription Payment"
        );

        System.out.println("Status: " + response.getStatus());
        System.out.println("Reference: " + response.getReference());
    }
}
```

---

## Webhook Verification

Verify webhook callbacks from Nylon Pay safely with constant-time HMAC-SHA256 signature verification and timestamp freshness validation:

### In Ktor / Spring Boot / Micronaut / Servlets:

```kotlin
import com.carthigan.nylonpay.NylonPayWebhookVerifier

val verifier = NylonPayWebhookVerifier(
    webhookSecret = "nps_your_webhook_secret", // from Nylon Pay dashboard
    maxTimestampAgeSeconds = 300L,              // 5 minutes replay tolerance
)

// In your HTTP webhook handler:
val signature = request.headers["x-nylon-signature"]
val rawBodyBytes = request.receiveChannel().toByteArray()

val result = verifier.verify(rawBodyBytes, signature)

if (result.valid) {
    val deliveryId = result.deliveryId // Use for idempotency / deduplication
    // Process the successful payment in your database
} else {
    // Reject request: 400 Bad Request or 401 Unauthorized
    println("Webhook validation failed: ${result.error}")
}
```

---

## Configuration Options

```kotlin
val client = NylonPayClient(
    apiKey = "npk_...",
    apiSecret = "nps_...",
    baseUrl = "https://api.nylonpay.nilesquad.com/api/services", // Optional custom endpoint
    timeout = Duration.ofSeconds(30),                           // Optional timeout
    maxRetries = 3,                                             // Auto-retry transient errors
)
```

| Parameter | Type | Default | Description |
|---|---|---|---|
| `apiKey` | String | *Required* | API Key starting with `npk_` |
| `apiSecret` | String | *Required* | API Secret starting with `nps_` |
| `baseUrl` | String | `https://api.nylonpay.nilesquad.com/api/services` | Base URL for API calls |
| `timeout` | Duration | `30s` | HTTP connection & read timeout |
| `maxRetries` | Int | `3` | Number of automatic retries on network/server errors (408, 429, 5xx) |

---

## API Methods

| Method | Parameters | Description |
|---|---|---|
| `collectPayment` | `amount`, `phoneNumber`, `reference?`, `customerName?`, `description?` | Trigger mobile money prompt on user's phone |
| `getStatus` | `reference` | Fetch current transaction status |
| `getTransaction` | `reference` | Fetch detailed transaction records |
| `makePayout` | `amount`, `phoneNumber`, `accountHolderName`, `reference?`, `description?` | Disburse money to customer mobile money wallet |
| `verifyPhone` | `phoneNumber` | Verify mobile money account validity |
| `verifyWebhook` | `rawBody`, `signature`, `maxTimestampAgeSeconds?` | Verify incoming webhook payload & timestamp |

---

## Error Handling

The SDK throws `NylonPayException` with detailed error categorization:

```kotlin
try {
    val res = client.collectPayment(500, "0700000000")
} catch (e: NylonPayException) {
    println("Error: ${e.message}")
    println("Category: ${e.category}")   // "validation", "auth", "limit", "rate_limit", "network", "timeout", "internal"
    println("Retryable: ${e.retryable}") // true if safe to retry
}
```

---

## License

MIT License. Copyright (c) 2026 Carthigan Open Source.
