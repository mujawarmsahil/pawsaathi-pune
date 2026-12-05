package in.pawsaathi.pune.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import in.pawsaathi.pune.exception.ConflictException;
import in.pawsaathi.pune.exception.NotFoundException;
import in.pawsaathi.pune.exception.PaymentException;
import in.pawsaathi.pune.model.PaymentOrderResponse;
import in.pawsaathi.pune.model.VerifyPaymentRequest;
import in.pawsaathi.pune.entity.AuditLog;
import in.pawsaathi.pune.entity.Booking;
import in.pawsaathi.pune.entity.BookingStatus;
import in.pawsaathi.pune.entity.BookingStatusHistory;
import in.pawsaathi.pune.entity.Notification;
import in.pawsaathi.pune.entity.Payment;
import in.pawsaathi.pune.entity.PaymentStatus;
import in.pawsaathi.pune.repository.AuditLogRepository;
import in.pawsaathi.pune.repository.BookingRepository;
import in.pawsaathi.pune.repository.BookingStatusHistoryRepository;
import in.pawsaathi.pune.repository.NotificationRepository;
import in.pawsaathi.pune.repository.PaymentRepository;
import in.pawsaathi.pune.repository.PaymentWebhookEventRepository;
import in.pawsaathi.pune.repository.UserRepository;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@Service
public class PaymentServiceImpl implements PaymentService {
    private final BookingRepository bookings;
    private final BookingStatusHistoryRepository history;
    private final PaymentRepository payments;
    private final PaymentWebhookEventRepository webhookEvents;
    private final UserRepository users;
    private final NotificationRepository notifications;
    private final AuditLogRepository auditLogs;
    private final BookingService bookingService;
    private final RefundService refundService;
    private final RazorpayClient razorpay;
    private final ObjectMapper mapper;
    private final String keyId;
    private final String keySecret;
    private final String webhookSecret;
    /**
     * Provider calls are made between short transactions, never inside one. Each phase below
     * re-validates state under a row lock, so nothing decided before a provider call is trusted
     * after it without a re-check.
     */
    private final TransactionTemplate tx;

    public PaymentServiceImpl(
            BookingRepository bookings,
            BookingStatusHistoryRepository history,
            PaymentRepository payments,
            PaymentWebhookEventRepository webhookEvents,
            UserRepository users,
            NotificationRepository notifications,
            AuditLogRepository auditLogs,
            BookingService bookingService,
            RefundService refundService,
            RazorpayClient razorpay,
            PlatformTransactionManager transactionManager,
            ObjectMapper mapper,
            @Value("${app.razorpay.key-id:}") String keyId,
            @Value("${app.razorpay.key-secret:}") String keySecret,
            @Value("${app.razorpay.webhook-secret:}") String webhookSecret) {
        this.tx = new TransactionTemplate(transactionManager);
        this.bookings = bookings;
        this.history = history;
        this.payments = payments;
        this.webhookEvents = webhookEvents;
        this.users = users;
        this.notifications = notifications;
        this.auditLogs = auditLogs;
        this.bookingService = bookingService;
        this.refundService = refundService;
        this.razorpay = razorpay;
        this.mapper = mapper;
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.webhookSecret = webhookSecret;
    }

    @Override
    public PaymentOrderResponse createOrder(long customerId, long bookingId) {
        requireConfiguration(keyId, keySecret);
        // Phase 1 (transaction, read-only apart from the lazy expiry): validate and price.
        OrderPlan plan = tx.execute(status -> planOrder(customerId, bookingId));
        if (plan.expired()) {
            throw new ConflictException(
                    "This booking's payment window has expired. The slot was released.");
        }
        // Phase 2 (no transaction open): the provider call.
        JsonNode order;
        try {
            order =
                    razorpay.createOrder(
                            plan.amountPaise(),
                            "INR",
                            "pawsaathi-booking-" + bookingId,
                            Map.of("booking_id", Long.toString(bookingId)));
        } catch (Exception exception) {
            throw new PaymentException(
                    "Payment provider could not create an order. Please try again.", exception);
        }
        if (order == null
                || !order.path("id").isTextual()
                || order.path("amount").asLong(-1) != plan.amountPaise()
                || !"INR".equals(order.path("currency").asText())) {
            throw new PaymentException("Payment provider returned an invalid order.");
        }
        // Phase 3 (transaction): re-lock and re-check, because the booking may have moved on
        // while the provider call was in flight.
        PaymentOrderResponse response = tx.execute(status -> attachOrder(plan, order));
        if (response == null) {
            throw new ConflictException(
                    "This booking's payment window has expired. The slot was released.");
        }
        return response;
    }

    private OrderPlan planOrder(long customerId, long bookingId) {
        Booking booking =
                bookings.findLockedById(bookingId)
                        .filter(candidate -> candidate.getCustomer().getId().equals(customerId))
                        .orElseThrow(() -> new NotFoundException("Booking not found."));
        if (booking.getStatus() != BookingStatus.PENDING_PAYMENT
                && booking.getStatus() != BookingStatus.PAYMENT_FAILED) {
            throw new ConflictException("This booking is not awaiting payment.");
        }
        if (booking.isPastPaymentDeadline(Instant.now())) {
            // Committed by the surrounding transaction because we return instead of throwing.
            bookingService.expireIfOverdue(bookingId);
            return OrderPlan.expiredPlan();
        }
        long minutes =
                java.time.Duration.between(booking.getStartsAt(), booking.getEndsAt()).toMinutes();
        BigDecimal amount =
                booking.getHourlyRate()
                        .multiply(BigDecimal.valueOf(minutes))
                        .divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
        return new OrderPlan(
                false, bookingId, amount, amount.movePointRight(2).longValueExact());
    }

    /** Returns null when the booking expired while the provider call was in flight. */
    private PaymentOrderResponse attachOrder(OrderPlan plan, JsonNode order) {
        Booking booking =
                bookings.findLockedById(plan.bookingId())
                        .orElseThrow(() -> new NotFoundException("Booking not found."));
        if (booking.getStatus() != BookingStatus.PENDING_PAYMENT
                && booking.getStatus() != BookingStatus.PAYMENT_FAILED) {
            throw new ConflictException("This booking is no longer awaiting payment.");
        }
        if (booking.isPastPaymentDeadline(Instant.now())) {
            bookingService.expireIfOverdue(plan.bookingId());
            return null;
        }
        Payment payment =
                payments.findLockedByBookingId(plan.bookingId())
                        .orElseGet(() -> new Payment(booking, plan.amount()));
        if (payment.getStatus() == PaymentStatus.SUCCEEDED) {
            throw new ConflictException("This booking has already been paid.");
        }
        payment.attachOrder(order.path("id").asText());
        payments.save(payment);
        if (booking.getStatus() == BookingStatus.PAYMENT_FAILED) {
            booking.transitionTo(BookingStatus.PENDING_PAYMENT);
            history.save(
                    new BookingStatusHistory(
                            booking,
                            BookingStatus.PAYMENT_FAILED,
                            BookingStatus.PENDING_PAYMENT,
                            booking.getCustomer(),
                            "Payment retry started"));
        }
        return new PaymentOrderResponse(keyId, payment.getProviderOrderId(), plan.amountPaise(), "INR");
    }

    /** What phase 2 of createOrder needs, captured under phase 1's lock. */
    private record OrderPlan(boolean expired, long bookingId, BigDecimal amount, long amountPaise) {
        static OrderPlan expiredPlan() {
            return new OrderPlan(true, 0L, BigDecimal.ZERO, 0L);
        }
    }

    @Override
    public long verify(long customerId, VerifyPaymentRequest request) {
        requireConfiguration(keySecret);
        // Phase 1 (transaction, read-only): ownership, order match, signature, state.
        VerifyPlan plan = tx.execute(status -> planVerification(customerId, request));
        if (plan.alreadyCompleted()) {
            return plan.bookingId();
        }
        // Phase 2 (no transaction open): the checkout signature only proves the browser's claim
        // is authentic, not that the provider captured the funds (Razorpay's own guidance
        // distinguishes the two). Ask the provider before treating anything as captured.
        JsonNode providerPayment = fetchPayment(request.razorpayPaymentId());
        requireMatchingCapturedPayment(
                providerPayment, plan.amountPaise(), request.razorpayOrderId());
        // Phase 3 (transaction): re-lock and re-check, since a webhook or a concurrent request
        // may have completed the payment while the provider call was in flight.
        return tx.execute(status -> confirmVerified(customerId, request));
    }

    private VerifyPlan planVerification(long customerId, VerifyPaymentRequest request) {
        Booking booking =
                bookings.findLockedById(request.bookingId())
                        .filter(candidate -> candidate.getCustomer().getId().equals(customerId))
                        .orElseThrow(() -> new NotFoundException("Booking not found."));
        Payment payment =
                payments.findLockedByBookingId(request.bookingId())
                        .orElseThrow(() -> new NotFoundException("Payment order not found."));
        if (!request.razorpayOrderId().equals(payment.getProviderOrderId())) {
            throw new PaymentException("Payment order does not match this booking.");
        }
        String expected =
                hmac(keySecret, request.razorpayOrderId() + "|" + request.razorpayPaymentId());
        if (!constantTime(expected, request.razorpaySignature())) {
            throw new PaymentException("Payment signature could not be verified.");
        }
        if (payment.getStatus() == PaymentStatus.SUCCEEDED
                || payment.getStatus() == PaymentStatus.CAPTURED_AFTER_EXPIRY) {
            if (!request.razorpayPaymentId().equals(payment.getProviderPaymentId())) {
                throw new ConflictException(
                        "A different payment has already completed for this booking.");
            }
            return VerifyPlan.completed(booking.getId());
        }
        if (booking.getStatus() != BookingStatus.PENDING_PAYMENT) {
            throw new ConflictException("This booking is no longer awaiting payment.");
        }
        return VerifyPlan.pending(
                booking.getId(),
                payment.getAmount().movePointRight(2).longValueExact());
    }

    private long confirmVerified(long customerId, VerifyPaymentRequest request) {
        Booking booking =
                bookings.findLockedById(request.bookingId())
                        .filter(candidate -> candidate.getCustomer().getId().equals(customerId))
                        .orElseThrow(() -> new NotFoundException("Booking not found."));
        Payment payment =
                payments.findLockedByBookingId(request.bookingId())
                        .orElseThrow(() -> new NotFoundException("Payment order not found."));
        if (payment.getStatus() == PaymentStatus.SUCCEEDED
                || payment.getStatus() == PaymentStatus.CAPTURED_AFTER_EXPIRY) {
            if (!request.razorpayPaymentId().equals(payment.getProviderPaymentId())) {
                throw new ConflictException(
                        "A different payment has already completed for this booking.");
            }
            return booking.getId();
        }
        if (booking.getStatus() != BookingStatus.PENDING_PAYMENT) {
            throw new ConflictException("This booking is no longer awaiting payment.");
        }
        if (booking.isPastPaymentDeadline(Instant.now())) {
            // The provider confirms a real capture, but the deadline already passed: the booking
            // stays expired and this is recorded for manual reconciliation rather than silently
            // confirming a slot that may have been rebooked.
            recordCapturedAfterExpiry(booking, payment, request.razorpayPaymentId());
            return booking.getId();
        }
        confirmPayment(booking, payment, request.razorpayPaymentId());
        return booking.getId();
    }

    /** What phase 3 of verify needs, captured under phase 1's lock. */
    private record VerifyPlan(boolean alreadyCompleted, long bookingId, long amountPaise) {
        static VerifyPlan completed(long bookingId) {
            return new VerifyPlan(true, bookingId, 0L);
        }

        static VerifyPlan pending(long bookingId, long amountPaise) {
            return new VerifyPlan(false, bookingId, amountPaise);
        }
    }

    @Override
    @Transactional
    public boolean receiveWebhook(String eventId, String signature, String rawBody) {
        requireConfiguration(webhookSecret);
        if (eventId == null || eventId.isBlank() || eventId.length() > 160) {
            throw new PaymentException("Webhook event ID is missing or invalid.");
        }
        if (signature == null || !constantTime(hmac(webhookSecret, rawBody), signature)) {
            throw new PaymentException("Webhook signature is invalid.", HttpStatus.UNAUTHORIZED);
        }
        JsonNode event;
        try {
            event = mapper.readTree(rawBody);
        } catch (Exception exception) {
            throw new PaymentException("Webhook body is invalid.", exception);
        }
        String eventType = event.path("event").asText("");
        int inserted = webhookEvents.insertIfNew(eventId, eventType);
        if (inserted == 0) return false;
        if (!"payment.captured".equals(eventType)) return true;

        JsonNode entity = event.path("payload").path("payment").path("entity");
        String orderId = entity.path("order_id").asText("");
        String paymentId = entity.path("id").asText("");
        long paidPaise = entity.path("amount").asLong(-1);
        if (orderId.isBlank() || paymentId.isBlank() || paidPaise < 0) {
            throw new PaymentException("Captured payment details are incomplete.");
        }
        // An unlocked lookup only to discover which booking this order belongs to; the actual
        // locks are then taken booking-first, payment-second, matching verify()'s lock order so
        // the two paths can never deadlock against each other on the same booking.
        Long bookingId =
                payments.findByProviderOrderId(orderId).map(found -> found.getBooking().getId())
                        .orElse(null);
        if (bookingId == null) return true;
        Booking booking =
                bookings.findLockedById(bookingId)
                        .orElseThrow(() -> new NotFoundException("Booking not found."));
        Payment payment =
                payments.findLockedByBookingId(bookingId)
                        .orElseThrow(() -> new NotFoundException("Payment order not found."));
        long expectedPaise = payment.getAmount().movePointRight(2).longValueExact();
        if (paidPaise != expectedPaise) {
            throw new PaymentException("Captured payment amount does not match the booking.");
        }
        if (payment.getStatus() == PaymentStatus.SUCCEEDED
                || payment.getStatus() == PaymentStatus.CAPTURED_AFTER_EXPIRY) {
            if (!paymentId.equals(payment.getProviderPaymentId())) {
                throw new ConflictException(
                        "A different payment has already completed for this booking.");
            }
            return true;
        }
        if (booking.getStatus() != BookingStatus.PENDING_PAYMENT) {
            throw new ConflictException("Booking is not awaiting payment.");
        }
        if (booking.isPastPaymentDeadline(Instant.now())) {
            recordCapturedAfterExpiry(booking, payment, paymentId);
            return true;
        }
        confirmPayment(booking, payment, paymentId);
        return true;
    }

    private void confirmPayment(Booking booking, Payment payment, String paymentId) {
        payment.markSucceeded(paymentId);
        booking.transitionTo(BookingStatus.CONFIRMED);
        history.save(
                new BookingStatusHistory(
                        booking,
                        BookingStatus.PENDING_PAYMENT,
                        BookingStatus.CONFIRMED,
                        booking.getCustomer(),
                        "Payment verified"));
        notifications.save(
                new Notification(
                        booking.getCustomer(),
                        "Payment confirmed",
                        "Your booking #" + booking.getId() + " is confirmed.",
                        "PAYMENT"));
        notifications.save(
                new Notification(
                        booking.getCaretaker(),
                        "Booking confirmed",
                        "Booking #" + booking.getId() + " is ready for your response.",
                        "BOOKING"));
        auditLogs.save(
                new AuditLog(
                        booking.getCustomer(), "PAYMENT_CONFIRMED", "BOOKING", booking.getId()));
    }

    /**
     * Records a provider capture that arrived after the booking's payment deadline. The booking
     * is finalized to EXPIRED (if the sweep has not already done so) and never confirmed from
     * here; the captured funds are tracked on the payment row for manual reconciliation. Refund
     * execution is a separate, not-yet-implemented unit of work pending the provider/funds-flow
     * decisions (D-02/D-03).
     */
    private void recordCapturedAfterExpiry(Booking booking, Payment payment, String paymentId) {
        payment.markCapturedAfterExpiry(paymentId);
        payments.save(payment);
        bookingService.expireIfOverdue(booking.getId());
        refundService.createForLateCapture(
                payment, "Captured after booking #" + booking.getId() + " expired");
        auditLogs.save(
                new AuditLog(
                        booking.getCustomer(),
                        "PAYMENT_CAPTURED_AFTER_EXPIRY",
                        "BOOKING",
                        booking.getId()));
        notifications.save(
                new Notification(
                        booking.getCustomer(),
                        "Payment received after the booking expired",
                        "Your payment for booking #"
                                + booking.getId()
                                + " was received after its payment window expired. Support will"
                                + " follow up about next steps.",
                        "PAYMENT"));
    }

    /**
     * Fetches the authoritative current state of a payment from Razorpay. A Checkout-signed
     * callback only proves the browser's claim is authentic, not that the payment is actually
     * captured; this fetch is the server-to-server confirmation that matters for NFR3.2. A
     * network failure or timeout is an unknown outcome, surfaced as retryable (503), never
     * treated as a successful capture.
     */
    private JsonNode fetchPayment(String paymentId) {
        JsonNode result;
        try {
            result = razorpay.fetchPayment(paymentId);
        } catch (Exception exception) {
            throw new PaymentException(
                    "Could not confirm payment status with the provider. Please try again.",
                    exception,
                    HttpStatus.SERVICE_UNAVAILABLE);
        }
        if (result == null) {
            throw new PaymentException(
                    "Could not confirm payment status with the provider. Please try again.",
                    HttpStatus.SERVICE_UNAVAILABLE);
        }
        return result;
    }

    private void requireMatchingCapturedPayment(
            JsonNode providerPayment, long expectedPaise, String expectedOrderId) {
        boolean captured =
                providerPayment.path("captured").asBoolean(false)
                        || "captured".equals(providerPayment.path("status").asText(""));
        boolean matches =
                captured
                        && expectedOrderId.equals(providerPayment.path("order_id").asText(""))
                        && providerPayment.path("amount").asLong(-1) == expectedPaise
                        && "INR".equals(providerPayment.path("currency").asText(""));
        if (!matches) {
            throw new PaymentException(
                    "Payment provider did not confirm a matching captured payment.",
                    HttpStatus.UNPROCESSABLE_ENTITY);
        }
    }

    private void requireConfiguration(String... values) {
        for (String value : values) {
            if (value == null || value.isBlank()) {
                throw new PaymentException("Online payment service is not configured.");
            }
        }
    }

    private static String hmac(String secret, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("Unable to verify payment signature.", exception);
        }
    }

    private static boolean constantTime(String expected, String actual) {
        return actual != null
                && MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        actual.getBytes(StandardCharsets.UTF_8));
    }
}
