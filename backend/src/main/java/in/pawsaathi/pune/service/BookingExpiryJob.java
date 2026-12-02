package in.pawsaathi.pune.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Backstop for the lazy expiry check in BookingServiceImpl: a REQUESTED or PENDING_PAYMENT
 * booking is also finalized to EXPIRED on a timer, independent of whether any actor ever reads or
 * acts on it again, so the slot is released and both parties are notified even if nobody opens
 * the booking. Each booking is expired through BookingService.expireIfOverdue, which rechecks the
 * deadline under a row lock, so a run that races with an acceptance or payment is safe, and a
 * retried or overlapping run is a no-op for any booking already expired.
 */
@Component
public class BookingExpiryJob {
    private static final Logger log = LoggerFactory.getLogger(BookingExpiryJob.class);
    private static final int BATCH_SIZE = 200;

    private final BookingService bookings;

    public BookingExpiryJob(BookingService bookings) {
        this.bookings = bookings;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void expireOverdueBookings() {
        List<Long> candidates = bookings.findExpiredCandidateIds(BATCH_SIZE);
        int expired = 0;
        for (Long bookingId : candidates) {
            try {
                expired += bookings.expireIfOverdue(bookingId);
            } catch (Exception exception) {
                log.error("Failed to expire booking {}", bookingId, exception);
            }
        }
        if (expired > 0) {
            log.info("Expired {} overdue booking(s).", expired);
        }
    }
}
