package com.invitique.domain.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

/** PIN access to the RSVP dashboard of a fully customized invite, whose couple has no account. */
@Entity
@Table(name = "custom_rsvp_access")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class CustomRsvpAccess {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "invite_id", nullable = false, unique = true)
    private Invite invite;

    /** Path of the invite page, e.g. "/KajalAndAditya". */
    @Column(name = "invite_path", nullable = false, length = 200)
    private String invitePath;

    @Column(name = "pin_hash", nullable = false, length = 100)
    private String pinHash;

    /** Goes up with every PIN change, which signs out everyone who used the old PIN. */
    @Builder.Default
    @Column(name = "pin_version", nullable = false)
    private Integer pinVersion = 1;

    @Builder.Default
    @Column(name = "failed_attempts", nullable = false)
    private Integer failedAttempts = 0;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Builder.Default
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();
}
