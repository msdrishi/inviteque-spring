package com.invitique.domain.repository;

import com.invitique.domain.model.Invite;
import com.invitique.domain.model.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface InviteRepository extends JpaRepository<Invite, UUID> {
    Optional<Invite> findByCode(String code);

    /** Row lock so a payment is never applied twice (browser verify and webhook racing). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Invite i where i.code = :code")
    Optional<Invite> findByCodeForUpdate(@Param("code") String code);
    Optional<Invite> findBySlug(String slug);
    Optional<Invite> findBySlugIgnoreCase(String slug);
    List<Invite> findByUser(User user);
    List<Invite> findByUserOrderByCreatedAtDesc(User user);
    boolean existsByCode(String code);
    boolean existsBySlug(String slug);
}
