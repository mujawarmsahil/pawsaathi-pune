package in.pawsaathi.pune.entity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

class BookingTest {
    @Test
    void aRequestedBookingExpiresOnceItsResponseDeadlinePasses() {
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        Booking booking = requested(now.plusSeconds(1));

        assertFalse(booking.isExpired(now));
        assertTrue(booking.isExpired(now.plusSeconds(1)));
        assertTrue(booking.isExpired(now.plusSeconds(2)));
    }

    @Test
    void acceptingSwitchesTheClockFromResponseToPayment() {
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        Booking booking = requested(now.plusSeconds(1));

        booking.markAccepted(now.plusSeconds(900));

        assertFalse(booking.isResponseExpired(now.plusSeconds(1)));
        assertFalse(booking.isPaymentExpired(now.plusSeconds(899)));
        assertTrue(booking.isPaymentExpired(now.plusSeconds(900)));
    }

    @Test
    void pastPaymentDeadlineIsCheckedRegardlessOfTheCurrentStatus() {
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        Booking booking = requested(now.plusSeconds(7200));
        booking.markAccepted(now.plusSeconds(900));
        booking.transitionTo(BookingStatus.PAYMENT_FAILED);

        assertFalse(booking.isPastPaymentDeadline(now.plusSeconds(899)));
        assertTrue(booking.isPastPaymentDeadline(now.plusSeconds(900)));
        // isPaymentExpired is gated on PENDING_PAYMENT, so a PAYMENT_FAILED retry is not picked up
        // by the sweep (it never blocked a slot either); the status-independent check still holds.
        assertFalse(booking.isPaymentExpired(now.plusSeconds(900)));
    }

    @Test
    void expireIsTerminalAndIdempotentToCheck() {
        Instant now = Instant.parse("2026-01-01T10:00:00Z");
        Booking booking = requested(now.plusSeconds(1));
        booking.expire();

        assertFalse(booking.isResponseExpired(now.plusSeconds(1)));
        assertFalse(booking.isPaymentExpired(now.plusSeconds(1)));
    }

    private static Booking requested(Instant responseDeadlineAt) {
        return new Booking(
                null,
                null,
                null,
                null,
                LocalDateTime.of(2026, 1, 2, 10, 0),
                LocalDateTime.of(2026, 1, 2, 12, 0),
                BigDecimal.valueOf(499),
                "Baner",
                null,
                responseDeadlineAt);
    }
}
