package in.pawsaathi.pune.service;

import in.pawsaathi.pune.entity.Payment;
import in.pawsaathi.pune.model.RefundResponse;

import java.util.List;

public interface RefundService {
    /** Creates the one refund case for a late-captured payment. Idempotent: a no-op if one exists. */
    void createForLateCapture(Payment payment, String reason);

    List<RefundResponse> listUnresolved();

    RefundResponse get(long refundId);

    /** Submits (or re-checks) a refund with the provider. Admin-triggered, never automatic. */
    RefundResponse retry(long refundId, long adminUserId);
}
