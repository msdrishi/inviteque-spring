package com.invitique.web.controller;

import com.invitique.domain.model.Coupon;
import com.invitique.domain.model.Invite;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.CouponRepository;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.dto.request.InviteRequest;
import com.invitique.service.EmailService;
import com.invitique.service.InviteService;
import com.razorpay.Order;
import com.razorpay.Payment;
import com.razorpay.RazorpayClient;
import com.razorpay.Utils;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Razorpay checkout for v1 invites.
 *
 * Security rules (server is the only authority):
 *  - The amount is always computed here (template price from DB + RSVP add-on - server-validated coupon).
 *    Client-sent amounts / discount percentages / statuses are ignored.
 *  - A paid order must match the order id stored on the invite, carry a valid HMAC signature, and the
 *    payment fetched from Razorpay must be captured/authorized for exactly the order amount.
 *  - A zero-amount purchase is only accepted when the server-computed total is zero (100% coupon),
 *    and the coupon is claimed atomically.
 *  - Verification is idempotent: replaying the same payment id does nothing.
 */
@RestController
@RequestMapping("/api/payments")
@RequiredArgsConstructor
@Slf4j
public class PaymentController {

    private static final long RSVP_ADDON_PAISE = 500_00L;
    private static final long DEFAULT_TEMPLATE_PAISE = 2499_00L;
    private static final long FALLBACK_LOW_TIER_PAISE = 1999_00L;

    @Value("${razorpay.key-id:}")
    private String keyId;

    @Value("${razorpay.key-secret:}")
    private String keySecret;

    @Value("${razorpay.enabled:false}")
    private boolean enabled;

    @Value("${razorpay.webhook-secret:}")
    private String webhookSecret;

    private final InviteRepository inviteRepository;
    private final InviteService inviteService;
    private final CouponRepository couponRepository;
    private final EmailService emailService;
    private final com.invitique.domain.repository.TemplateRepository templateRepository;
    private final com.invitique.service.RsvpService rsvpService;

    // ---------------------------------------------------------------------------------------------
    // Order
    // ---------------------------------------------------------------------------------------------

    @PostMapping("/order")
    public ResponseEntity<?> createOrder(
            @AuthenticationPrincipal User user,
            @RequestBody OrderRequest request) {

        log.info("Payment order request for invite code: {}, enabled: {}", request.getCode(), enabled);

        if (!enabled) {
            return ResponseEntity.ok(Map.of("enabled", false));
        }

        Optional<Invite> inviteOpt = findInvite(request.getCode());
        if (inviteOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Invite not found"));
        }
        Invite invite = inviteOpt.get();
        if (!isOwner(invite, user)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Unauthorized"));
        }

        Quote quote = computeQuote(invite, Boolean.TRUE.equals(request.getWantsRsvp()), request.getCouponCode());

        if (quote.totalPaise <= 0) {
            // Nothing to charge (fully discounted, or nothing new to buy). Client completes via /verify.
            return ResponseEntity.ok(Map.of("enabled", true, "free", true, "amount", 0));
        }

        try {
            RazorpayClient razorpay = new RazorpayClient(keyId, keySecret);
            JSONObject notes = new JSONObject();
            notes.put("inviteCode", invite.getCode());
            notes.put("wantsRsvp", String.valueOf(quote.rsvpPaise > 0));
            notes.put("templatePaise", String.valueOf(quote.templatePaise));
            notes.put("rsvpPaise", String.valueOf(quote.rsvpPaise));
            if (quote.couponCode != null) notes.put("couponCode", quote.couponCode);

            JSONObject orderRequest = new JSONObject();
            orderRequest.put("amount", quote.totalPaise);
            orderRequest.put("currency", "INR");
            orderRequest.put("receipt", invite.getCode());
            orderRequest.put("notes", notes);

            Order order = razorpay.orders.create(orderRequest);
            String razorpayOrderId = order.get("id");

            invite.setRazorpayOrderId(razorpayOrderId);
            inviteRepository.save(invite);

            return ResponseEntity.ok(Map.of(
                    "enabled", true,
                    "orderId", razorpayOrderId,
                    "amount", quote.totalPaise,
                    "keyId", keyId,
                    "currency", "INR"
            ));
        } catch (Exception e) {
            log.error("Failed to create Razorpay order for invite {}", invite.getCode(), e);
            return ResponseEntity.internalServerError().body(Map.of("message", "Failed to initialize payment. Please try again."));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Verify
    // ---------------------------------------------------------------------------------------------

    @PostMapping("/verify")
    @Transactional
    public ResponseEntity<?> verifyPayment(
            @AuthenticationPrincipal User user,
            @RequestBody PaymentVerificationRequest request) {

        log.info("Payment verification for invite: {}, order: {}, payment: {}, enabled: {}",
                request.getInviteCode(), request.getRazorpayOrderId(), request.getRazorpayPaymentId(), enabled);

        Optional<Invite> inviteOpt = findInvite(request.getInviteCode());
        if (inviteOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Invite not found"));
        }
        Invite invite = inviteOpt.get();
        if (!isOwner(invite, user)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Unauthorized"));
        }
        // Lock the row until this transaction ends so the webhook cannot apply the same payment concurrently.
        invite = inviteRepository.findByCodeForUpdate(invite.getCode()).orElse(invite);

        boolean hasPaymentIds = notBlank(request.getRazorpayOrderId()) && notBlank(request.getRazorpayPaymentId());

        // Idempotency: this exact payment was already applied.
        if (hasPaymentIds && request.getRazorpayPaymentId().equals(invite.getRazorpayPaymentId())
                && invite.getStatus() == Invite.InviteStatus.PAID) {
            return ResponseEntity.ok(Map.of("success", true, "message", "Payment already verified"));
        }

        boolean hadRsvpBefore = Boolean.TRUE.equals(invite.getHasRsvp());
        long paidPaise;
        boolean rsvpPurchased;
        String couponToClaim;
        String couponAlreadyClaimed = null;

        if (!enabled) {
            // Local/dev mode only (RAZORPAY_ENABLED=false). Never leave this off in production.
            log.warn("Razorpay is DISABLED - marking invite {} as paid without payment (dev mode)", invite.getCode());
            Quote quote = computeQuote(invite, clientWantsRsvp(request), request.getCouponCode());
            paidPaise = quote.totalPaise;
            rsvpPurchased = quote.rsvpPaise > 0;
            couponToClaim = quote.couponCode;
        } else if (hasPaymentIds) {
            // ---- Paid path: verify against Razorpay, never against client values ----
            if (!request.getRazorpayOrderId().equals(invite.getRazorpayOrderId())) {
                log.warn("Order id mismatch for invite {}: request={}, stored={}",
                        invite.getCode(), request.getRazorpayOrderId(), invite.getRazorpayOrderId());
                return ResponseEntity.badRequest().body(Map.of("message", "Payment does not belong to this invitation"));
            }
            try {
                JSONObject options = new JSONObject();
                options.put("razorpay_order_id", request.getRazorpayOrderId());
                options.put("razorpay_payment_id", request.getRazorpayPaymentId());
                options.put("razorpay_signature", request.getRazorpaySignature());
                if (!notBlank(request.getRazorpaySignature()) || !Utils.verifyPaymentSignature(options, keySecret)) {
                    return ResponseEntity.badRequest().body(Map.of("message", "Payment signature verification failed"));
                }

                RazorpayClient razorpay = new RazorpayClient(keyId, keySecret);
                Order order = razorpay.orders.fetch(request.getRazorpayOrderId());
                Payment payment = razorpay.payments.fetch(request.getRazorpayPaymentId());

                long orderAmount = toLong(order.get("amount"));
                long paymentAmount = toLong(payment.get("amount"));
                String paymentStatus = str(payment, "status");
                String paymentOrderId = str(payment, "order_id");

                boolean statusOk = "captured".equals(paymentStatus) || "authorized".equals(paymentStatus);
                if (!statusOk || paymentAmount != orderAmount || !request.getRazorpayOrderId().equals(paymentOrderId)
                        || !Objects.equals(str(order, "receipt"), invite.getCode())) {
                    log.warn("Payment check failed for invite {}: status={}, paymentAmount={}, orderAmount={}, paymentOrder={}",
                            invite.getCode(), paymentStatus, paymentAmount, orderAmount, paymentOrderId);
                    return ResponseEntity.badRequest().body(Map.of("message", "Payment could not be confirmed with Razorpay"));
                }

                JSONObject notes = notesOf(order);
                paidPaise = orderAmount;
                rsvpPurchased = "true".equals(notes.optString("wantsRsvp"));
                couponToClaim = notes.has("couponCode") ? notes.optString("couponCode") : null;
            } catch (Exception e) {
                log.error("Failed to verify Razorpay payment for invite {}", invite.getCode(), e);
                return ResponseEntity.internalServerError().body(Map.of("message", "Payment verification error. Please contact support if you were charged."));
            }
        } else {
            // ---- Free path: only when the SERVER computes a zero total ----
            Quote quote = computeQuote(invite, clientWantsRsvp(request), request.getCouponCode());
            if (quote.totalPaise > 0) {
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of("message", "Payment is required for this purchase"));
            }
            paidPaise = 0;
            rsvpPurchased = quote.rsvpPaise > 0 || quote.rsvpCoveredByCoupon;
            couponToClaim = quote.couponCode;

            boolean buyingSomething = quote.templateCoveredByCoupon || quote.rsvpCoveredByCoupon;
            if (buyingSomething) {
                if (couponToClaim == null
                        || couponRepository.claimIfAvailable(couponToClaim, invite.getId(), LocalDateTime.now()) == 0) {
                    return ResponseEntity.badRequest().body(Map.of("message", "Coupon is invalid or already used"));
                }
                couponAlreadyClaimed = couponToClaim;
                couponToClaim = null;
            } else if (invite.getStatus() != Invite.InviteStatus.PAID) {
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of("message", "Payment is required for this purchase"));
            }
        }

        // ---- Apply: save content (status from client is ignored by InviteService), then grant entitlements ----
        Invite finalInvite = invite;
        if (request.getInviteRequest() != null) {
            InviteRequest content = request.getInviteRequest();
            content.setStatus(null);
            content.setId(invite.getId().toString());
            content.setCode(invite.getCode());
            finalInvite = inviteService.createOrUpdateInvite(user, content);
        }

        grantPurchase(finalInvite, hadRsvpBefore || rsvpPurchased, paidPaise,
                hasPaymentIds ? request.getRazorpayOrderId() : null,
                hasPaymentIds ? request.getRazorpayPaymentId() : null,
                couponToClaim, couponAlreadyClaimed, user);

        return ResponseEntity.ok(Map.of("success", true, "message", "Payment verified and saved successfully"));
    }

    /** Marks the invite paid and grants RSVP; shared by browser verification and the webhook. */
    private void grantPurchase(Invite finalInvite, boolean grantRsvp, long paidPaise, String orderId, String paymentId,
                               String couponToClaim, String couponAlreadyClaimed, User user) {
        finalInvite.setStatus(Invite.InviteStatus.PAID);
        finalInvite.setHasRsvp(grantRsvp);

        Map<String, Object> rData = finalInvite.getRsvpData() != null ? new HashMap<>(finalInvite.getRsvpData()) : new HashMap<>();
        rData.put("hasRsvp", grantRsvp);
        rData.put("isPaid", grantRsvp);
        rData.put("enabled", grantRsvp);
        finalInvite.setRsvpData(rData);

        Map<String, Object> iData = finalInvite.getInvitationData() != null ? new HashMap<>(finalInvite.getInvitationData()) : new HashMap<>();
        iData.put("hasRsvp", grantRsvp);
        iData.put("isRsvpPaid", grantRsvp);
        finalInvite.setInvitationData(iData);

        if (paymentId != null) {
            finalInvite.setRazorpayOrderId(orderId);
            finalInvite.setRazorpayPaymentId(paymentId);
        }
        double previouslyPaid = finalInvite.getAmountPaid() != null ? finalInvite.getAmountPaid() : 0.0;
        finalInvite.setAmountPaid(previouslyPaid + paidPaise / 100.0);
        finalInvite.setPaidAt(LocalDateTime.now());

        if (couponToClaim != null) {
            int claimed = couponRepository.claimIfAvailable(couponToClaim, finalInvite.getId(), LocalDateTime.now());
            if (claimed == 0) {
                // Customer already paid the discounted price; record it but flag for review.
                log.warn("Coupon {} was already used when payment for invite {} completed", couponToClaim, finalInvite.getCode());
            }
            finalInvite.setCouponCode(couponToClaim);
        } else if (couponAlreadyClaimed != null) {
            finalInvite.setCouponCode(couponAlreadyClaimed);
        }

        inviteRepository.save(finalInvite);

        try {
            rsvpService.syncEventsFromScheduleData(finalInvite);
        } catch (Exception syncEx) {
            log.warn("Failed to sync RSVP events upon payment", syncEx);
        }

        try {
            emailService.sendOrderNotification(finalInvite, user != null ? user : finalInvite.getUser());
        } catch (Exception mailEx) {
            log.error("Email notification sending failed", mailEx);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Webhook (Razorpay -> server). Completes a purchase even if the customer closed the browser
    // before /verify ran. Configure in Razorpay Dashboard: event "order.paid", secret = RAZORPAY_WEBHOOK_SECRET.
    // ---------------------------------------------------------------------------------------------

    @PostMapping("/webhook")
    @Transactional
    public ResponseEntity<?> webhook(@RequestBody String body,
                                     @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature) {
        if (!enabled || !notBlank(webhookSecret)) {
            log.warn("Razorpay webhook received but RAZORPAY_WEBHOOK_SECRET is not configured - ignored");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", "Webhook not configured"));
        }
        try {
            if (!notBlank(signature) || !Utils.verifyWebhookSignature(body, signature, webhookSecret)) {
                log.warn("Razorpay webhook with invalid signature rejected");
                return ResponseEntity.badRequest().body(Map.of("message", "Invalid signature"));
            }
        } catch (Exception e) {
            log.warn("Razorpay webhook signature check failed", e);
            return ResponseEntity.badRequest().body(Map.of("message", "Invalid signature"));
        }

        try {
            JSONObject event = new JSONObject(body);
            String type = event.optString("event");
            if (!"order.paid".equals(type) && !"payment.captured".equals(type)) {
                return ResponseEntity.ok(Map.of("message", "ignored"));
            }
            JSONObject payload = event.optJSONObject("payload");
            JSONObject paymentEntity = payload != null && payload.optJSONObject("payment") != null
                    ? payload.getJSONObject("payment").optJSONObject("entity") : null;
            if (paymentEntity == null) return ResponseEntity.ok(Map.of("message", "ignored"));
            String paymentId = paymentEntity.optString("id");
            String orderId = paymentEntity.optString("order_id");
            if (!notBlank(paymentId) || !notBlank(orderId)) return ResponseEntity.ok(Map.of("message", "ignored"));

            // Re-read from Razorpay: the webhook body is only a trigger, never the source of truth.
            RazorpayClient razorpay = new RazorpayClient(keyId, keySecret);
            Order order = razorpay.orders.fetch(orderId);
            Payment payment = razorpay.payments.fetch(paymentId);
            long orderAmount = toLong(order.get("amount"));
            long paymentAmount = toLong(payment.get("amount"));
            String status = str(payment, "status");
            String receipt = str(order, "receipt");
            if (!"captured".equals(status) || paymentAmount != orderAmount
                    || !orderId.equals(str(payment, "order_id"))) {
                log.warn("Webhook payment {} not applied: status={}, amount={}/{}", paymentId, status, paymentAmount, orderAmount);
                return ResponseEntity.ok(Map.of("message", "not applicable"));
            }

            Optional<Invite> inviteOpt = inviteRepository.findByCodeForUpdate(receipt);
            if (inviteOpt.isEmpty()) {
                log.warn("Webhook payment {} has unknown receipt {}", paymentId, receipt);
                return ResponseEntity.ok(Map.of("message", "unknown invite"));
            }
            Invite invite = inviteOpt.get();
            if (paymentId.equals(invite.getRazorpayPaymentId()) && invite.getStatus() == Invite.InviteStatus.PAID) {
                return ResponseEntity.ok(Map.of("message", "already applied"));
            }

            JSONObject notes = notesOf(order);
            boolean rsvpPurchased = "true".equals(notes.optString("wantsRsvp"));
            String couponToClaim = notes.has("couponCode") ? notes.optString("couponCode") : null;
            boolean hadRsvpBefore = Boolean.TRUE.equals(invite.getHasRsvp());

            log.info("Webhook applying payment {} to invite {} (amount {} paise)", paymentId, invite.getCode(), orderAmount);
            grantPurchase(invite, hadRsvpBefore || rsvpPurchased, orderAmount, orderId, paymentId, couponToClaim, null, null);
            return ResponseEntity.ok(Map.of("message", "applied"));
        } catch (Exception e) {
            log.error("Razorpay webhook processing failed", e);
            // Non-2xx makes Razorpay retry later.
            return ResponseEntity.internalServerError().body(Map.of("message", "retry"));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Pricing (single source of truth)
    // ---------------------------------------------------------------------------------------------

    private Quote computeQuote(Invite invite, boolean wantsRsvp, String couponCode) {
        boolean templatePaid = invite.getStatus() == Invite.InviteStatus.PAID;
        boolean alreadyHasRsvp = Boolean.TRUE.equals(invite.getHasRsvp());

        long templatePaise = templatePaid ? 0 : resolveBasePricePaise(invite.getTemplateId());
        long rsvpPaise = (wantsRsvp && !alreadyHasRsvp) ? RSVP_ADDON_PAISE : 0;
        long base = templatePaise + rsvpPaise;

        Quote q = new Quote();
        q.templatePaise = templatePaise;
        q.rsvpPaise = rsvpPaise;
        q.totalPaise = base;

        if (notBlank(couponCode) && base > 0) {
            Optional<Coupon> couponOpt = couponRepository.findByCodeIgnoreCase(couponCode.trim());
            if (couponOpt.isPresent() && couponOpt.get().isAvailable()) {
                int pct = Math.max(0, Math.min(100, couponOpt.get().getDiscountPercentage()));
                long discount = Math.round(base * pct / 100.0);
                q.totalPaise = Math.max(0, base - discount);
                q.couponCode = couponOpt.get().getCode();
                if (q.totalPaise == 0) {
                    q.templateCoveredByCoupon = templatePaise > 0;
                    q.rsvpCoveredByCoupon = rsvpPaise > 0;
                    q.rsvpPaise = 0; // covered; tracked via rsvpCoveredByCoupon
                }
            }
        }
        return q;
    }

    private long resolveBasePricePaise(String templateId) {
        if (templateId == null || templateId.trim().isEmpty()) {
            return DEFAULT_TEMPLATE_PAISE;
        }
        String tid = templateId.trim().toLowerCase();

        Optional<com.invitique.domain.model.Template> tmplOpt = templateRepository.findByIdIgnoreCase(tid);
        if (tmplOpt.isPresent() && tmplOpt.get().getPrice() != null && tmplOpt.get().getPrice() > 0) {
            return tmplOpt.get().getPrice();
        }

        // Legacy catalog fallback for template ids that have no DB row.
        switch (tid) {
            case "aura-of-elegance": case "template-1": case "twilight-serenade": case "template-2":
            case "sunflower-fields": case "sunflowerfields": case "template-3": case "blossom-whisper":
            case "everlastingvows": case "everlasting-vows": case "template-4": case "modernhearth":
            case "modern-hearth": case "enchanted-forest": case "template-8": case "modern-muse":
            case "template-10": case "earthy-whispers": case "template-11": case "coastal-serenity":
            case "template-12": case "template-5": case "celestial-union": case "template-6":
            case "infinite-journey": case "template-7": case "template-9": case "house-warming-1":
            case "house-warming-2": case "house-warming-3": case "royal-palace":
                return FALLBACK_LOW_TIER_PAISE;
            default:
                return DEFAULT_TEMPLATE_PAISE;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private Optional<Invite> findInvite(String code) {
        if (!notBlank(code)) return Optional.empty();
        Optional<Invite> byCode = inviteRepository.findByCode(code.trim());
        return byCode.isPresent() ? byCode : inviteRepository.findByCode(code.trim().toUpperCase());
    }

    private static boolean isOwner(Invite invite, User user) {
        return user != null && invite.getUser() != null && invite.getUser().getId().equals(user.getId());
    }

    private static boolean clientWantsRsvp(PaymentVerificationRequest request) {
        if (request.getWantsRsvp() != null) return request.getWantsRsvp();
        InviteRequest ir = request.getInviteRequest();
        if (ir == null) return false;
        return Boolean.TRUE.equals(ir.getHasRsvp())
                || (ir.getRsvpData() != null && Boolean.TRUE.equals(ir.getRsvpData().get("enabled")));
    }

    private static JSONObject notesOf(Order order) {
        try {
            Object notes = order.get("notes");
            if (notes instanceof JSONObject) return (JSONObject) notes;
        } catch (Exception ignored) {
            // Razorpay returns [] when notes are empty
        }
        return new JSONObject();
    }

    /**
     * Razorpay's Entity.get is generic; String.valueOf(entity.get(..)) binds to valueOf(char[]) and throws
     * ClassCastException at runtime. Always read through Object.
     */
    private static String str(com.razorpay.Entity entity, String key) {
        Object value = entity.get(key);
        return value == null ? null : value.toString();
    }

    private static long toLong(Object value) {
        if (value instanceof Number) return ((Number) value).longValue();
        return Long.parseLong(String.valueOf(value));
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static class Quote {
        long templatePaise;
        long rsvpPaise;
        long totalPaise;
        String couponCode;
        boolean templateCoveredByCoupon;
        boolean rsvpCoveredByCoupon;
    }

    @Data
    public static class OrderRequest {
        private String code;
        /** Ignored - kept so older clients still deserialize. Discounts come only from a server-validated coupon. */
        private Integer discountPercentage;
        /** Ignored - kept so older clients still deserialize. */
        private Double amount;
        private Boolean wantsRsvp;
        private String couponCode;
    }

    @Data
    public static class PaymentVerificationRequest {
        private String inviteCode;
        private String razorpayOrderId;
        private String razorpayPaymentId;
        private String razorpaySignature;
        /** Ignored - the paid amount is read from Razorpay. */
        private Double amountPaid;
        private Boolean wantsRsvp;
        private String couponCode;
        private InviteRequest inviteRequest;
    }
}
