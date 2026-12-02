package in.pawsaathi.pune.entity;

public enum PaymentStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    REFUNDED,
    /**
     * The provider confirmed capture after the booking's slot had already expired. The booking
     * stays EXPIRED and is never confirmed from this state; a human must reconcile the captured
     * funds (refund policy/execution is tracked separately and is not implemented here).
     */
    CAPTURED_AFTER_EXPIRY
}
