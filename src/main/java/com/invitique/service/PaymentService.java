package com.invitique.service;

import com.invitique.domain.model.Invite;
import com.invitique.domain.model.PaymentOrder;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.CouponRepository;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.domain.repository.PaymentOrderRepository;
import com.invitique.service.RazorpayGateway.GatewayOrder;
import com.invitique.service.RazorpayGateway.GatewayPayment;
import com.razorpay.RazorpayException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.Hibernate;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Records Razorpay payments on invites. A payment can be reported by the browser, by the status page, by the
 * webhook or by the background check, in any order and more than once; each one is applied exactly once.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentService {

    /** Time the customer is given on the payment screen. */
    public static final Duration PAY_WINDOW = Duration.ofMinutes(15);

    private final InviteRepository inviteRepository;
    private final PaymentOrderRepository orderRepository;
    private final CouponRepository couponRepository;
    private final RazorpayGateway razorpay;
    private final RsvpService rsvpService;
    private final EmailService emailService;
    private final EntityManager entityManager;
    private final TransactionTemplate tx;

    /** What Razorpay says about an order right now. {@code lastFailure} is set when only failed attempts exist. */
    public record Check(boolean paid, boolean processing, String lastFailure) {
        static final Check NOTHING = new Check(false, false, null);
    }

    /** Locks the invite until the transaction ends and re-reads it, so two reports never both apply. */
    public Invite lock(Invite invite) {
        Invite managed = entityManager.contains(invite) ? invite : entityManager.find(Invite.class, invite.getId());
        entityManager.refresh(managed, LockModeType.PESSIMISTIC_WRITE);
        return managed;
    }

    /** Orders that may hold a payment we have not recorded, newest first. */
    private List<String> openOrderIds(Invite invite) {
        List<PaymentOrder> rows = orderRepository.findByInviteIdOrderByCreatedAtDesc(invite.getId());
        List<String> ids = new ArrayList<>(rows.stream()
                .filter(o -> o.getStatus() == PaymentOrder.Status.CREATED).map(PaymentOrder::getOrderId).toList());
        // An order opened before payment_orders existed is only remembered on the invite.
        String last = invite.getRazorpayOrderId();
        if (last != null && !last.isBlank() && invite.getRazorpayPaymentId() == null
                && rows.stream().noneMatch(o -> o.getOrderId().equals(last))) {
            ids.add(last);
        }
        return ids;
    }

    /** Asks Razorpay about every open order of this invite and records any payment found. True if one was. */
    public boolean syncInvite(Invite invite) throws RazorpayException {
        boolean paid = false;
        for (String orderId : openOrderIds(invite)) {
            paid |= syncOrder(orderId).paid();
        }
        return paid;
    }

    public Check syncOrder(String orderId) throws RazorpayException {
        List<GatewayPayment> payments = razorpay.paymentsOf(orderId);
        orderRepository.markChecked(orderId, Instant.now());
        if (payments.isEmpty()) return Check.NOTHING;

        Optional<GatewayPayment> paid = payments.stream().filter(GatewayPayment::isPaid).findFirst();
        if (paid.isPresent()) {
            GatewayOrder order = razorpay.order(orderId);
            boolean applied = Boolean.TRUE.equals(tx.execute(s -> inviteRepository.findByCode(order.receipt())
                    .map(found -> apply(lock(found), order, paid.get(), null)).orElse(false)));
            return new Check(applied, false, null);
        }
        boolean processing = payments.stream().anyMatch(p -> "created".equals(p.status()));
        String failure = payments.stream().filter(p -> "failed".equals(p.status())).findFirst()
                .map(p -> p.error() == null ? "The payment did not go through." : p.error()).orElse(null);
        return new Check(false, processing, processing ? null : failure);
    }

    /**
     * Applies a payment read from Razorpay to an invite locked with {@link #lock}. Returns true when the payment
     * is recorded, now or earlier; false when it is not a full payment of an order for this invite.
     */
    public boolean apply(Invite invite, GatewayOrder order, GatewayPayment payment, User user) {
        if (!payment.isPaid() || payment.amount() != order.amount() || !order.id().equals(payment.orderId())
                || !invite.getCode().equals(order.receipt())) {
            log.warn("Payment {} not applied to invite {}: status={}, amount={}/{}, order={}/{}", payment.id(), invite.getCode(),
                    payment.status(), payment.amount(), order.amount(), payment.orderId(), order.id());
            return false;
        }

        PaymentOrder row = orderRepository.findById(order.id()).orElse(null);
        if (row != null) entityManager.refresh(row);
        if (row != null && row.getStatus() == PaymentOrder.Status.PAID) return true;

        boolean rsvpPurchased = "true".equals(order.notes().optString("wantsRsvp"));
        String coupon = order.notes().has("couponCode") ? order.notes().optString("couponCode") : null;
        if (row == null) {
            row = PaymentOrder.builder().orderId(order.id()).inviteId(invite.getId()).amountPaise(order.amount())
                    .wantsRsvp(rsvpPurchased).couponCode(coupon).expiresAt(Instant.now()).build();
        }
        row.setStatus(PaymentOrder.Status.PAID);
        row.setPaymentId(payment.id());
        row.setPaidAt(Instant.now());
        orderRepository.save(row);

        // Recorded before payment_orders existed.
        if (payment.id().equals(invite.getRazorpayPaymentId()) && invite.getStatus() == Invite.InviteStatus.PAID) return true;

        if (invite.getStatus() == Invite.InviteStatus.PAID && order.notes().optLong("templatePaise") > 0) {
            log.error("Invite {} was paid for twice: payment {} arrived after {}. Check whether to refund.",
                    invite.getCode(), payment.id(), invite.getRazorpayPaymentId());
        }
        log.info("Applying payment {} to invite {} ({} paise)", payment.id(), invite.getCode(), order.amount());
        grant(invite, Boolean.TRUE.equals(invite.getHasRsvp()) || rsvpPurchased, order.amount(), order.id(), payment.id(),
                coupon, null, user);
        return true;
    }

    /** Marks the invite paid and grants RSVP. */
    public void grant(Invite invite, boolean grantRsvp, long paidPaise, String orderId, String paymentId,
                      String couponToClaim, String couponAlreadyClaimed, User user) {
        invite.setStatus(Invite.InviteStatus.PAID);
        invite.setHasRsvp(grantRsvp);

        Map<String, Object> rData = invite.getRsvpData() != null ? new HashMap<>(invite.getRsvpData()) : new HashMap<>();
        rData.put("hasRsvp", grantRsvp);
        rData.put("isPaid", grantRsvp);
        rData.put("enabled", grantRsvp);
        invite.setRsvpData(rData);

        Map<String, Object> iData = invite.getInvitationData() != null ? new HashMap<>(invite.getInvitationData()) : new HashMap<>();
        iData.put("hasRsvp", grantRsvp);
        iData.put("isRsvpPaid", grantRsvp);
        invite.setInvitationData(iData);

        if (paymentId != null) {
            invite.setRazorpayOrderId(orderId);
            invite.setRazorpayPaymentId(paymentId);
        }
        double previouslyPaid = invite.getAmountPaid() != null ? invite.getAmountPaid() : 0.0;
        invite.setAmountPaid(previouslyPaid + paidPaise / 100.0);
        invite.setPaidAt(LocalDateTime.now());

        if (couponToClaim != null) {
            if (couponRepository.claimIfAvailable(couponToClaim, invite.getId(), LocalDateTime.now()) == 0) {
                // Customer already paid the discounted price; record it but flag for review.
                log.warn("Coupon {} was already used when payment for invite {} completed", couponToClaim, invite.getCode());
            }
            invite.setCouponCode(couponToClaim);
        } else if (couponAlreadyClaimed != null) {
            invite.setCouponCode(couponAlreadyClaimed);
        }

        inviteRepository.save(invite);

        try {
            rsvpService.syncEventsFromScheduleData(invite);
        } catch (Exception syncEx) {
            log.warn("Failed to sync RSVP events upon payment", syncEx);
        }
        notifyAdminAfterCommit(invite, user != null ? user : invite.getUser());
    }

    /** The mail server can be slow or down; the customer's confirmation must not wait for it. */
    private void notifyAdminAfterCommit(Invite invite, User buyer) {
        Hibernate.initialize(buyer);
        Runnable send = () -> CompletableFuture.runAsync(() -> emailService.sendOrderNotification(invite, buyer));
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            send.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send.run();
            }
        });
    }

    /** Catches payments whose browser never came back: UPI app opened, tab closed, network lost. */
    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    public void checkOpenOrders() {
        if (!razorpay.isEnabled()) return;
        Instant now = Instant.now();
        List<PaymentOrder> due = orderRepository.findDueForCheck(now.minus(Duration.ofDays(3)), now.minus(Duration.ofHours(1)),
                now.minus(Duration.ofMinutes(30)), PageRequest.of(0, 50));
        for (PaymentOrder order : due) {
            try {
                if (syncOrder(order.getOrderId()).paid()) {
                    log.info("Background check recorded the payment of order {}", order.getOrderId());
                }
            } catch (Exception e) {
                log.warn("Could not check order {}: {}", order.getOrderId(), e.getMessage());
            }
        }
    }
}
