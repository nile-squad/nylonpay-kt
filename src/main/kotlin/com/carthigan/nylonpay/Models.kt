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
    /** Present and true if this payment replayed an existing transaction with the same reference */
    val duplicate: Boolean? = null,
    /** Raw response data from the API */
    val data: Map<String, Any?> = emptyMap(),
)

/**
 * Response from a payout (withdrawal / disbursement) request.
 */
data class PayoutResponse(
    /** Payout status: "pending", "successful", "failed", "processing", "on_hold" */
    val status: String,
    /** Nylon Pay reference ID (UUID) */
    val reference: String,
    /** Human-readable message from Nylon Pay */
    val message: String? = null,
    /** Present and true if this payout replayed an existing transaction with the same reference */
    val duplicate: Boolean? = null,
    /** Raw response data from the API */
    val data: Map<String, Any?> = emptyMap(),
)

/**
 * Bank account details required when payment method is "bank".
 */
data class BankDetails(
    val accountNumber: String,
    val bankName: String,
)

/**
 * Payout destination account details.
 */
data class Destination(
    val accountHolderName: String,
    val accountNumber: String,
    val bankName: String? = null,
    val phone: String? = null,
)

/**
 * Line item for a hosted invoice.
 */
data class InvoiceItem(
    val name: String,
    val quantity: Int,
    /** Unit price in the smallest currency unit (e.g. UGX shillings). */
    val unitPrice: Long,
)

/**
 * Response from creating a hosted invoice.
 */
data class InvoiceResponse(
    /** Invoice UUID */
    val id: String,
    /** Human-readable invoice number */
    val invoiceNumber: String,
    /** Direct hosted payment URL to share with the customer */
    val paymentLink: String,
    /** Amount formatted as string */
    val amount: String,
    /** Currency code */
    val currency: String,
    /** Invoice status: "issued", "paid", etc. */
    val status: String,
    /** Raw response data from the API */
    val rawData: Map<String, Any?> = emptyMap(),
)

/**
 * Summary record for transactions in list responses.
 */
data class TransactionSummary(
    val id: String,
    val reference: String,
    val amount: Long? = null,
    val currency: String? = null,
    val status: String,
    val type: String? = null,
    val method: String? = null,
    val mode: String? = null,
    val tags: List<String> = emptyList(),
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

/**
 * Response from listing transactions.
 */
data class ListTransactionsResponse(
    val transactions: List<TransactionSummary>,
    val count: Int,
    val limit: Int,
    val offset: Int,
    val tags: List<String> = emptyList(),
    val rawData: Map<String, Any?> = emptyMap(),
)

/**
 * Detailed status of a transaction.
 */
data class TransactionStatus(
    /** Unique reference ID of the transaction */
    val reference: String,
    /** Status: "pending", "successful", "failed", "processing", "cancelled", "on_hold" */
    val status: String,
    /** Transaction ID in Nylon Pay system */
    val id: String? = null,
    /** Transaction amount in smallest currency unit */
    val amount: Long? = null,
    /** Currency (e.g. "UGX", "USD", "KES") */
    val currency: String? = null,
    /** Transaction type: "collection", "payout", etc. */
    val type: String? = null,
    /** Payment method: "mobileMoney", "bank" */
    val method: String? = null,
    /** Payment description */
    val description: String? = null,
    /** Customer phone number */
    val phone: String? = null,
    /** Customer email address */
    val email: String? = null,
    /** Reason for failure if payment failed */
    val failureReason: String? = null,
    /** Failure category grouping who caused the failure (provider/customer/internal/validation) */
    val failureCategory: String? = null,
    /** Nylon-owned failure code, e.g. "insufficient_balance" or "pin_invalid" */
    val failureCode: String? = null,
    /** Human-readable status description (especially for on_hold payouts) */
    val statusText: String? = null,
    /** Telco / operator transaction ID from customer receipt */
    val operatorTid: String? = null,
    /** Present and true if this response replayed an existing transaction */
    val duplicate: Boolean? = null,
    /** True if transaction has been pending longer than the delayed threshold */
    val delayed: Boolean? = null,
    /** Creation timestamp */
    val createdAt: String? = null,
    /** Last updated timestamp */
    val updatedAt: String? = null,
    /** Custom metadata attached to transaction */
    val metadata: Map<String, String> = emptyMap(),
    /** Tags attached to transaction */
    val tags: List<String> = emptyList(),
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
    /** Registered customer name from mobile money provider if available */
    val customerName: String? = null,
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
 * @param category Error category (e.g. "validation", "auth", "limit", "rate_limit", "network", "timeout", "internal")
 * @param retryable Whether the request can be retried safely
 * @param explicitReason Optional ALL-CAPS reason override, for cases the category alone cannot express (NETWORK vs SERVICES_DOWN)
 * @param cause Underlying exception if applicable
 */
class NylonPayException(
    message: String,
    val category: String? = null,
    val retryable: Boolean = false,
    private val explicitReason: String? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {

    /**
     * Optional machine code the backend appends after the category
     * (` -- error-code: <code>`), present only when the backend sent one.
     */
    var code: String? = null

    /**
     * The ALL-CAPS reason merchants branch on (AUTH, VALIDATION, RATE_LIMIT,
     * PROVIDER, DUPLICATE, NOT_FOUND, ACCOUNT, LIMIT, NETWORK,
     * SERVICES_DOWN, TIMEOUT, INTERNAL). Derived from the category when no
     * explicit reason was set; never disagrees with it.
     */
    val reason: String?
        get() = explicitReason ?: category?.let { CATEGORY_TO_REASON[it.lowercase()] }

    companion object {
        /** Category to reason. Category stays as the deprecated alias field. */
        val CATEGORY_TO_REASON = mapOf(
            "auth" to "AUTH",
            "validation" to "VALIDATION",
            "limit" to "LIMIT",
            "rate_limit" to "RATE_LIMIT",
            "account" to "ACCOUNT",
            "provider" to "PROVIDER",
            "duplicate" to "DUPLICATE",
            "not_found" to "NOT_FOUND",
            "internal" to "INTERNAL",
            "network" to "NETWORK",
            "timeout" to "TIMEOUT",
        )
    }
}

/**
 * The merchant's own text, sent to the payer when a collection succeeds.
 * Message is 1 to 160 characters after trimming. Each SMS costs 50 UGX from
 * the main UGX wallet; a short wallet skips it and charges nothing. Sandbox
 * collections never send.
 */
data class CollectSms(
    val message: String,
)
