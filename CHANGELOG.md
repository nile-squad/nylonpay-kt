# Changelog

## [Unreleased] (2.0.0)

### Breaking

- Renamed Kotlin/Java package from `com.carthigan.nylonpay` to `com.nylonpay`
  for the Maven Central release (`com.nylonpay:nylonpay-sdk`).
- Converted `PaymentEventHandler` and `SdkErrorHandler` from Kotlin function
  typealiases to SAM `fun interface` types so Java callers can pass clean void
  lambdas without returning `Unit.INSTANCE`.

### Added

- Configured Maven Central publishing (`com.nylonpay:nylonpay-sdk`) via
  `com.vanniktech.maven.publish` (`0.34.0`) with automatic release and
  conditional in-memory GPG signing, while preserving JitPack builds when
  `-Pgroup=com.github.nile-squad` is passed.
- Added automated `publish-maven-central` job to `.github/workflows/release.yml`
  (runs on GitHub Releases when secrets are configured, or via manual dispatch).
- Added `@JvmOverloads` and `@JvmStatic` annotations across public constructors,
  client methods, and companion helpers, plus `JavaInteropTest.java` and Java
  Quick Start documentation.

## [1.1.0] - 2026-12-23

### Fixed

- The default endpoint is `https://api.nylonpay.com/api/services`; the original
  address stays available as `LEGACY_BASE_URL`.
- `verifyWebhook` now takes the merchant's WEBHOOK secret explicitly. It
  previously used the API secret, which is a different credential, so every
  webhook failed verification.
- A fractional amount (500.75) fails validation instead of being silently
  truncated to 500.
- Every payout sends `destination.phone` (the recipient number by default);
  the server refuses payouts without it.
- Phone normalization takes the payment currency's dial code: Kenya locals get
  254, a bare 9-digit local number gets its dial code, a Republic of Congo
  local keeps its 0 (242061234567), and an unknown currency means Uganda. The
  old normalizer prepended 256 to everything.
- The response size cap counts bytes as they arrive instead of trusting
  `Content-Length`, which chunked responses never send.
- Retry backoff is 2^n seconds plus jitter, per the spec; it was 2^n half
  seconds.
- The error parser accepts the optional ` -- error-code: <code>` tail the
  backend sends to clients advertising the feature (the client now advertises
  it). Previously any coded error degraded to category `internal`, losing the
  real category.
- A connection break mid-flight or a gateway 502/503/504 reads as reason
  `SERVICES_DOWN`; a DNS or routing failure reads as `NETWORK`. Both retryable.
- `NylonPayException.reason` is the ALL-CAPS signal merchants branch on
  (PROVIDER, DUPLICATE, NOT_FOUND, ACCOUNT and the rest), derived from the
  category; `code` carries the optional machine code from the backend.
- `TransactionStatus` carries `failureCategory` and `failureCode`.

### Added

- Sandbox-only `testOutcome` (validated against `"success"`, `"fail"`, and all
  9 `FAILURE_CODES` including `pin_invalid` and `prompt_expired`), `prompt`
  (validated against `"pin"`), and `sms` (`CollectSms`, trimmed 1-160
  characters) inputs on collections, and `testOutcome`/`prompt` on payouts.
- Event-driven `PaymentInstance` (`collectPaymentAsync`, `makePayoutAsync`,
  `on`, `once`, `off`, `waitForCompletion`, `close`) with single-flight
  jittered polling, reference-mismatch checks, and `onDelayed = "wait" | "return"`.
- Thread-safe singleton factory `NylonPayClient.create(..., force = false)`
  keyed on API key, secret hash, and base URL.
- Reachability tracker (5-minute success freshness, 15-second down pause,
  3-second unsigned `POST {}` probe) and global `onError` callback.
- Lifecycle hooks (`SdkHooks`, `SdkHook`, `HookResult`, `AfterHookInput`) with
  contained error handling and full re-validation of `before*` mutations.
- Optional `purpose` parameter on `verifyPhone`, filter parameters on
  `getTransactionsByTag`, `InvoiceResponse.url`, and `maxPollAttempts` /
  `onDelayed` configuration.
- Canonical Security Test suite (`SecurityTest`, S1-S21), Integration Test
  suite (`IntegrationTest`, I1-I19), `SKILL.md`, and `LICENSE`.
- Dual HMAC-SHA-512 (v2, 128 lowercase hex) and HMAC-SHA-256 (v1, 64 lowercase hex) verification for API responses and webhooks, plus `jitpack.yml` (`openjdk21`) for JitPack builds.

### Fixed (Spec 2.9.1 parity)

- HTTP 502/503/504 after retries exhaust now return `SERVICES_DOWN` instead of
  falling through to JSON parsing (`INTERNAL`).
- Non-JSON HTTP 200 responses return a single non-retryable `INTERNAL` error
  without dumping raw response bodies.
- Error messages no longer expose internal mechanics (`missing signature`,
  `nonce mismatch`, raw payloads) per Spec Invariant 24.
- `Json.serialize` properly escapes map keys; `verifyResponseSignature` and
  `NylonPayWebhookVerifier` strictly enforce canonical lowercase hex;
  `generateFingerprint` drops runtime version fields per Spec D4.
- Retry backoff passes the current attempt index before incrementing so attempt
  0 starts at 1s + jitter (0-500ms).
- Moved the five orphaned tests in `NylonPayClientTest.kt` back inside
  `class NylonPayClientTest` and removed the unused duplicate `HttpRequest`
  builder in `NylonPayClient.kt`.
