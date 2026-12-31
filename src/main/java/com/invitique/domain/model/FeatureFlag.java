package com.invitique.domain.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** An on/off switch for the V2 rollout. A flag without a row is off. */
@Entity
@Table(name = "feature_flags")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class FeatureFlag {

    @Id
    @Column(name = "flag_key", length = 100)
    private String key;

    @Column(nullable = false)
    private boolean enabled;

    /** First time customers could use this template in V2. Kept when the flag goes off, so drafts can be finished. */
    @Column(name = "released_at")
    private Instant releasedAt;

    @Builder.Default
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @Column(name = "updated_by")
    private String updatedBy;
}
