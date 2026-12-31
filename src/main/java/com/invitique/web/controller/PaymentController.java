package com.invitique.web.controller;

import com.invitique.domain.model.Coupon;
import com.invitique.domain.model.Invite;
import com.invitique.domain.model.PaymentOrder;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.CouponRepository;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.domain.repository.PaymentOrderRepository;
import com.invitique.dto.request.InviteRequest;
import com.invitique.service.InviteService;
import com.invitique.service.PaymentService;
import com.invitique.service.RazorpayGateway;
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

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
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

    @Value("${razorpay.enabled:false}")
    private boolean enabled;

    @Value("${razorpay.webhook-secret:}")
    private String webhookSecret;

    private final InviteRepository inviteRepository;
    private final InviteService inviteService;
    private final CouponRepository couponRepository;
    private final com.invitique.domain.repository.TemplateRepository templateRepository;
    private final PaymentOrderRepository orderRepository;
    private final PaymentService paymentService;
    private final RazorpayGateway razorpay;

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

        try {
            // An earlier attempt may have been paid without the browser reporting it: never charge twice.
            if (paymentService.syncInvite(invite)) {
                invite = inviteRepository.findById(invite.getId()).orElse(invite);
            }

            Quote quote = computeQuote(invite, Boolean.TRUE.equals(request.getWantsRsvp()), request.getCouponCode());
            if (quote.totalPaise <= 0) {
                // Nothing to charge (already paid, fully discounted, or nothing new to buy). Client completes via /verify.
                return ResponseEntity.ok(Map.of("enabled", true, "free", true, "amount", 0,
                        "alreadyPaid", invite.getStatus() == Invite.InviteStatus.PAID));
            }

            String orderId = openOrder(invite, quote);
            return ResponseEntity.ok(Map.of(
                    "enabled", true,
                    "orderId", orderId,
                    "amount", quote.totalPaise,
                    "keyId", razorpay.keyId(),
                    "currency", "INR",
                    "expiresInSeconds", PaymentService.PAY_WINDOW.toSeconds()
            ));
        } catch (Exception e) {
            log.error("Failed to create Razorpay order for invite {}", invite.getCode(), e);
            return ResponseEntity.internalServerError().body(Map.of("message", "Failed to initialize payment. Please try again."));
        }
    }

    /**
     * Reuses the open order when the purchase is the same. Razorpay accepts only one successful payment per order,
     * so retrying on the same one cannot charge the customer twice.
     */
    private String openOrder(Invite invite, Quote quote) throws com.razorpay.RazorpayException {
        Instant now = Instant.now();
        Instant expiresAt = now.plus(PaymentService.PAY_WINDOW);
        boolean rsvp = quote.rsvpPaise > 0;
        for (PaymentOrder open : orderRepository.findByInviteIdOrderByCreatedAtDesc(invite.getId())) {
            if (open.getStatus() == PaymentOrder.Status.CREATED && open.getAmountPaise() == quote.totalPaise
                    && open.isWantsRsvp() == rsvp && Objects.equals(open.getCouponCode(), quote.couponCode)
                    && open.getCreatedAt().isAfter(now.minus(Duration.ofDays(1)))) {
                orderRepository.extend(open.getOrderId(), expiresAt);
                return open.getOrderId();
            }
        }

        JSONObject notes = new JSONObject();
        notes.put("inviteCode", invite.getCode());
        notes.put("wantsRsvp", String.valueOf(rsvp));
        notes.put("templatePaise", String.valueOf(quote.templatePaise));
        notes.put("rsvpPaise", String.valueOf(quote.rsvpPaise));
        if (quote.couponCode != null) notes.put("couponCode", quote.couponCode);

        String orderId = razorpay.createOrder(quote.totalPaise, invite.getCode(), notes);
        orderRepository.save(PaymentOrder.builder().orderId(orderId).inviteId(invite.getId()).amountPaise(quote.totalPaise)
                .wantsRsvp(rsvp).couponCode(quote.couponCode).expiresAt(expiresAt).build());
        invite.setRazorpayOrderId(orderId);
        inviteRepository.save(invite);
        return orderId;
    }

    // ---------------------------------------------------------------------------------------------
    // Status: what the payment screen shows. Asks Razorpay, so it is right even when the browser lost the result.
    // ---------------------------------------------------------------------------------------------

    @GetMapping("/status")
    public ResponseEntity<?> status(@AuthenticationPrincipal User user, @RequestParam String code,
                                    @RequestParam(required = false) String orderId) {
        Optional<Invite> inviteOpt = findInvite(code);
        if (inviteOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Invite not found"));
        }
        Invite invite = inviteOpt.get();
        if (!isOwner(invite, user)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Unauthorized"));
        }

        List<PaymentOrder> orders = orderRepository.findByInviteIdOrderByCreatedAtDesc(invite.getId());
        PaymentOrder order = orders.stream().filter(o -> !notBlank(orderId) || o.getOrderId().equals(orderId)).findFirst().orElse(null);
        String wanted = order != null ? order.getOrderId() : invite.getRazorpayOrderId();
        boolean paid = order != null ? order.getStatus() == PaymentOrder.Status.PAID : invite.getStatus() == Invite.InviteStatus.PAID;

        PaymentService.Check check = null;
        boolean checked = true;
        if (!paid && enabled && notBlank(wanted)) {
            try {
                check = paymentService.syncOrder(wanted);
                // A payment made on another open order of this invite counts too.
                paid = check.paid() || (orders.size() > 1 && paymentService.syncInvite(invite));
            } catch (Exception e) {
                log.warn("Could not ask Razorpay about order {}: {}", wanted, e.getMessage());
                checked = false; // the page must say "still checking", never "not paid"
            }
        }

        Map<String, Object> body = new HashMap<>();
        body.put("state", paid ? "PAID" : notBlank(wanted) ? "PENDING" : "NONE");
        body.put("checked", checked);
        body.put("processing", check != null && check.processing());
        body.put("failure", check != null ? check.lastFailure() : null);
        body.put("templateId", invite.getTemplateId());
        body.put("code", invite.getCode());
        body.put("amount", order != null ? order.getAmountPaise() / 100.0 : null);
        body.put("secondsLeft", order != null ? Math.max(0, Duration.between(Instant.now(), order.getExpiresAt()).toSeconds()) : 0);
        return ResponseEntity.ok(body);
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
        invite = paymentService.lock(invite);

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
            // The order may be an earlier one than the invite remembers; apply() checks it was opened for this invite.
            try {
                if (!notBlank(request.getRazorpaySignature()) || !razorpay.isValidSignature(request.getRazorpayOrderId(),
                        request.getRazorpayPaymentId(), request.getRazorpaySignature())) {
                    return ResponseEntity.badRequest().body(Map.of("message", "Payment signature verification failed"));
                }
                RazorpayGateway.GatewayOrder order = razorpay.order(request.getRazorpayOrderId());
                RazorpayGateway.GatewayPayment payment = razorpay.payment(request.getRazorpayPaymentId());
                if (!Objects.equals(order.receipt(), invite.getCode())) {
                    return ResponseEntity.badRequest().body(Map.of("message", "Payment does not belong to this invitation"));
                }
                if (!paymentService.apply(saveContent(user, invite, request), order, payment, user)) {
                    return ResponseEntity.badRequest().body(Map.of("message", "Payment could not be confirmed with Razorpay"));
                }
                return ResponseEntity.ok(Map.of("success", true, "message", "Payment verified and saved successfully"));
            } catch (com.razorpay.RazorpayException e) {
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

        // ---- Apply: save content, then grant entitlements ----
        paymentService.grant(saveContent(user, invite, request), hadRsvpBefore || rsvpPurchased, paidPaise,
                null, null, couponToClaim, couponAlreadyClaimed, user);

        return ResponseEntity.ok(Map.of("success", true, "message", "Payment verified and saved successfully"));
    }

    /** Saves the design sent along with the payment, if any (the status in it is ignored by InviteService). */
    private Invite saveContent(User user, Invite invite, PaymentVerificationRequest request) {
        InviteRequest content = request.getInviteRequest();
        if (content == null) return invite;
        content.setStatus(null);
        content.setId(invite.getId().toString());
        content.setCode(invite.getCode());
        return inviteService.createOrUpdateInvite(user, content);
    }

    // ---------------------------------------------------------------------------------------------
    // Webhook (Razorpay -> server). Completes a purchase even if the customer closed the browser
    // before /verify ran. Configure in Razorpay Dashboard: event "order.paid", secret = RAZORPAY_WEBHOOK_SECRET.
    // ---------------------------------------------------------------------------------------------

    @PostMapping("/webhook")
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
            boolean recorded = paymentService.syncOrder(orderId).paid();
            return ResponseEntity.ok(Map.of("message", recorded ? "applied" : "not applicable"));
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
