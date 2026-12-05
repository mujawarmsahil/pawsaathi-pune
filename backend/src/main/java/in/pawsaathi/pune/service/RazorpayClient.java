package in.pawsaathi.pune.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

/**
 * Provider adapter boundary for Razorpay (contract C5). Keeping this as its own interface, rather
 * than inline HTTP calls in PaymentServiceImpl, lets payment-confirmation logic be tested without
 * a network dependency and gives later work (refund submission/status) one place to extend.
 */
public interface RazorpayClient {
    JsonNode createOrder(long amountPaise, String currency, String receipt, Map<String, String> notes);

    JsonNode fetchPayment(String paymentId);

    /** Submits a refund for a captured payment. Full refund only (minimal launch scope). */
    JsonNode submitRefund(String paymentId, long amountPaise);

    JsonNode fetchRefundStatus(String refundId);

    /**
     * Lists every refund the provider holds for a payment. Used to find out whether a refund
     * submission that timed out actually reached the provider before submitting another one.
     */
    JsonNode listRefundsForPayment(String paymentId);
}
