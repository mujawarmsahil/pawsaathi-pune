package in.pawsaathi.pune.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import in.pawsaathi.pune.entity.AppUser;
import in.pawsaathi.pune.entity.Booking;
import in.pawsaathi.pune.entity.Payment;
import in.pawsaathi.pune.entity.Refund;
import in.pawsaathi.pune.entity.RefundStatus;
import in.pawsaathi.pune.exception.ConflictException;
import in.pawsaathi.pune.exception.NotFoundException;
import in.pawsaathi.pune.model.RefundResponse;
import in.pawsaathi.pune.repository.AuditLogRepository;
import in.pawsaathi.pune.repository.RefundRepository;
import in.pawsaathi.pune.repository.UserRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;

@ExtendWith(MockitoExtension.class)
class RefundServiceImplTest {
    @Mock RefundRepository refunds;
    @Mock UserRepository users;
    @Mock AuditLogRepository auditLogs;
    @Mock RazorpayClient razorpay;

    private RefundServiceImpl service() {
        return new RefundServiceImpl(
                refunds,
                users,
                auditLogs,
                razorpay,
                org.mockito.Mockito.mock(
                        org.springframework.transaction.PlatformTransactionManager.class));
    }

    @Test
    void createForLateCaptureIsIdempotentPerPayment() {
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(refunds.existsByPaymentId(9L)).thenReturn(true);

        service().createForLateCapture(payment, "late capture");

        verify(refunds, never()).save(any());
    }

    @Test
    void createForLateCaptureSavesExactlyOneRefundWhenNoneExists() {
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(payment.getAmount()).thenReturn(BigDecimal.valueOf(499));
        when(refunds.existsByPaymentId(9L)).thenReturn(false);

        service().createForLateCapture(payment, "late capture");

        verify(refunds).save(any(Refund.class));
    }

    @Test
    void retryRejectsAnAlreadyCompletedRefund() {
        Refund refund = mock(Refund.class);
        when(refund.getStatus()).thenReturn(RefundStatus.COMPLETED);
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));

        assertThrows(ConflictException.class, () -> service().retry(5L, 1L));

        verify(razorpay, never()).submitRefund(any(), anyLong());
    }

    @Test
    void retrySubmitsOneRefundAndRecordsTheProcessedOutcome() {
        AppUser admin = mock(AppUser.class);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(payment.getProviderPaymentId()).thenReturn("pay_xyz");
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(21L);
        when(payment.getBooking()).thenReturn(booking);
        Refund refund = spy(new Refund(payment, BigDecimal.valueOf(499), "late capture"));
        doReturn(5L).when(refund).getId();
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));
        when(razorpay.listRefundsForPayment("pay_xyz")).thenReturn(node("{\"items\":[]}"));
        when(razorpay.submitRefund("pay_xyz", 49900L)).thenReturn(node("{\"id\":\"rfnd_1\",\"status\":\"processed\"}"));

        RefundResponse response = service().retry(5L, 1L);

        assertEquals("COMPLETED", response.status());
        assertEquals("rfnd_1", response.providerReference());
    }

    @Test
    void retryAdoptsALiveRefundAfterATimedOutSubmissionInsteadOfSubmittingAgain() {
        AppUser admin = mock(AppUser.class);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(payment.getProviderPaymentId()).thenReturn("pay_xyz");
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(21L);
        when(payment.getBooking()).thenReturn(booking);
        Refund refund = spy(new Refund(payment, BigDecimal.valueOf(499), "late capture"));
        doReturn(5L).when(refund).getId();
        refund.markReconciliationRequired(); // first submit timed out: no reference was stored
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));
        when(razorpay.listRefundsForPayment("pay_xyz"))
                .thenReturn(node("{\"items\":[{\"id\":\"rfnd_9\",\"status\":\"processed\"}]}"));

        RefundResponse response = service().retry(5L, 1L);

        assertEquals("COMPLETED", response.status());
        assertEquals("rfnd_9", response.providerReference());
        verify(razorpay, never()).submitRefund(any(), anyLong());
    }

    @Test
    void retryResubmitsAfterTheProviderReportedTheEarlierRefundFailed() {
        AppUser admin = mock(AppUser.class);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(payment.getProviderPaymentId()).thenReturn("pay_xyz");
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(21L);
        when(payment.getBooking()).thenReturn(booking);
        Refund refund = spy(new Refund(payment, BigDecimal.valueOf(499), "late capture"));
        doReturn(5L).when(refund).getId();
        refund.attachProviderReference("rfnd_1");
        refund.markFailed();
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));
        when(razorpay.listRefundsForPayment("pay_xyz"))
                .thenReturn(node("{\"items\":[{\"id\":\"rfnd_1\",\"status\":\"failed\"}]}"));
        when(razorpay.submitRefund("pay_xyz", 49900L))
                .thenReturn(node("{\"id\":\"rfnd_2\",\"status\":\"processed\"}"));

        RefundResponse response = service().retry(5L, 1L);

        assertEquals("COMPLETED", response.status());
        assertEquals("rfnd_2", response.providerReference());
        verify(razorpay, never()).fetchRefundStatus(any());
    }

    @Test
    void retryNeverSubmitsWhenTheProviderLookupIsUnknown() {
        AppUser admin = mock(AppUser.class);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(payment.getProviderPaymentId()).thenReturn("pay_xyz");
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(21L);
        when(payment.getBooking()).thenReturn(booking);
        Refund refund = spy(new Refund(payment, BigDecimal.valueOf(499), "late capture"));
        doReturn(5L).when(refund).getId();
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));
        when(razorpay.listRefundsForPayment("pay_xyz")).thenThrow(new RuntimeException("timeout"));

        RefundResponse response = service().retry(5L, 1L);

        assertEquals("RECONCILIATION_REQUIRED", response.status());
        verify(razorpay, never()).submitRefund(any(), anyLong());
    }

    @Test
    void retryReconcilesAnExistingProviderReferenceInsteadOfSubmittingAgain() {
        AppUser admin = mock(AppUser.class);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(21L);
        when(payment.getBooking()).thenReturn(booking);
        Refund refund = spy(new Refund(payment, BigDecimal.valueOf(499), "late capture"));
        doReturn(5L).when(refund).getId();
        refund.attachProviderReference("rfnd_1");
        refund.markReconciliationRequired();
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));
        when(razorpay.fetchRefundStatus("rfnd_1"))
                .thenReturn(node("{\"id\":\"rfnd_1\",\"status\":\"processed\"}"));

        RefundResponse response = service().retry(5L, 1L);

        assertEquals("COMPLETED", response.status());
        verify(razorpay, never()).submitRefund(any(), anyLong());
    }

    @Test
    void retryMarksReconciliationRequiredWhenTheProviderCallFails() {
        AppUser admin = mock(AppUser.class);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(payment.getProviderPaymentId()).thenReturn("pay_xyz");
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(21L);
        when(payment.getBooking()).thenReturn(booking);
        Refund refund = spy(new Refund(payment, BigDecimal.valueOf(499), "late capture"));
        doReturn(5L).when(refund).getId();
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));
        when(razorpay.listRefundsForPayment("pay_xyz")).thenReturn(node("{\"items\":[]}"));
        when(razorpay.submitRefund("pay_xyz", 49900L)).thenThrow(new RuntimeException("timeout"));

        RefundResponse response = service().retry(5L, 1L);

        assertEquals("RECONCILIATION_REQUIRED", response.status());
    }

    @Test
    void retryIsRejectedWhileAnotherAttemptIsInFlight() {
        Payment payment = mock(Payment.class);
        Refund refund = new Refund(payment, BigDecimal.valueOf(499), "late capture");
        refund.startAttempt(java.time.Instant.now());
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));

        assertThrows(ConflictException.class, () -> service().retry(5L, 1L));

        verify(razorpay, never()).listRefundsForPayment(any());
        verify(razorpay, never()).submitRefund(any(), anyLong());
    }

    @Test
    void retryProceedsWhenTheEarlierClaimIsStale() {
        AppUser admin = mock(AppUser.class);
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        Payment payment = mock(Payment.class);
        when(payment.getId()).thenReturn(9L);
        when(payment.getProviderPaymentId()).thenReturn("pay_xyz");
        Booking booking = mock(Booking.class);
        when(booking.getId()).thenReturn(21L);
        when(payment.getBooking()).thenReturn(booking);
        Refund refund = spy(new Refund(payment, BigDecimal.valueOf(499), "late capture"));
        doReturn(5L).when(refund).getId();
        refund.startAttempt(
                java.time.Instant.now().minus(RefundServiceImpl.ATTEMPT_CLAIM_WINDOW).minusSeconds(1));
        when(refunds.findLockedById(5L)).thenReturn(Optional.of(refund));
        when(razorpay.listRefundsForPayment("pay_xyz")).thenReturn(node("{\"items\":[]}"));
        when(razorpay.submitRefund("pay_xyz", 49900L))
                .thenReturn(node("{\"id\":\"rfnd_3\",\"status\":\"processed\"}"));

        RefundResponse response = service().retry(5L, 1L);

        assertEquals("COMPLETED", response.status());
    }

    @Test
    void getThrowsWhenTheRefundDoesNotExist() {
        when(refunds.findById(5L)).thenReturn(Optional.empty());

        assertThrows(NotFoundException.class, () -> service().get(5L));
    }

    private static JsonNode node(String json) {
        try {
            return new ObjectMapper().readTree(json);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
