package in.pawsaathi.pune.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * At most one refund per payment (enforced by the unique constraint on payment_id, V14). Its
 * lifecycle is deliberately separate from Booking/Payment state: a booking stays EXPIRED
 * regardless of what happens here, and this row is the only thing that changes as the refund
 * case is worked.
 */
@Entity
@Table(name = "refunds")
public class Refund {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_id", nullable = false, unique = true)
    private Payment payment;

    @Column(nullable = false, precision = 10, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private RefundStatus status = RefundStatus.PENDING;

    @Column(name = "provider_reference", length = 160)
    private String providerReference;

    @Column(length = 500)
    private String reason;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    private long version;

    /** Set while a retry is talking to the provider; cleared when its outcome is recorded. */
    @Column(name = "in_flight_since")
    private Instant inFlightSince;

    protected Refund() {}

    public Refund(Payment payment, BigDecimal amount, String reason) {
        this.payment = payment;
        this.amount = amount;
        this.reason = reason;
    }

    public void attachProviderReference(String providerReference) {
        this.providerReference = providerReference;
    }

    /** Drops a reference to a refund the provider reported as failed, before a fresh submission. */
    public void clearProviderReference() {
        this.providerReference = null;
    }

    public void startAttempt(Instant now) {
        this.inFlightSince = now;
    }

    public void endAttempt() {
        this.inFlightSince = null;
    }

    /** True while another attempt holds a claim that has not yet gone stale. */
    public boolean isAttemptInFlight(Instant now, java.time.Duration window) {
        return inFlightSince != null && inFlightSince.plus(window).isAfter(now);
    }

    public void markPending() {
        this.status = RefundStatus.PENDING;
    }

    public void markProcessing() {
        this.status = RefundStatus.PROCESSING;
    }

    public void markCompleted() {
        this.status = RefundStatus.COMPLETED;
    }

    public void markFailed() {
        this.status = RefundStatus.FAILED;
    }

    public void markReconciliationRequired() {
        this.status = RefundStatus.RECONCILIATION_REQUIRED;
    }

    public Long getId() {
        return id;
    }

    public Payment getPayment() {
        return payment;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public RefundStatus getStatus() {
        return status;
    }

    public String getProviderReference() {
        return providerReference;
    }

    public String getReason() {
        return reason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
