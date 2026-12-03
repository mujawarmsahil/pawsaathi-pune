package in.pawsaathi.pune.model;

import java.math.BigDecimal;
import java.time.Instant;

public record RefundResponse(
        long id,
        long paymentId,
        long bookingId,
        String status,
        String providerReference,
        BigDecimal amount,
        String reason,
        Instant createdAt,
        Instant updatedAt) {}
