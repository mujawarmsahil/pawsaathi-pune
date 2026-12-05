package in.pawsaathi.pune.service;

import com.fasterxml.jackson.databind.JsonNode;

import in.pawsaathi.pune.entity.AppUser;
import in.pawsaathi.pune.entity.AuditLog;
import in.pawsaathi.pune.entity.Payment;
import in.pawsaathi.pune.entity.Refund;
import in.pawsaathi.pune.entity.RefundStatus;
import in.pawsaathi.pune.exception.ConflictException;
import in.pawsaathi.pune.exception.NotFoundException;
import in.pawsaathi.pune.model.RefundResponse;
import in.pawsaathi.pune.repository.AuditLogRepository;
import in.pawsaathi.pune.repository.RefundRepository;
import in.pawsaathi.pune.repository.UserRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Refund/reconciliation for a payment captured after its booking's slot already expired. Launch
 * scope is deliberately minimal and explicit (confirmed with the product owner as a provisional
 * default, pending real D-02/D-03 finance sign-off): 0% platform commission, a single Razorpay
 * merchant account (no sub-merchant funds split), full refunds only. Nothing here moves money
 * without an admin explicitly triggering it via retry(); creation only records the case.
 */
@Service
public class RefundServiceImpl implements RefundService {
    /**
     * How long an attempt claim blocks other retries. A claim that outlives this window belongs to
     * a crashed or abandoned attempt; a later retry still reconciles with the provider before it
     * submits anything, so an expired claim cannot cause a second refund.
     */
    static final Duration ATTEMPT_CLAIM_WINDOW = Duration.ofMinutes(2);

    private final RefundRepository refunds;
    private final UserRepository users;
    private final AuditLogRepository auditLogs;
    private final RazorpayClient razorpay;
    /** Provider calls run between short transactions, never inside one; see retry(). */
    private final TransactionTemplate tx;

    public RefundServiceImpl(
            RefundRepository refunds,
            UserRepository users,
            AuditLogRepository auditLogs,
            RazorpayClient razorpay,
            PlatformTransactionManager transactionManager) {
        this.refunds = refunds;
        this.users = users;
        this.auditLogs = auditLogs;
        this.razorpay = razorpay;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @Override
    @Transactional
    public void createForLateCapture(Payment payment, String reason) {
        if (refunds.existsByPaymentId(payment.getId())) {
            return;
        }
        refunds.save(new Refund(payment, payment.getAmount(), reason));
    }

    @Override
    @Transactional(readOnly = true)
    public List<RefundResponse> listUnresolved() {
        return refunds.findUnresolved(RefundStatus.COMPLETED).stream().map(this::toResponse).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public RefundResponse get(long refundId) {
        return toResponse(
                refunds.findById(refundId)
                        .orElseThrow(() -> new NotFoundException("Refund not found.")));
    }

    /**
     * Three phases, so no database row lock is held across the provider call:
     * 1. claim the attempt under a lock (fails fast if another attempt is in flight);
     * 2. talk to the provider with no transaction open;
     * 3. re-lock, record the outcome, release the claim, and audit.
     * A provider failure or timeout is an unknown outcome and is recorded as
     * RECONCILIATION_REQUIRED, never as success or permanent failure.
     */
    @Override
    public RefundResponse retry(long refundId, long adminUserId) {
        Attempt attempt = tx.execute(status -> claimAttempt(refundId));
        JsonNode outcome;
        try {
            outcome = resolveProviderOutcome(attempt);
        } catch (Exception exception) {
            outcome = null;
        }
        JsonNode finalOutcome = outcome;
        return tx.execute(status -> recordAttempt(refundId, adminUserId, finalOutcome));
    }

    private Attempt claimAttempt(long refundId) {
        Refund refund =
                refunds.findLockedById(refundId)
                        .orElseThrow(() -> new NotFoundException("Refund not found."));
        if (refund.getStatus() == RefundStatus.COMPLETED) {
            throw new ConflictException("This refund has already been completed.");
        }
        Instant now = Instant.now();
        if (refund.isAttemptInFlight(now, ATTEMPT_CLAIM_WINDOW)) {
            throw new ConflictException("A refund attempt for this case is already in progress.");
        }
        if (refund.getStatus() == RefundStatus.FAILED) {
            // The provider already rejected that refund, so its reference must not be re-checked.
            refund.clearProviderReference();
        }
        refund.startAttempt(now);
        return new Attempt(
                refund.getPayment().getProviderPaymentId(),
                refund.getProviderReference(),
                refund.getAmount().movePointRight(2).longValueExact());
    }

    private RefundResponse recordAttempt(long refundId, long adminUserId, JsonNode outcome) {
        AppUser admin =
                users.findById(adminUserId)
                        .orElseThrow(() -> new NotFoundException("Account not found."));
        Refund refund =
                refunds.findLockedById(refundId)
                        .orElseThrow(() -> new NotFoundException("Refund not found."));
        if (outcome == null) {
            refund.markReconciliationRequired();
        } else {
            applyOutcome(refund, outcome);
        }
        refund.endAttempt();
        auditLogs.save(
                new AuditLog(
                        admin,
                        "REFUND_RETRY_" + refund.getStatus(),
                        "PAYMENT",
                        refund.getPayment().getId()));
        return toResponse(refund);
    }

    /** What the provider phase needs, captured under the claim. */
    private record Attempt(String providerPaymentId, String providerReference, long amountPaise) {}

    /**
     * Returns the provider's view of this refund case, submitting a new refund only when the
     * provider provably holds no live one. Any exception propagates, so an unknown outcome (e.g.
     * a timed-out lookup) can never fall through to a second submission.
     */
    private JsonNode resolveProviderOutcome(Attempt attempt) {
        if (attempt.providerReference() != null) {
            // A previous attempt reached the provider and has not failed: reconcile that attempt.
            return razorpay.fetchRefundStatus(attempt.providerReference());
        }
        // No usable reference. A submission may have reached the provider even though we never
        // received its response, so adopt any live refund for this payment before submitting.
        JsonNode live = findLiveProviderRefund(attempt.providerPaymentId());
        if (live != null) {
            return live;
        }
        return razorpay.submitRefund(attempt.providerPaymentId(), attempt.amountPaise());
    }

    private JsonNode findLiveProviderRefund(String paymentId) {
        for (JsonNode item : razorpay.listRefundsForPayment(paymentId).path("items")) {
            if (!"failed".equals(item.path("status").asText(""))) {
                return item;
            }
        }
        return null;
    }

    private void applyOutcome(Refund refund, JsonNode outcome) {
        String providerRefundId = outcome.path("id").asText(null);
        if (providerRefundId != null) {
            refund.attachProviderReference(providerRefundId);
        }
        switch (outcome.path("status").asText("")) {
            case "processed" -> refund.markCompleted();
            case "pending" -> refund.markProcessing();
            case "failed" -> refund.markFailed();
            default -> refund.markReconciliationRequired();
        }
    }

    private RefundResponse toResponse(Refund refund) {
        return new RefundResponse(
                refund.getId(),
                refund.getPayment().getId(),
                refund.getPayment().getBooking().getId(),
                refund.getStatus().name(),
                refund.getProviderReference(),
                refund.getAmount(),
                refund.getReason(),
                refund.getCreatedAt(),
                refund.getUpdatedAt());
    }
}
