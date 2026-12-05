# Changelog

## Unreleased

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

- Sandbox-only `testOutcome`, `prompt` and `sms` inputs on collections, and
  `testOutcome`/`prompt` on payouts, matching the TypeScript, Python and PHP
  SDKs.
