package com.invitique.service;

import com.razorpay.Entity;
import com.razorpay.Order;
import com.razorpay.Payment;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import com.razorpay.Utils;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/** The only place that talks to Razorpay. */
@Component
public class RazorpayGateway {

    @Value("${razorpay.key-id:}")
    private String keyId;

    @Value("${razorpay.key-secret:}")
    private String keySecret;

    @Value("${razorpay.enabled:false}")
    private boolean enabled;

    public record GatewayOrder(String id, long amount, String receipt, JSONObject notes) {}

    public record GatewayPayment(String id, String orderId, long amount, String status, String error) {
        public boolean isPaid() {
            return "captured".equals(status) || "authorized".equals(status);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String keyId() {
        return keyId;
    }

    public String createOrder(long amountPaise, String receipt, JSONObject notes) throws RazorpayException {
        JSONObject request = new JSONObject();
        request.put("amount", amountPaise);
        request.put("currency", "INR");
        request.put("receipt", receipt);
        request.put("notes", notes);
        return str(client().orders.create(request), "id");
    }

    public GatewayOrder order(String orderId) throws RazorpayException {
        Order order = client().orders.fetch(orderId);
        // Razorpay returns [] when notes are empty
        Object notes = order.has("notes") ? order.get("notes") : null;
        return new GatewayOrder(str(order, "id"), toLong(order.get("amount")), str(order, "receipt"),
                notes instanceof JSONObject json ? json : new JSONObject());
    }

    public GatewayPayment payment(String paymentId) throws RazorpayException {
        return toPayment(client().payments.fetch(paymentId));
    }

    public List<GatewayPayment> paymentsOf(String orderId) throws RazorpayException {
        return client().orders.fetchPayments(orderId).stream().map(RazorpayGateway::toPayment).toList();
    }

    public boolean isValidSignature(String orderId, String paymentId, String signature) throws RazorpayException {
        JSONObject options = new JSONObject();
        options.put("razorpay_order_id", orderId);
        options.put("razorpay_payment_id", paymentId);
        options.put("razorpay_signature", signature);
        return Utils.verifyPaymentSignature(options, keySecret);
    }

    private RazorpayClient client() throws RazorpayException {
        return new RazorpayClient(keyId, keySecret);
    }

    private static GatewayPayment toPayment(Payment payment) {
        return new GatewayPayment(str(payment, "id"), str(payment, "order_id"), toLong(payment.get("amount")),
                str(payment, "status"), str(payment, "error_description"));
    }

    /**
     * Razorpay's Entity.get is generic; String.valueOf(entity.get(..)) binds to valueOf(char[]) and throws
     * ClassCastException at runtime. Always read through Object.
     */
    private static String str(Entity entity, String key) {
        if (!entity.has(key)) return null;
        Object value = entity.get(key);
        return value == null || JSONObject.NULL.equals(value) ? null : value.toString();
    }

    private static long toLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
    }
}
