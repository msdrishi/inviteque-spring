package com.invitique.domain.repository;

import com.invitique.domain.model.PaymentOrder;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface PaymentOrderRepository extends JpaRepository<PaymentOrder, String> {

    List<PaymentOrder> findByInviteIdOrderByCreatedAtDesc(UUID inviteId);

    /** Open orders worth asking Razorpay about: often while fresh, then now and then until {@code oldest}. */
    @Query("select o from PaymentOrder o where o.status = com.invitique.domain.model.PaymentOrder$Status.CREATED "
            + "and o.expiresAt > :oldest and (o.lastCheckedAt is null or o.expiresAt > :fresh or o.lastCheckedAt < :recheck) "
            + "order by o.lastCheckedAt asc nulls first")
    List<PaymentOrder> findDueForCheck(@Param("oldest") Instant oldest, @Param("fresh") Instant fresh,
                                       @Param("recheck") Instant recheck, Pageable page);

    // Single-column updates, so a stale copy can never turn a PAID order back into an open one.
    @Modifying
    @Transactional
    @Query("update PaymentOrder o set o.lastCheckedAt = :at where o.orderId = :id")
    void markChecked(@Param("id") String id, @Param("at") Instant at);

    @Modifying
    @Transactional
    @Query("update PaymentOrder o set o.expiresAt = :at where o.orderId = :id")
    void extend(@Param("id") String id, @Param("at") Instant at);
}
