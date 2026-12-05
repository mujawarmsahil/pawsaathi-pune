package in.pawsaathi.pune.service;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;

@Component
public class RazorpayHttpClient implements RazorpayClient {
    private final RestClient http;
    private final String keyId;
    private final String keySecret;

    public RazorpayHttpClient(
            @Value("${app.razorpay.key-id:}") String keyId,
            @Value("${app.razorpay.key-secret:}") String keySecret) {
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.http = RestClient.builder().baseUrl("https://api.razorpay.com/v1").build();
    }

    @Override
    public JsonNode createOrder(
            long amountPaise, String currency, String receipt, Map<String, String> notes) {
        return http.post()
                .uri("/orders")
                .headers(headers -> headers.setBasicAuth(keyId, keySecret))
                .body(
                        Map.of(
                                "amount", amountPaise,
                                "currency", currency,
                                "receipt", receipt,
                                "notes", notes))
                .retrieve()
                .body(JsonNode.class);
    }

    @Override
    public JsonNode fetchPayment(String paymentId) {
        return http.get()
                .uri("/payments/{id}", paymentId)
                .headers(headers -> headers.setBasicAuth(keyId, keySecret))
                .retrieve()
                .body(JsonNode.class);
    }

    @Override
    public JsonNode submitRefund(String paymentId, long amountPaise) {
        return http.post()
                .uri("/payments/{id}/refund", paymentId)
                .headers(headers -> headers.setBasicAuth(keyId, keySecret))
                .body(Map.of("amount", amountPaise))
                .retrieve()
                .body(JsonNode.class);
    }

    @Override
    public JsonNode fetchRefundStatus(String refundId) {
        return http.get()
                .uri("/refunds/{id}", refundId)
                .headers(headers -> headers.setBasicAuth(keyId, keySecret))
                .retrieve()
                .body(JsonNode.class);
    }

    @Override
    public JsonNode listRefundsForPayment(String paymentId) {
        return http.get()
                .uri("/payments/{id}/refunds", paymentId)
                .headers(headers -> headers.setBasicAuth(keyId, keySecret))
                .retrieve()
                .body(JsonNode.class);
    }
}
