package com.invitique.domain.repository;

import com.invitique.domain.model.Coupon;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface CouponRepository extends JpaRepository<Coupon, UUID> {
    Optional<Coupon> findByCodeIgnoreCase(String code);

    List<Coupon> findAllByOrderByCreatedAtDesc();

    /**
     * Atomically marks an available coupon as used. Returns 1 if this call claimed it,
     * 0 if it was already used (or does not exist) — prevents two buyers racing for one coupon.
     */
    @Modifying
    @Query("UPDATE Coupon c SET c.isAvailable = false, c.purchasedDate = :now, c.inviteId = :inviteId " +
           "WHERE LOWER(c.code) = LOWER(:code) AND c.isAvailable = true")
    int claimIfAvailable(@Param("code") String code, @Param("inviteId") UUID inviteId, @Param("now") LocalDateTime now);
}
