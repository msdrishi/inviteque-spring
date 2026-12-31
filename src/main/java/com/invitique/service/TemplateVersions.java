package com.invitique.service;

import com.invitique.domain.model.Invite;

import java.util.Set;

/** Works out which engine an invite uses. The frontend has the same rules in src/v2/core/versionResolver.js. */
public final class TemplateVersions {

    public static final int V1 = 1;
    public static final int V2 = 2;

    /** Templates that only exist in V2, so there is no classic version to fall back to. */
    private static final Set<String> V2_ONLY = Set.of("chapel-of-grace", "eternal-bloom");

    private TemplateVersions() {}

    public static boolean isV2Only(String templateId) {
        return templateId != null && V2_ONLY.contains(templateId.trim().toLowerCase());
    }

    public static int of(Invite invite) {
        if (isV2Only(invite.getTemplateId())) return V2;
        if (invite.getTemplateVersion() != null) return invite.getTemplateVersion();
        // Saved before versions were recorded.
        return invite.getInvitationData() != null && "v2".equals(invite.getInvitationData().get("engine")) ? V2 : V1;
    }
}
