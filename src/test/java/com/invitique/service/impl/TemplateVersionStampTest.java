package com.invitique.service.impl;

import com.invitique.domain.model.Invite;
import com.invitique.domain.model.Role;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.CouponRepository;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.dto.request.InviteRequest;
import com.invitique.service.FeatureFlagService;
import com.invitique.service.RsvpService;
import com.invitique.service.TemplateVersions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The server decides which engine an invite uses, and a paid invite never changes engine. */
class TemplateVersionStampTest {

    private static final String CLASSIC = "southern-serenade";
    private static final String CHAPEL = "chapel-of-grace";

    private final InviteRepository invites = mock(InviteRepository.class);
    private final FeatureFlagService flags = mock(FeatureFlagService.class);
    private final InviteServiceImpl service =
            new InviteServiceImpl(invites, mock(CouponRepository.class), mock(RsvpService.class), flags);
    private User customer;
    private User admin;

    @BeforeEach
    void setUp() {
        customer = User.builder().id(UUID.randomUUID()).roles(Set.of()).build();
        admin = User.builder().id(UUID.randomUUID()).roles(Set.of(Role.ADMIN)).build();
        when(invites.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private InviteRequest classic(String templateId) {
        return InviteRequest.builder().templateId(templateId).invitationData(Map.of("showVenue", true)).build();
    }

    private InviteRequest v2(String templateId) {
        return InviteRequest.builder().templateId(templateId)
                .invitationData(Map.of("engine", "v2", "v2Document", Map.of("v", 1))).build();
    }

    private Invite stored(String templateId, Invite.InviteStatus status, Integer version, Map<String, Object> data) {
        Invite invite = Invite.builder().id(UUID.randomUUID()).code("ABC234").user(customer)
                .templateId(templateId).status(status).templateVersion(version).invitationData(data).build();
        when(invites.findByCode("ABC234")).thenReturn(Optional.of(invite));
        when(invites.findById(invite.getId())).thenReturn(Optional.of(invite));
        return invite;
    }

    private Invite save(User user, InviteRequest request) {
        return service.createOrUpdateInvite(user, request);
    }

    private Invite resave(InviteRequest request) {
        request.setCode("ABC234");
        return save(customer, request);
    }

    @Test
    void newClassicInviteIsVersionOne() {
        assertThat(save(customer, classic(CLASSIC)).getTemplateVersion()).isEqualTo(1);
    }

    @Test
    void v2OnlyTemplateIsAlwaysVersionTwoWithoutAnyFlag() {
        assertThat(save(customer, v2(CHAPEL)).getTemplateVersion()).isEqualTo(2);
        assertThat(save(customer, classic(CHAPEL)).getTemplateVersion()).isEqualTo(2);
        verifyNoInteractions(flags);
    }

    @Test
    void v2IsRefusedForATemplateThatWasNeverReleased() {
        assertThatThrownBy(() -> save(customer, v2(CLASSIC))).isInstanceOf(ResponseStatusException.class);
        verify(invites, never()).save(any());
    }

    @Test
    void v2IsAcceptedOnceReleased() {
        when(flags.isReleased(CLASSIC)).thenReturn(true);
        Invite saved = save(customer, v2(CLASSIC));
        assertThat(saved.getTemplateVersion()).isEqualTo(2);
        assertThat(saved.getInvitationData()).containsKey("v2Document");
    }

    @Test
    void adminCanTryATemplateBeforeRelease() {
        assertThat(save(admin, v2(CLASSIC)).getTemplateVersion()).isEqualTo(2);
    }

    @Test
    void v2DraftStaysV2AfterTheFlagGoesOff() {
        stored(CLASSIC, Invite.InviteStatus.DRAFT, 2, Map.of("engine", "v2"));
        assertThat(resave(v2(CLASSIC)).getTemplateVersion()).isEqualTo(2);
        assertThat(resave(classic(CLASSIC)).getTemplateVersion()).isEqualTo(2);
    }

    @Test
    void draftMovedToAnotherTemplateStartsAsClassic() {
        stored(CLASSIC, Invite.InviteStatus.DRAFT, 2, new HashMap<>(Map.of("engine", "v2")));
        Invite saved = resave(classic("midnight-waltz"));
        assertThat(saved.getTemplateVersion()).isEqualTo(1);
        assertThat(TemplateVersions.of(saved)).isEqualTo(1);
    }

    @Test
    void olderPaidClassicInviteCannotBeTurnedIntoV2() {
        when(flags.isReleased(CLASSIC)).thenReturn(true);
        stored(CLASSIC, Invite.InviteStatus.PAID, null, Map.of("showVenue", true));
        Invite saved = resave(v2(CLASSIC));
        assertThat(saved.getTemplateVersion()).isNull();
        assertThat(TemplateVersions.of(saved)).isEqualTo(1);
        assertThat(saved.getInvitationData()).containsOnlyKeys("showVenue");
    }

    @Test
    void olderPaidChapelInviteKeepsWorkingAndIsNotRewritten() {
        Invite invite = stored(CHAPEL, Invite.InviteStatus.PAID, null, Map.of("engine", "v2"));
        assertThat(TemplateVersions.of(invite)).isEqualTo(2);
        Invite saved = resave(v2(CHAPEL));
        assertThat(saved.getTemplateVersion()).isNull();
        assertThat(saved.getInvitationData()).containsKey("v2Document");
    }

    @Test
    void paidV2InviteStaysV2WhenUpdatedById() {
        Invite invite = stored(CLASSIC, Invite.InviteStatus.PAID, 2, Map.of("engine", "v2", "v2Document", Map.of()));
        Invite saved = service.updateInvite(customer, invite.getId(), classic(CLASSIC));
        assertThat(saved.getTemplateVersion()).isEqualTo(2);
        assertThat(saved.getInvitationData()).containsKey("v2Document");
    }

    @Test
    void inviteCreatedAsPaidByAnAdminIsStillStamped() {
        InviteRequest request = classic(CLASSIC);
        request.setStatus("PAID");
        assertThat(save(admin, request).getTemplateVersion()).isEqualTo(1);
    }
}
