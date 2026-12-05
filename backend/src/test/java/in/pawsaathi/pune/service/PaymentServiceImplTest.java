package in.pawsaathi.pune.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import in.pawsaathi.pune.entity.AppUser;
import in.pawsaathi.pune.entity.AuditLog;
import in.pawsaathi.pune.entity.Booking;
import in.pawsaathi.pune.entity.BookingStatus;
import in.pawsaathi.pune.entity.Notification;
import in.pawsaathi.pune.entity.Payment;
import in.pawsaathi.pune.entity.PaymentStatus;
import in.pawsaathi.pune.exception.ConflictException;
import in.pawsaathi.pune.exception.PaymentException;
import in.pawsaathi.pune.model.VerifyPaymentRequest;
import in.pawsaathi.pune.repository.AuditLogRepository;
import in.pawsaathi.pune.repository.BookingRepository;
import in.pawsaathi.pune.repository.BookingStatusHistoryRepository;
import in.pawsaathi.pune.repository.NotificationRepository;
import in.pawsaathi.pune.repository.PaymentRepository;
import in.pawsaathi.pune.repository.PaymentWebhookEventRepository;
import in.pawsaathi.pune.repository.UserRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Covers the late-capture safety fix: once a booking's payment deadline has passed, a payment
 * confirmation must never confirm the booking (that is the root cause of the double-booking
 * defect this PR closes), regardless of whether it arrives via the checkout callback or the
 * webhook.
 */
class PaymentServiceImplTest {
    private static final String KEY_ID = "rzp_test_key";
    private static final String KEY_SECRET = "test-key-secret";
    private static final String WEBHOOK_SECRET = "test-webhook-secret";

    @Test
    void createOrderRejectsAndExpiresABookingPastItsPaymentDeadline() {
        BookingRepository bookings = mock(BookingRepository.class);
        BookingService bookingService = mock(BookingService.class);
        Booking booking = mock(Booking.class);
        AppUser customer = mock(AppUser.class);
        when(customer.getId()).thenReturn(5L);
        when(booking.getCustomer()).thenReturn(customer);
        when(booking.getId()).thenReturn(21L);
        when(booking.getStatus()).thenReturn(BookingStatus.PENDING_PAYMENT);
        when(booking.isPastPaymentDeadline(any())).thenReturn(true);
        when(bookings.findLockedById(21L)).thenReturn(Optional.of(booking));
        PaymentServiceImpl service =
                service(
                        bookings,
                        mock(PaymentRepository.class),
                        bookingService,
                        mock(RazorpayClient.class));

        assertThrows(ConflictException.class, () -> service.createOrder(5L, 21L));

        verify(bookingService).expireIfOverdue(21L);
    }

    @Test
    void verifyRecordsCapturedAfterExpiryInsteadOfConfirmingPastDeadline() {
        BookingRepository bookings = mock(BookingRepository.class);
        PaymentRepository payments = mock(PaymentRepository.class);
        BookingService bookingService = mock(BookingService.class);
        AuditLogRepository auditLogs = mock(AuditLogRepository.class);
        NotificationRepository notifications = mock(NotificationRepository.class);
        RazorpayClient razorpay = mock(RazorpayClient.class);
        RefundService refundService = mock(RefundService.class);
        Booking booking = mock(Booking.class);
        AppUser customer = mock(AppUser.class);
        when(customer.getId()).thenReturn(5L);
        when(booking.getCustomer()).thenReturn(customer);
        when(booking.getCaretaker()).thenReturn(mock(AppUser.class));
        when(booking.getId()).thenReturn(21L);
        when(booking.getStatus()).thenReturn(BookingStatus.PENDING_PAYMENT);
        when(booking.isPastPaymentDeadline(any())).thenReturn(true);
        when(bookings.findLockedById(21L)).thenReturn(Optional.of(booking));
        Payment payment = mock(Payment.class);
        when(payment.getStatus()).thenReturn(PaymentStatus.PENDING);
        when(payment.getProviderOrderId()).thenReturn("order_abc");
        when(payment.getAmount()).thenReturn(BigDecimal.valueOf(499));
        when(payments.findLockedByBookingId(21L)).thenReturn(Optional.of(payment));
        when(razorpay.fetchPayment("pay_xyz"))
                .thenReturn(capturedPaymentNode("order_abc", 49900));
        PaymentServiceImpl service =
                service(
                        bookings,
                        payments,
                        mock(PaymentWebhookEventRepository.class),
                        bookingService,
                        refundService,
                        razorpay,
                        auditLogs,
                        notifications);
        String signature = hmac(KEY_SECRET, "order_abc|pay_xyz");

        long bookingId =
                service.verify(
                        5L, new VerifyPaymentRequest(21L, "order_abc", "pay_xyz", signature));

        assertEquals(21L, bookingId);
        verify(payment).markCapturedAfterExpiry("pay_xyz");
        verify(payments).save(payment);
        verify(bookingService).expireIfOverdue(21L);
        verify(refundService).createForLateCapture(eq(payment), any());
        verify(booking, never()).transitionTo(BookingStatus.CONFIRMED);
        verify(auditLogs).save(any(AuditLog.class));
        verify(notifications).save(any(Notification.class));
    }

    @Test
    void createOrderPersistsNothingWhenTheBookingChangedWhileTheProviderCallWasInFlight() {
        BookingRepository bookings = mock(BookingRepository.class);
        PaymentRepository payments = mock(PaymentRepository.class);
        RazorpayClient razorpay = mock(RazorpayClient.class);
        AppUser customer = mock(AppUser.class);
        when(customer.getId()).thenReturn(5L);
        Booking before = bookingFor(customer, BookingStatus.PENDING_PAYMENT);
        Booking after = bookingFor(customer, BookingStatus.CANCELLED);
        when(bookings.findLockedById(21L)).thenReturn(Optional.of(before), Optional.of(after));
        when(razorpay.createOrder(
                        org.mockito.ArgumentMatchers.anyLong(), any(), any(), any()))
                .thenReturn(orderNode("order_new", 40000));
        PaymentServiceImpl service =
                service(bookings, payments, mock(BookingService.class), razorpay);

        assertThrows(ConflictException.class, () -> service.createOrder(5L, 21L));

        verify(payments, never()).save(any());
    }

    @Test
    void verifyDoesNotConfirmAgainWhenTheWebhookCompletedThePaymentDuringTheProviderCall() {
        BookingRepository bookings = mock(BookingRepository.class);
        PaymentRepository payments = mock(PaymentRepository.class);
        RazorpayClient razorpay = mock(RazorpayClient.class);
        AppUser customer = mock(AppUser.class);
        when(customer.getId()).thenReturn(5L);
        Booking booking = bookingFor(customer, BookingStatus.PENDING_PAYMENT);
        when(bookings.findLockedById(21L)).thenReturn(Optional.of(booking));
        Payment pending = mock(Payment.class);
        when(pending.getStatus()).thenReturn(PaymentStatus.PENDING);
        when(pending.getProviderOrderId()).thenReturn("order_abc");
        when(pending.getAmount()).thenReturn(BigDecimal.valueOf(400));
        Payment completed = mock(Payment.class);
        when(completed.getStatus()).thenReturn(PaymentStatus.SUCCEEDED);
        when(completed.getProviderPaymentId()).thenReturn("pay_xyz");
        when(payments.findLockedByBookingId(21L))
                .thenReturn(Optional.of(pending), Optional.of(completed));
        when(razorpay.fetchPayment("pay_xyz")).thenReturn(capturedPaymentNode("order_abc", 40000));
        PaymentServiceImpl service =
                service(bookings, payments, mock(BookingService.class), razorpay);
        String signature = hmac(KEY_SECRET, "order_abc|pay_xyz");

        long bookingId =
                service.verify(
                        5L, new VerifyPaymentRequest(21L, "order_abc", "pay_xyz", signature));

        assertEquals(21L, bookingId);
        verify(booking, never()).transitionTo(BookingStatus.CONFIRMED);
        verify(payments, never()).save(any());
    }

    private static Booking bookingFor(AppUser customer, BookingStatus status) {
        Booking booking = mock(Booking.class);
        when(booking.getCustomer()).thenReturn(customer);
        when(booking.getId()).thenReturn(21L);
        when(booking.getStatus()).thenReturn(status);
        when(booking.getStartsAt()).thenReturn(java.time.LocalDateTime.of(2030, 1, 1, 10, 0));
        when(booking.getEndsAt()).thenReturn(java.time.LocalDateTime.of(2030, 1, 1, 12, 0));
        when(booking.getHourlyRate()).thenReturn(BigDecimal.valueOf(200));
        return booking;
    }

    private static JsonNode orderNode(String id, long amountPaise) {
        try {
            return new ObjectMapper()
                    .readTree(
                            "{\"id\":\""
                                    + id
                                    + "\",\"amount\":"
                                    + amountPaise
                                    + ",\"currency\":\"INR\"}");
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Test
    void verifyRejectsWhenTheProviderDoesNotConfirmACapture() {
        BookingRepository bookings = mock(BookingRepository.class);
        PaymentRepository payments = mock(PaymentRepository.class);
        RazorpayClient razorpay = mock(RazorpayClient.class);
        Booking booking = mock(Booking.class);
        AppUser customer = mock(AppUser.class);
        when(customer.getId()).thenReturn(5L);
        when(booking.getCustomer()).thenReturn(customer);
        when(booking.getId()).thenReturn(21L);
        when(booking.getStatus()).thenReturn(BookingStatus.PENDING_PAYMENT);
        when(booking.isPastPaymentDeadline(any())).thenReturn(false);
        when(bookings.findLockedById(21L)).thenReturn(Optional.of(booking));
        Payment payment = mock(Payment.class);
        when(payment.getStatus()).thenReturn(PaymentStatus.PENDING);
        when(payment.getProviderOrderId()).thenReturn("order_abc");
        when(payment.getAmount()).thenReturn(BigDecimal.valueOf(499));
        when(payments.findLockedByBookingId(21L)).thenReturn(Optional.of(payment));
        // The provider says this payment was only authorized, never captured.
        when(razorpay.fetchPayment("pay_xyz"))
                .thenReturn(node("{\"captured\":false,\"status\":\"authorized\","
                        + "\"order_id\":\"order_abc\",\"amount\":49900,\"currency\":\"INR\"}"));
        PaymentServiceImpl service = service(bookings, payments, mock(BookingService.class), razorpay);
        String signature = hmac(KEY_SECRET, "order_abc|pay_xyz");

        assertThrows(
                PaymentException.class,
                () ->
                        service.verify(
                                5L,
                                new VerifyPaymentRequest(21L, "order_abc", "pay_xyz", signature)));

        verify(booking, never()).transitionTo(BookingStatus.CONFIRMED);
        verify(payment, never()).markSucceeded(any());
    }

    @Test
    void receiveWebhookRecordsCapturedAfterExpiryInsteadOfConfirmingPastDeadline() {
        BookingRepository bookings = mock(BookingRepository.class);
        PaymentRepository payments = mock(PaymentRepository.class);
        PaymentWebhookEventRepository webhookEvents = mock(PaymentWebhookEventRepository.class);
        BookingService bookingService = mock(BookingService.class);
        Booking booking = mock(Booking.class);
        when(booking.getCustomer()).thenReturn(mock(AppUser.class));
        when(booking.getCaretaker()).thenReturn(mock(AppUser.class));
        when(booking.getId()).thenReturn(21L);
        when(booking.getStatus()).thenReturn(BookingStatus.PENDING_PAYMENT);
        when(booking.isPastPaymentDeadline(any())).thenReturn(true);
        when(bookings.findLockedById(21L)).thenReturn(Optional.of(booking));
        Payment payment = mock(Payment.class);
        when(payment.getStatus()).thenReturn(PaymentStatus.PENDING);
        when(payment.getAmount()).thenReturn(BigDecimal.valueOf(499));
        when(payment.getBooking()).thenReturn(booking);
        when(payments.findByProviderOrderId("order_abc")).thenReturn(Optional.of(payment));
        when(payments.findLockedByBookingId(21L)).thenReturn(Optional.of(payment));
        PaymentServiceImpl service =
                service(
                        bookings,
                        payments,
                        webhookEvents,
                        bookingService,
                        mock(RazorpayClient.class),
                        mock(AuditLogRepository.class),
                        mock(NotificationRepository.class));
        String body =
                "{\"event\":\"payment.captured\",\"payload\":{\"payment\":{\"entity\":{"
                        + "\"order_id\":\"order_abc\",\"id\":\"pay_xyz\",\"amount\":49900}}}}";
        when(webhookEvents.insertIfNew(any(), any())).thenReturn(1);
        String signature = hmac(WEBHOOK_SECRET, body);

        boolean acknowledged = service.receiveWebhook("evt_1", signature, body);

        assertEquals(true, acknowledged);
        verify(payment).markCapturedAfterExpiry("pay_xyz");
        verify(payments).save(payment);
        verify(bookingService).expireIfOverdue(21L);
        verify(booking, never()).transitionTo(BookingStatus.CONFIRMED);
    }

    private PaymentServiceImpl service(
            BookingRepository bookings,
            PaymentRepository payments,
            BookingService bookingService,
            RazorpayClient razorpay) {
        return service(
                bookings,
                payments,
                mock(PaymentWebhookEventRepository.class),
                bookingService,
                razorpay,
                mock(AuditLogRepository.class),
                mock(NotificationRepository.class));
    }

    private PaymentServiceImpl service(
            BookingRepository bookings,
            PaymentRepository payments,
            BookingService bookingService,
            RazorpayClient razorpay,
            AuditLogRepository auditLogs,
            NotificationRepository notifications) {
        return service(
                bookings,
                payments,
                mock(PaymentWebhookEventRepository.class),
                bookingService,
                razorpay,
                auditLogs,
                notifications);
    }

    private PaymentServiceImpl service(
            BookingRepository bookings,
            PaymentRepository payments,
            PaymentWebhookEventRepository webhookEvents,
            BookingService bookingService,
            RazorpayClient razorpay,
            AuditLogRepository auditLogs,
            NotificationRepository notifications) {
        return service(
                bookings,
                payments,
                webhookEvents,
                bookingService,
                mock(RefundService.class),
                razorpay,
                auditLogs,
                notifications);
    }

    private PaymentServiceImpl service(
            BookingRepository bookings,
            PaymentRepository payments,
            PaymentWebhookEventRepository webhookEvents,
            BookingService bookingService,
            RefundService refundService,
            RazorpayClient razorpay,
            AuditLogRepository auditLogs,
            NotificationRepository notifications) {
        return new PaymentServiceImpl(
                bookings,
                mock(BookingStatusHistoryRepository.class),
                payments,
                webhookEvents,
                mock(UserRepository.class),
                notifications,
                auditLogs,
                bookingService,
                refundService,
                razorpay,
                mock(org.springframework.transaction.PlatformTransactionManager.class),
                new ObjectMapper(),
                KEY_ID,
                KEY_SECRET,
                WEBHOOK_SECRET);
    }

    private static String hmac(String secret, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static JsonNode capturedPaymentNode(String orderId, long amountPaise) {
        return node(
                "{\"captured\":true,\"status\":\"captured\",\"order_id\":\""
                        + orderId
                        + "\",\"amount\":"
                        + amountPaise
                        + ",\"currency\":\"INR\"}");
    }

    private static JsonNode node(String json) {
        try {
            return new ObjectMapper().readTree(json);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
