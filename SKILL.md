---
name: nylonpay-kt
description: Use when integrating Nylon Pay into a server-side Kotlin or Java JVM app, collecting payments, sending payouts, checking transaction status, verifying phone numbers, creating hosted invoices, or verifying webhook signatures via the com.nylonpay:nylonpay-sdk SDK.
---

# Nylon Pay Kotlin & Java SDK

Server-side SDK for Nylon Pay on JVM 11+. Zero third-party runtime
dependencies. Published on Maven Central as `com.nylonpay:nylonpay-sdk`
(package `com.nylonpay`). Legacy `v1.1.0` remains on JitPack as
`com.github.nile-squad:nylonpay-kt:v1.1.0` (package `com.carthigan.nylonpay`).

Integration flows (language-agnostic):
[Nylon Pay integration skill](https://docs.nylonpay.com/docs/skills).
This file covers Kotlin and Java setup and syntax.
Hub: [nylonpay-overview](https://github.com/nile-squad/nylonpay-overview).

## Setup

```kotlin
import com.nylonpay.NylonPayClient

val client = NylonPayClient.create(
    apiKey = System.getenv("NYLONPAY_API_KEY"),       // must start with "npk_"
    apiSecret = System.getenv("NYLONPAY_API_SECRET"), // must start with "nps_"
    onError = { error ->
        if (error.reason == "SERVICES_DOWN") {
            pausePaymentAttempts(error.message ?: "")
        }
    },
)
```

- Server-side only. Never ship `apiSecret` to an Android app or browser client.
- Test vs live mode comes from the **key**. Use your sandbox key (`npk_test_...`)
  for test transactions and your live key (`npk_live_...`) for real money.
- With a sandbox key, pass `testOutcome` (`"success"`, `"fail"`, or any of the
  9 `FAILURE_CODES` including `"pin_invalid"` and `"prompt_expired"`) on
  collections or payouts to force the outcome.
- With a sandbox key, pass `prompt = "pin"` to hold the payment until the
  merchant types the customer's 5-digit PIN on the dashboard phone simulator
  (up to about 2 minutes, 3 tries). `testOutcome` wins if both are set.
- Amounts are whole integers in the smallest currency unit. Only `UGX` has a
  client-side floor (500 collect / 5000 payout); `KES`, `TZS`, `RWF`, `CDF`,
  and `XAF` have no Nylon floor.
- Payments move in `UGX`, `KES`, `TZS`, `RWF`, `CDF`, and `XAF`.

## Choosing an operation

| Goal | Use | Shape |
|---|---|---|
| Take money, react to live updates | `collectPaymentAsync` | `PaymentInstance` (events + `waitForCompletion()`) |
| Take money, fire-and-forget | `collectPayment` | `PaymentResponse` |
| Take money, block until final state | `collectPaymentAndResolve` | `TransactionStatus` |
| Send money, react to live updates | `makePayoutAsync` | `PaymentInstance` |
| Send money, fire-and-forget | `makePayout` | `PayoutResponse` |
| Send money, block until final state | `makePayoutAndResolve` | `TransactionStatus` |
| One-shot status | `getStatus` | `TransactionStatus` |
| Full transaction record | `getTransaction` | `TransactionStatus` (`id` or `reference`) |
| List or filter transactions | `listTransactions` / `getTransactionsByTag` | `ListTransactionsResponse` |
| Pre-validate a phone / get name | `verifyPhone` | `PhoneVerification` |
| Hosted payment link (Level 2 KYC) | `createInvoice` | `InvoiceResponse` with `.paymentLink` |
| Authenticate an incoming webhook | `NylonPayWebhookVerifier.verify` / `client.verifyWebhook` | `VerificationResult` |

## Event-driven flow

```kotlin
import com.nylonpay.CollectSms
import com.nylonpay.PaymentEvent

val payment = client.collectPaymentAsync(
    amount = 10000,
    currency = "UGX",
    phoneNumber = "0771234567",
    customerName = "Jane Doe",
    description = "Order #1234",
    sms = CollectSms("Thanks. Your balance is UGX 40,000."),
)

payment
    .on(PaymentEvent.SUCCESS) { fulfillOrder(it.transaction) }
    .on(PaymentEvent.FAILED) { notifyCustomer(it.transaction?.failureReason) }
    .on(PaymentEvent.ERROR) { logError(it.reason, it.error) }

val tx = payment.waitForCompletion() // TransactionStatus on success, null on failure/error
```

## Error handling

Catch `NylonPayException` and branch on `e.reason` (`AUTH`, `VALIDATION`,
`LIMIT`, `RATE_LIMIT`, `ACCOUNT`, `PROVIDER`, `DUPLICATE`, `NOT_FOUND`,
`INTERNAL`, `NETWORK`, `SERVICES_DOWN`, `TIMEOUT`), never on message text or
HTTP status.

## Webhooks

Verify the signature on the **raw request body bytes** with your **webhook
secret** (separate from `apiSecret`):

```kotlin
val verifier = NylonPayWebhookVerifier(
    webhookSecret = System.getenv("NYLONPAY_WEBHOOK_SECRET"),
    maxTimestampAgeSeconds = 300L,
)
val result = verifier.verify(rawBodyBytes, request.headers["x-nylon-signature"])
if (!result.valid) return respondUnauthorized()
```

`maxTimestampAgeSeconds = 0L` means zero seconds (maximum strictness), not
disabled; pass `NylonPayWebhookVerifier.DISABLE_FRESHNESS_CHECK` (`-1L`) to opt
out deliberately.

## Gotchas

- Always pass the raw, unparsed request body bytes to `verify`.
- `sms = CollectSms("...")` on collections is 1 to 160 characters after
  trimming, costs 50 UGX from your main UGX wallet on success, and never sends
  in sandbox.
- Idempotency: pass a stable UUID `reference` you own, or omit it for an
  auto-generated UUID v4.
- This SDK follows the
  [Nylon Pay SDK Spec](https://github.com/nile-squad/specs/blob/main/nylonpay-sdk-spec/spec.md).

## Other language SDKs

| Language | Package | SDK skill |
|---|---|---|
| TypeScript | [`@nile-squad/nylonpay-ts`](https://github.com/nile-squad/nylonpay-ts) | [SKILL.md](https://github.com/nile-squad/nylonpay-ts/blob/main/SKILL.md) |
| Python | [`nylonpay-py`](https://github.com/nile-squad/nylonpay-py) | [SKILL.md](https://github.com/nile-squad/nylonpay-py/blob/main/SKILL.md) |
| PHP | [`nile-squad/nylonpay-php`](https://github.com/nile-squad/nylonpay-php) | [SKILL.md](https://github.com/nile-squad/nylonpay-php/blob/main/SKILL.md) |
| Go | [`github.com/nile-squad/nylonpay-go`](https://github.com/nile-squad/nylonpay-go) | [SKILL.md](https://github.com/nile-squad/nylonpay-go/blob/main/SKILL.md) |

Integration skill: [docs](https://docs.nylonpay.com/docs/skills).
Hub: [nylonpay-overview](https://github.com/nile-squad/nylonpay-overview).
