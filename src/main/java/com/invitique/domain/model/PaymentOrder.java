package com.invitique.domain.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/** One Razorpay order opened for an invite. PAID means its payment has been applied to the invite. */
@Entity
@Table(name = "payment_orders")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PaymentOrder {

    @Id
    @Column(name = "order_id", length = 64)
    private String orderId;

    @Column(name = "invite_id", nullable = false)
    private UUID inviteId;

    @Column(name = "amount_paise", nullable = false)
    private long amountPaise;

    @Column(name = "wants_rsvp", nullable = false)
    private boolean wantsRsvp;

    @Column(name = "coupon_code")
    private String couponCode;

    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Status status = Status.CREATED;

    @Column(name = "payment_id", length = 64)
    private String paymentId;

    @Builder.Default
    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    /** End of the time shown to the customer. A payment that arrives later is still accepted. */
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "last_checked_at")
    private Instant lastCheckedAt;

    @Column(name = "paid_at")
    private Instant paidAt;

    public enum Status { CREATED, PAID }
}
