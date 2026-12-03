package in.pawsaathi.pune.entity;

public enum RefundStatus {
    PENDING,
    PROCESSING,
    COMPLETED,
    FAILED,
    REJECTED,
    /** The provider call timed out or returned an ambiguous result; must be reconciled before retrying. */
    RECONCILIATION_REQUIRED
}
