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
import org.springframework.transaction.annotation.Transactional;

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
    private final RefundRepository refunds;
    private final UserRepository users;
    private final AuditLogRepository auditLogs;
    private final RazorpayClient razorpay;

    public RefundServiceImpl(
            RefundRepository refunds,
            UserRepository users,
            AuditLogRepository auditLogs,
            RazorpayClient razorpay) {
        this.refunds = refunds;
        this.users = users;
        this.auditLogs = auditLogs;
        this.razorpay = razorpay;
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

    @Override
    @Transactional
    public RefundResponse retry(long refundId, long adminUserId) {
        AppUser admin =
                users.findById(adminUserId)
                        .orElseThrow(() -> new NotFoundException("Account not found."));
        Refund refund =
                refunds.findLockedById(refundId)
                        .orElseThrow(() -> new NotFoundException("Refund not found."));
        if (refund.getStatus() == RefundStatus.COMPLETED) {
            throw new ConflictException("This refund has already been completed.");
        }
        try {
            applyOutcome(refund, resolveProviderOutcome(refund));
        } catch (Exception exception) {
            // A timeout or unreadable response is an unknown outcome, never a success or a
            // permanent failure; it must be reconciled (by fetching status) before any retry.
            refund.markReconciliationRequired();
        }
        auditLogs.save(
                new AuditLog(
                        admin,
                        "REFUND_RETRY_" + refund.getStatus(),
                        "PAYMENT",
                        refund.getPayment().getId()));
        return toResponse(refund);
    }

    /**
     * Returns the provider's view of this refund case, submitting a new refund only when the
     * provider provably holds no live one. Any exception propagates, so an unknown outcome (e.g.
     * a timed-out lookup) can never fall through to a second submission.
     */
    private JsonNode resolveProviderOutcome(Refund refund) {
        String paymentId = refund.getPayment().getProviderPaymentId();
        if (refund.getProviderReference() != null && refund.getStatus() != RefundStatus.FAILED) {
            // A previous attempt reached the provider and has not failed: reconcile that attempt.
            return razorpay.fetchRefundStatus(refund.getProviderReference());
        }
        // No usable reference. A submission may have reached the provider even though we never
        // received its response, so adopt any live refund for this payment before submitting.
        JsonNode live = findLiveProviderRefund(paymentId);
        if (live != null) {
            return live;
        }
        refund.clearProviderReference();
        return razorpay.submitRefund(
                paymentId, refund.getAmount().movePointRight(2).longValueExact());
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
