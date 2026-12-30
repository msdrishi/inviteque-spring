package com.invitique.domain.repository;

import com.invitique.domain.model.CustomRsvpAccess;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CustomRsvpAccessRepository extends JpaRepository<CustomRsvpAccess, UUID> {

    @Query("select a from CustomRsvpAccess a join fetch a.invite i where i.code = :code")
    Optional<CustomRsvpAccess> findByCode(@Param("code") String code);

    /** Row lock so parallel guesses cannot slip past the wrong-try limit. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from CustomRsvpAccess a where a.invite.code = :code")
    Optional<CustomRsvpAccess> findByCodeForUpdate(@Param("code") String code);

    @Query("select a from CustomRsvpAccess a join fetch a.invite order by a.createdAt desc")
    List<CustomRsvpAccess> findAllWithInvite();
}
