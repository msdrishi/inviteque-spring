package com.invitique.service;

import com.invitique.domain.model.CustomRsvpAccess;
import com.invitique.domain.model.Invite;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.CustomRsvpAccessRepository;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.domain.repository.TemplateRepository;
import com.invitique.dto.rsvp.RsvpDetailResponse;
import com.invitique.dto.rsvp.RsvpSummaryResponse;
import com.invitique.security.RsvpPinTokenProvider;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * RSVP for fully customized invites: the admin owns the invite record and the couple opens their guest list
 * with a PIN. Guests submit through the normal RSVP endpoint, so replies land in the same tables as any other
 * invite. Only invites created here can be opened with a PIN.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CustomRsvpService {

    static final int MAX_WRONG_TRIES = 5;
    static final Duration LOCK_TIME = Duration.ofMinutes(15);
    private static final String WRONG_PIN = "That PIN is not correct. Please check it and try again.";

    private final CustomRsvpAccessRepository accessRepository;
    private final InviteRepository inviteRepository;
    private final TemplateRepository templateRepository;
    private final RsvpService rsvpService;
    private final PasswordEncoder passwordEncoder;
    private final RsvpPinTokenProvider tokenProvider;

    // ── Couple ──────────────────────────────────────────────────────────────

    /** Wrong tries must be saved even though the request ends in an error, hence noRollbackFor. */
    @Transactional(noRollbackFor = ResponseStatusException.class)
    public String unlock(String rawCode, String pin) {
        String code = normalize(rawCode);
        CustomRsvpAccess access = accessRepository.findByCodeForUpdate(code)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, WRONG_PIN));

        Instant now = Instant.now();
        if (access.getLockedUntil() != null && access.getLockedUntil().isAfter(now)) {
            throw locked(Duration.between(now, access.getLockedUntil()));
        }
        if (pin == null || !pin.matches("\\d{6}") || !passwordEncoder.matches(pin, access.getPinHash())) {
            int tries = access.getFailedAttempts() + 1;
            if (tries >= MAX_WRONG_TRIES) {
                access.setFailedAttempts(0);
                access.setLockedUntil(now.plus(LOCK_TIME));
                log.warn("RSVP dashboard {} locked after {} wrong PINs", code, tries);
                throw locked(LOCK_TIME);
            }
            access.setFailedAttempts(tries);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, WRONG_PIN);
        }
        access.setFailedAttempts(0);
        access.setLockedUntil(null);
        return tokenProvider.generate(code, access.getPinVersion());
    }

    @Transactional(readOnly = true)
    public DashboardResponse getDashboard(String rawCode, String token) {
        String code = normalize(rawCode);
        CustomRsvpAccess access = accessRepository.findByCode(code)
                .filter(a -> tokenProvider.isValid(token, code, a.getPinVersion()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Please enter your PIN again."));
        return DashboardResponse.builder()
                .coupleNames(coupleNames(access.getInvite()))
                .invitePath(access.getInvitePath())
                .open(isOpen(access.getInvite()))
                .utcOffset(OffsetDateTime.now().getOffset().getId())
                .events(rsvpService.getPublicRsvpSummary(code).getEventCounts())
                .rsvps(rsvpService.getPublicRsvps(code))
                .build();
    }

    // ── Admin ───────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<AdminResponse> list() {
        return accessRepository.findAllWithInvite().stream().map(this::toAdminResponse).toList();
    }

    @Transactional
    public AdminResponse create(User admin, SaveRequest request) {
        String code = normalize(request.getCode());
        if (!code.matches("[A-Z0-9]{4,10}")) {
            throw badRequest("The code must be 4 to 10 letters or numbers, with no spaces.");
        }
        if (inviteRepository.existsByCode(code) || inviteRepository.findBySlugIgnoreCase(code).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The code " + code + " is already used by another invite.");
        }
        if (request.getTemplateId() == null || !templateRepository.existsById(request.getTemplateId())) {
            throw badRequest("Please choose the template this invite is based on.");
        }
        requireStrongPin(request.getPin());

        Invite invite = Invite.builder()
                .user(admin)
                .code(code)
                .templateId(request.getTemplateId())
                .status(Invite.InviteStatus.PAID)
                .hasRsvp(true)
                // The order's price is tracked under Expense & Operations, so revenue is not counted twice.
                .amountPaid(0.0)
                .paidAt(LocalDateTime.now())
                .build();
        CustomRsvpAccess access = CustomRsvpAccess.builder()
                .invite(invite)
                .pinHash(passwordEncoder.encode(request.getPin()))
                .build();
        applyDetails(access, request);
        inviteRepository.save(invite);
        accessRepository.save(access);
        rsvpService.syncEventsFromScheduleData(invite);
        log.info("Custom RSVP created for {}", code);
        return toAdminResponse(access);
    }

    @Transactional
    public AdminResponse update(String code, SaveRequest request) {
        CustomRsvpAccess access = require(code);
        applyDetails(access, request);
        rsvpService.syncEventsFromScheduleData(access.getInvite());
        return toAdminResponse(access);
    }

    @Transactional
    public void changePin(String code, String pin) {
        requireStrongPin(pin);
        CustomRsvpAccess access = accessRepository.findByCodeForUpdate(normalize(code)).orElseThrow(this::notFound);
        access.setPinHash(passwordEncoder.encode(pin));
        access.setPinVersion(access.getPinVersion() + 1);
        access.setFailedAttempts(0);
        access.setLockedUntil(null);
        log.info("RSVP dashboard PIN changed for {}", normalize(code));
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private void applyDetails(CustomRsvpAccess access, SaveRequest request) {
        String bride = trim(request.getBrideName());
        String groom = trim(request.getGroomName());
        String path = trim(request.getInvitePath());
        if (bride.isEmpty() || groom.isEmpty()) throw badRequest("Please enter both names.");
        if (path.length() > 200 || !path.matches("(/[A-Za-z0-9_-]+)+")) {
            throw badRequest("The invite link must look like /KajalAndAditya.");
        }

        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (EventItem event : request.getEvents() == null ? List.<EventItem>of() : request.getEvents()) {
            String name = trim(event.getName());
            if (name.isEmpty()) throw badRequest("Every event needs a name.");
            // Guests' picks are matched to events by name.
            if (!names.add(name.toLowerCase())) throw badRequest("Two events are called \"" + name + "\". Please rename one.");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", name);
            item.put("date", trim(event.getDate()));
            item.put("time", trim(event.getTime()));
            items.add(item);
        }
        if (items.isEmpty()) throw badRequest("Please add at least one event.");

        boolean open = !Boolean.FALSE.equals(request.getOpen());
        Invite invite = access.getInvite();
        invite.setCoupleData(new HashMap<>(Map.of("brideName", bride, "groomName", groom)));
        invite.setScheduleData(new HashMap<>(Map.of("items", items, "showSchedule", true)));
        invite.setRsvpData(new HashMap<>(Map.of("hasRsvp", true, "isPaid", true, "enabled", open, "showRsvp", open)));
        access.setInvitePath(path);
    }

    private void requireStrongPin(String pin) {
        if (pin == null || !pin.matches("\\d{6}")) throw badRequest("The PIN must be 6 digits.");
        if (pin.chars().distinct().count() < 3 || "0123456789".contains(pin) || "9876543210".contains(pin)) {
            throw badRequest("That PIN is too easy to guess. Please choose another.");
        }
    }

    @SuppressWarnings("unchecked")
    private AdminResponse toAdminResponse(CustomRsvpAccess access) {
        Invite invite = access.getInvite();
        List<EventItem> events = ((List<Map<String, Object>>) invite.getScheduleData().get("items")).stream().map(item -> {
            EventItem event = new EventItem();
            event.setName((String) item.get("title"));
            event.setDate((String) item.get("date"));
            event.setTime((String) item.get("time"));
            return event;
        }).toList();
        return AdminResponse.builder()
                .code(invite.getCode())
                .templateId(invite.getTemplateId())
                .brideName((String) invite.getCoupleData().get("brideName"))
                .groomName((String) invite.getCoupleData().get("groomName"))
                .invitePath(access.getInvitePath())
                .events(events)
                .open(isOpen(invite))
                .replies(invite.getId() == null ? 0 : rsvpService.getPublicRsvpSummary(invite.getCode()).getTotalResponses())
                .build();
    }

    private CustomRsvpAccess require(String code) {
        return accessRepository.findByCode(normalize(code)).orElseThrow(this::notFound);
    }

    private static boolean isOpen(Invite invite) {
        return Boolean.TRUE.equals(invite.getRsvpData().get("showRsvp"));
    }

    private static String coupleNames(Invite invite) {
        return invite.getCoupleData().get("brideName") + " & " + invite.getCoupleData().get("groomName");
    }

    private static String normalize(String code) {
        return trim(code).toUpperCase(Locale.ROOT);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Custom RSVP not found");
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException locked(Duration left) {
        long minutes = Math.max(1, (left.toSeconds() + 59) / 60);
        return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many wrong tries. Please try again in " + minutes + (minutes == 1 ? " minute." : " minutes."));
    }

    // ── Request / response bodies ───────────────────────────────────────────

    @Data
    public static class SaveRequest {
        private String code;
        private String templateId;
        private String brideName;
        private String groomName;
        private String invitePath;
        private List<EventItem> events;
        private Boolean open;
        /** Only read when creating; changed later through its own endpoint. */
        private String pin;
    }

    @Data
    public static class EventItem {
        private String name;
        private String date;
        private String time;
    }

    @Data
    @Builder
    public static class AdminResponse {
        private String code;
        private String templateId;
        private String brideName;
        private String groomName;
        private String invitePath;
        private List<EventItem> events;
        private boolean open;
        private long replies;
    }

    @Data
    @Builder
    public static class DashboardResponse {
        private String coupleNames;
        private String invitePath;
        private boolean open;
        /** Reply times are stored in the server's own time zone, without saying which. */
        private String utcOffset;
        private List<RsvpSummaryResponse.EventCountDto> events;
        private List<RsvpDetailResponse> rsvps;
    }
}
