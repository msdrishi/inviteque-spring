package com.invitique.service;

import com.invitique.domain.model.CustomRsvpAccess;
import com.invitique.domain.model.Invite;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.CustomRsvpAccessRepository;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.domain.repository.TemplateRepository;
import com.invitique.dto.rsvp.RsvpSummaryResponse;
import com.invitique.security.JwtTokenProvider;
import com.invitique.security.RsvpPinTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The PIN is all that protects a couple's guest list, so its limits are pinned down here. */
class CustomRsvpServiceTest {

    private static final String SECRET = "unit-test-secret-unit-test-secret-1234";
    private static final String PIN = "482916";

    private final Map<String, CustomRsvpAccess> saved = new HashMap<>();
    private final InviteRepository invites = mock(InviteRepository.class);
    private final RsvpService rsvpService = mock(RsvpService.class);
    private final RsvpPinTokenProvider tokens = new RsvpPinTokenProvider(SECRET);
    private CustomRsvpService service;

    @BeforeEach
    void setUp() {
        CustomRsvpAccessRepository access = mock(CustomRsvpAccessRepository.class);
        when(access.save(any())).thenAnswer(i -> {
            CustomRsvpAccess a = i.getArgument(0);
            saved.put(a.getInvite().getCode(), a);
            return a;
        });
        when(access.findByCode(anyString())).thenAnswer(i -> Optional.ofNullable(saved.get(i.<String>getArgument(0))));
        when(access.findByCodeForUpdate(anyString())).thenAnswer(i -> Optional.ofNullable(saved.get(i.<String>getArgument(0))));
        TemplateRepository templates = mock(TemplateRepository.class);
        when(templates.existsById("pink-blossom")).thenReturn(true);
        when(rsvpService.getPublicRsvpSummary(anyString()))
                .thenReturn(RsvpSummaryResponse.builder().eventCounts(List.of()).build());
        service = new CustomRsvpService(access, invites, templates, rsvpService, new BCryptPasswordEncoder(4), tokens);
        service.create(new User(), request("KAJALADI"));
    }

    @Test
    void createsAPaidInviteOwnedByTheAdminWithAHashedPin() {
        CustomRsvpAccess access = saved.get("KAJALADI");
        Invite invite = access.getInvite();
        assertThat(invite.getStatus()).isEqualTo(Invite.InviteStatus.PAID);
        assertThat(invite.getHasRsvp()).isTrue();
        assertThat(invite.getUser()).isNotNull();
        assertThat(access.getPinHash()).startsWith("$2").doesNotContain(PIN);
        verify(rsvpService).syncEventsFromScheduleData(invite);
    }

    @Test
    void theRightPinOpensOnlyItsOwnDashboard() {
        service.create(new User(), request("OTHERTWO"));
        String pass = service.unlock("kajaladi", PIN);

        assertThat(service.getDashboard("KAJALADI", pass).getCoupleNames()).isEqualTo("Kajal & Aditya");
        assertStatus(() -> service.getDashboard("OTHERTWO", pass), HttpStatus.UNAUTHORIZED);
        assertStatus(() -> service.getDashboard("KAJALADI", null), HttpStatus.UNAUTHORIZED);
    }

    @Test
    void passesAndLoginsAreNotInterchangeable() {
        JwtTokenProvider logins = new JwtTokenProvider(SECRET, 60_000);
        String login = logins.generateToken(UUID.randomUUID(), "someone@example.com");

        assertThat(logins.validateToken(service.unlock("KAJALADI", PIN))).isFalse();
        assertStatus(() -> service.getDashboard("KAJALADI", login), HttpStatus.UNAUTHORIZED);
    }

    @Test
    void fiveWrongTriesLockEvenTheRightPinUntilTheTimeIsUp() {
        for (int i = 0; i < 4; i++) assertStatus(() -> service.unlock("KAJALADI", "111222"), HttpStatus.UNAUTHORIZED);
        assertStatus(() -> service.unlock("KAJALADI", "111222"), HttpStatus.TOO_MANY_REQUESTS);
        assertStatus(() -> service.unlock("KAJALADI", PIN), HttpStatus.TOO_MANY_REQUESTS);

        saved.get("KAJALADI").setLockedUntil(Instant.now().minusSeconds(1));
        assertThat(service.unlock("KAJALADI", PIN)).isNotBlank();
    }

    @Test
    void changingThePinSignsOutTheOldOne() {
        String oldPass = service.unlock("KAJALADI", PIN);
        service.changePin("KAJALADI", "735204");

        assertStatus(() -> service.getDashboard("KAJALADI", oldPass), HttpStatus.UNAUTHORIZED);
        assertStatus(() -> service.unlock("KAJALADI", PIN), HttpStatus.UNAUTHORIZED);
        assertThat(service.unlock("KAJALADI", "735204")).isNotBlank();
    }

    @Test
    void unknownCodesLookLikeAWrongPin() {
        assertStatus(() -> service.unlock("NOSUCH", PIN), HttpStatus.UNAUTHORIZED);
    }

    @Test
    void neverTakesOverAnExistingInvite() {
        when(invites.existsByCode("BOUGHT1")).thenReturn(true);
        assertStatus(() -> service.create(new User(), request("BOUGHT1")), HttpStatus.CONFLICT);
        assertStatus(() -> service.update("BOUGHT1", request("BOUGHT1")), HttpStatus.NOT_FOUND);
    }

    @Test
    void rejectsWeakPinsAndBadDetails() {
        for (String weak : List.of("111111", "121212", "123456", "987654", "12345", "abcdef")) {
            CustomRsvpService.SaveRequest r = request("NEWONE");
            r.setPin(weak);
            assertStatus(() -> service.create(new User(), r), HttpStatus.BAD_REQUEST);
        }
        CustomRsvpService.SaveRequest twice = request("NEWONE");
        twice.setEvents(List.of(event("Haldi"), event("haldi ")));
        assertStatus(() -> service.create(new User(), twice), HttpStatus.BAD_REQUEST);
        CustomRsvpService.SaveRequest link = request("NEWONE");
        link.setInvitePath("//evil.example");
        assertStatus(() -> service.create(new User(), link), HttpStatus.BAD_REQUEST);
    }

    private static CustomRsvpService.SaveRequest request(String code) {
        CustomRsvpService.SaveRequest r = new CustomRsvpService.SaveRequest();
        r.setCode(code);
        r.setTemplateId("pink-blossom");
        r.setBrideName("Kajal");
        r.setGroomName("Aditya");
        r.setInvitePath("/KajalAndAditya");
        r.setEvents(List.of(event("Haldi"), event("Barat")));
        r.setPin(PIN);
        return r;
    }

    private static CustomRsvpService.EventItem event(String name) {
        CustomRsvpService.EventItem e = new CustomRsvpService.EventItem();
        e.setName(name);
        return e;
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(status));
    }
}
