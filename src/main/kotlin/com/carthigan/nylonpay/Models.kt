package com.carthigan.nylonpay

/**
 * Response from a collect payment request.
 */
data class PaymentResponse(
    /** Payment status: "pending", "successful", "failed", "processing", "cancelled" */
    val status: String,
    /** Nylon Pay reference ID (UUID) */
    val reference: String,
    /** Human-readable message from Nylon Pay */
    val message: String? = null,
    /** Raw response data from the API */
    val data: Map<String, Any?> = emptyMap(),
)

/**
 * Response from a payout (withdrawal / disbursement) request.
 */
data class PayoutResponse(
    /** Payout status: "pending", "successful", "failed", "processing" */
    val status: String,
    /** Nylon Pay reference ID (UUID) */
    val reference: String,
    /** Human-readable message from Nylon Pay */
    val message: String? = null,
    /** Raw response data from the API */
    val data: Map<String, Any?> = emptyMap(),
)

/**
 * Detailed status of a transaction.
 */
data class TransactionStatus(
    /** Unique reference ID of the transaction */
    val reference: String,
    /** Status: "pending", "successful", "failed", "processing", "cancelled" */
    val status: String,
    /** Transaction amount in UGX */
    val amount: Long? = null,
    /** Currency (e.g. "UGX") */
    val currency: String? = null,
    /** Reason for failure if payment failed */
    val failureReason: String? = null,
    /** Full raw transaction payload */
    val rawData: Map<String, Any?> = emptyMap(),
)

/**
 * Result of phone number validation on mobile money network.
 */
data class PhoneVerification(
    /** Whether the phone number is valid and registered on mobile money */
    val valid: Boolean,
    /** Normalized phone number (e.g. "256700000000") */
    val phoneNumber: String,
    /** Mobile network operator (e.g. "MTN", "AIRTEL") if returned */
    val operator: String? = null,
    /** Formatted display name or status */
    val message: String? = null,
)

/**
 * Result of webhook signature verification.
 */
data class VerificationResult(
    /** Whether the webhook is valid (signature + timestamp OK) */
    val valid: Boolean,
    /** Delivery ID from the webhook body (for idempotency tracking) */
    val deliveryId: String? = null,
    /** Error message if verification failed */
    val error: String? = null,
)

/**
 * Exception thrown when Nylon Pay API returns an error or request fails.
 *
 * @param message Human-readable error message
 * @param category Error category (e.g. "validation", "auth", "limit", "network", "timeout", "internal")
 * @param retryable Whether the request can be retried safely
 * @param cause Underlying exception if applicable
 */
class NylonPayException(
    message: String,
    val category: String? = null,
    val retryable: Boolean = false,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
