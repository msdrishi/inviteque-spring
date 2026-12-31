package com.invitique.service.impl;

import com.invitique.domain.model.Invite;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.domain.repository.CouponRepository;
import com.invitique.dto.request.InviteRequest;
import com.invitique.service.InviteService;
import com.invitique.service.TemplateVersions;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class InviteServiceImpl implements InviteService {

    private final InviteRepository inviteRepository;
    private final CouponRepository couponRepository;
    private final com.invitique.service.RsvpService rsvpService;
    private final com.invitique.service.FeatureFlagService featureFlagService;
    private static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private final Random random = new Random();

    @Override
    @Transactional
    public Invite createOrUpdateInvite(User user, InviteRequest request) {
        Invite invite = null;

        // Priority 1: Look up by id if provided (most specific for updates)
        if (request.getId() != null && !request.getId().isBlank()) {
            try {
                UUID id = UUID.fromString(request.getId());
                Optional<Invite> byId = inviteRepository.findById(id);
                if (byId.isPresent()) {
                    invite = byId.get();
                    if (!invite.getUser().getId().equals(user.getId())) {
                        throw new RuntimeException("Unauthorized to update this invite");
                    }
                }
            } catch (IllegalArgumentException ignored) {}
        }

        // Priority 2: Look up by code
        if (invite == null && request.getCode() != null && !request.getCode().isBlank()) {
            Optional<Invite> byCode = inviteRepository.findByCode(request.getCode().toUpperCase());
            if (byCode.isPresent()) {
                invite = byCode.get();
                if (!invite.getUser().getId().equals(user.getId())) {
                    throw new RuntimeException("Unauthorized to update this invite");
                }
            }
        }

        // Priority 3: Look up by slug (human-readable, e.g. "Pavitra-Sri")
        if (invite == null && request.getSlug() != null && !request.getSlug().isBlank()) {
            Optional<Invite> bySlug = inviteRepository.findBySlugIgnoreCase(request.getSlug());
            if (bySlug.isPresent()) {
                invite = bySlug.get();
                if (!invite.getUser().getId().equals(user.getId())) {
                    throw new RuntimeException("Unauthorized to update this invite");
                }
            }
        }

        // Priority 4: Fallback - Create new invite
        if (invite == null) {
            invite = new Invite();
            invite.setUser(user);
            invite.setCode(generateUniqueCode());
            if (request.getSlug() != null && !request.getSlug().isBlank()) {
                invite.setSlug(request.getSlug());
            }
        }

        boolean wasPaid = invite.getStatus() == Invite.InviteStatus.PAID;
        String previousTemplateId = invite.getTemplateId();

        // Payment status is owned by the server (PaymentController / admin). Regular users can never
        // set it from the request body; only admins may (used by admin custom-invite provisioning).
        applyStatusIfAdmin(user, invite, request);
        if (invite.getStatus() == null) {
            invite.setStatus(Invite.InviteStatus.DRAFT);
        }

        applyTemplateId(user, invite, request.getTemplateId());
        applyTemplateVersion(user, invite, request, wasPaid, previousTemplateId);

        applyFlatFields(invite, request);

        stripEntitlementFlags(user, request);
        if (request.getInvitationData() != null) invite.setInvitationData(mergeMap(invite.getInvitationData(), request.getInvitationData()));
        if (request.getEventData() != null) invite.setEventData(mergeMap(invite.getEventData(), request.getEventData()));
        if (request.getRsvpData() != null) invite.setRsvpData(mergeMap(invite.getRsvpData(), request.getRsvpData()));
        // couponCode is recorded only by PaymentController after a server-validated purchase.

        Invite savedInvite = inviteRepository.save(invite);

        if (savedInvite.getScheduleData() != null) {
            try {
                rsvpService.syncEventsFromScheduleData(savedInvite);
            } catch (Exception syncEx) {
                log.warn("Failed to sync RSVP events for invite {}", savedInvite.getCode(), syncEx);
            }
        }

        return savedInvite;
    }

    private void applyFlatFields(Invite invite, InviteRequest request) {
        boolean hasFlat = request.getGroomName() != null || request.getBrideName() != null
                || request.getPhotos() != null || request.getEventSchedule() != null
                || request.getMahalName() != null || request.getVenueCity() != null
                || request.getVenueName() != null || request.getVenueAddress() != null
                || request.getWeddingDate() != null || request.getWeddingTime() != null
                || request.getState() != null || request.getMapLink() != null
                || request.getHeroSubtitle() != null;

        if (hasFlat) {
            // coupleData
            Map<String, Object> coupleData = invite.getCoupleData() != null ? new java.util.HashMap<>(invite.getCoupleData()) : new java.util.HashMap<>();
            if (request.getGroomName() != null) coupleData.put("groomName", request.getGroomName());
            if (request.getBrideName() != null) coupleData.put("brideName", request.getBrideName());
            invite.setCoupleData(coupleData);

            // heroData
            Map<String, Object> heroData = invite.getHeroData() != null ? new java.util.HashMap<>(invite.getHeroData()) : new java.util.HashMap<>();
            if (request.getGroomName() != null) heroData.put("groomName", request.getGroomName());
            if (request.getBrideName() != null) heroData.put("brideName", request.getBrideName());
            if (request.getHeroSubtitle() != null) heroData.put("heroSubtitle", request.getHeroSubtitle());
            if (request.getWeddingDate() != null) {
                if (request.getWeddingDate() instanceof Map) {
                    Map<?, ?> dateMap = (Map<?, ?>) request.getWeddingDate();
                    if (dateMap.get("day") != null) heroData.put("weddingDate", dateMap.get("day"));
                    if (dateMap.get("month") != null) heroData.put("weddingMonth", dateMap.get("month"));
                    if (dateMap.get("year") != null) heroData.put("weddingYear", dateMap.get("year"));
                } else if (request.getWeddingDate() instanceof String) {
                    heroData.put("weddingDate", request.getWeddingDate());
                }
            }
            if (request.getWeddingTime() != null) heroData.put("weddingTime", request.getWeddingTime());
            invite.setHeroData(heroData);

            // venueData
            Map<String, Object> venueData = invite.getVenueData() != null ? new java.util.HashMap<>(invite.getVenueData()) : new java.util.HashMap<>();
            if (request.getMahalName() != null) venueData.put("mahalName", request.getMahalName());
            if (request.getVenueName() != null) venueData.put("venueName", request.getVenueName());
            if (request.getVenueAddress() != null) venueData.put("venueAddress", request.getVenueAddress());
            if (request.getVenueCity() != null) venueData.put("venueCity", request.getVenueCity());
            if (request.getState() != null) venueData.put("state", request.getState());
            if (request.getMapLink() != null) venueData.put("mapLink", request.getMapLink());
            invite.setVenueData(venueData);

            // storyData (photos)
            Map<String, Object> storyData = invite.getStoryData() != null ? new java.util.HashMap<>(invite.getStoryData()) : new java.util.HashMap<>();
            if (request.getPhotos() != null) storyData.put("photos", request.getPhotos());
            invite.setStoryData(storyData);

            // scheduleData (events)
            Map<String, Object> scheduleData = invite.getScheduleData() != null ? new java.util.HashMap<>(invite.getScheduleData()) : new java.util.HashMap<>();
            if (request.getEventSchedule() != null) scheduleData.put("items", request.getEventSchedule());
            
            if (request.getShowWeddingSchedule() != null) {
                scheduleData.put("showSchedule", request.getShowWeddingSchedule());
                scheduleData.put("showWeddingSchedule", request.getShowWeddingSchedule());
            } else if (request.getScheduleData() != null && request.getScheduleData().containsKey("showSchedule")) {
                scheduleData.put("showSchedule", request.getScheduleData().get("showSchedule"));
            } else if (request.getInvitationData() != null && request.getInvitationData().containsKey("showSchedule")) {
                scheduleData.put("showSchedule", request.getInvitationData().get("showSchedule"));
            } else if (!scheduleData.containsKey("showSchedule")) {
                scheduleData.put("showSchedule", true);
            }

            if (request.getScheduleData() != null && request.getScheduleData().containsKey("showGallery")) {
                scheduleData.put("showGallery", request.getScheduleData().get("showGallery"));
            } else if (!scheduleData.containsKey("showGallery")) {
                scheduleData.put("showGallery", true);
            }
            invite.setScheduleData(scheduleData);
        } else {
            // Fallback: merge JSONB maps
            if (request.getCoupleData() != null) invite.setCoupleData(mergeMap(invite.getCoupleData(), request.getCoupleData()));
            if (request.getHeroData() != null) invite.setHeroData(mergeMap(invite.getHeroData(), request.getHeroData()));
            if (request.getVenueData() != null) invite.setVenueData(mergeMap(invite.getVenueData(), request.getVenueData()));
            if (request.getStoryData() != null) invite.setStoryData(mergeMap(invite.getStoryData(), request.getStoryData()));
            if (request.getScheduleData() != null) invite.setScheduleData(mergeMap(invite.getScheduleData(), request.getScheduleData()));
        }
    }

    /**
     * RSVP entitlement flags are written only by PaymentController / admin. A regular save must not
     * set them, otherwise an abandoned checkout leaves the invite looking "RSVP paid".
     * Existing stored values are kept (mergeMap only applies keys present in the request).
     */
    private void stripEntitlementFlags(User user, InviteRequest request) {
        if (isAdmin(user)) return;
        if (request.getRsvpData() != null) {
            Map<String, Object> r = new java.util.HashMap<>(request.getRsvpData());
            r.remove("isPaid");
            r.remove("hasRsvp");
            request.setRsvpData(r);
        }
        if (request.getInvitationData() != null) {
            Map<String, Object> i = new java.util.HashMap<>(request.getInvitationData());
            i.remove("isRsvpPaid");
            request.setInvitationData(i);
        }
    }

    private Map<String, Object> mergeMap(Map<String, Object> existing, Map<String, Object> updates) {
        Map<String, Object> result = existing != null ? new java.util.HashMap<>(existing) : new java.util.HashMap<>();
        result.putAll(updates);
        return result;
    }

    @Override
    @Transactional
    public Invite updateInvite(User user, UUID id, InviteRequest request) {
        Invite invite = inviteRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Invite not found with id: " + id));

        if (!invite.getUser().getId().equals(user.getId())) {
            throw new RuntimeException("Unauthorized to update this invite");
        }

        boolean wasPaid = invite.getStatus() == Invite.InviteStatus.PAID;
        String previousTemplateId = invite.getTemplateId();
        applyTemplateId(user, invite, request.getTemplateId());
        applyTemplateVersion(user, invite, request, wasPaid, previousTemplateId);
        if (request.getSlug() != null && !request.getSlug().isBlank() && invite.getSlug() == null) {
            invite.setSlug(request.getSlug());
        }

        applyStatusIfAdmin(user, invite, request);

        applyFlatFields(invite, request);

        stripEntitlementFlags(user, request);
        if (request.getInvitationData() != null) invite.setInvitationData(mergeMap(invite.getInvitationData(), request.getInvitationData()));
        if (request.getEventData() != null) invite.setEventData(mergeMap(invite.getEventData(), request.getEventData()));
        if (request.getRsvpData() != null) invite.setRsvpData(mergeMap(invite.getRsvpData(), request.getRsvpData()));

        return inviteRepository.save(invite);
    }

    @Override
    @Transactional
    public void deleteInvite(User user, UUID id) {
        Invite invite = inviteRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Invite not found with id: " + id));

        if (!invite.getUser().getId().equals(user.getId())) {
            throw new RuntimeException("Unauthorized to delete this invite");
        }

        inviteRepository.delete(invite);
    }

    @Override
    public Optional<Invite> getInviteByCode(String code) {
        // Try slug first (case-insensitive), then uppercase code
        Optional<Invite> bySlug = inviteRepository.findBySlugIgnoreCase(code);
        if (bySlug.isPresent()) return bySlug;
        return inviteRepository.findByCode(code.toUpperCase());
    }

    @Override
    public Optional<Invite> getInviteById(UUID id) {
        return inviteRepository.findById(id);
    }

    @Override
    public List<Invite> getUserInvites(User user) {
        return inviteRepository.findByUserOrderByCreatedAtDesc(user);
    }

    @Override
    @Transactional
    public void updatePaymentStatus(UUID inviteId, String orderId, String paymentId, double amount) {
        Invite invite = inviteRepository.findById(inviteId)
                .orElseThrow(() -> new RuntimeException("Invite not found"));

        invite.setStatus(Invite.InviteStatus.PAID);
        invite.setRazorpayOrderId(orderId);
        invite.setRazorpayPaymentId(paymentId);
        invite.setAmountPaid(amount);
        invite.setPaidAt(LocalDateTime.now());

        Invite savedInvite = inviteRepository.save(invite);

        if (savedInvite.getCouponCode() != null) {
            claimCoupon(savedInvite.getCouponCode(), savedInvite);
        }
    }

    private static boolean isAdmin(User user) {
        return user != null && user.getRoles() != null
                && user.getRoles().contains(com.invitique.domain.model.Role.ADMIN);
    }

    /** A paid invite keeps the template it was paid for (prevents switching to a pricier one for free). */
    private void applyTemplateId(User user, Invite invite, String templateId) {
        if (templateId == null || templateId.isBlank()) return;
        if (invite.getStatus() == Invite.InviteStatus.PAID && invite.getTemplateId() != null && !isAdmin(user)) {
            return;
        }
        invite.setTemplateId(templateId);
    }

    /**
     * Records which engine the invite uses. A paid invite never changes engine, and older paid invites are
     * left unmarked. The browser only says which editor it used; the rules here decide what is kept.
     */
    private void applyTemplateVersion(User user, Invite invite, InviteRequest request, boolean wasPaid, String previousTemplateId) {
        int version;
        if (wasPaid) {
            version = TemplateVersions.of(invite);
        } else {
            boolean sameTemplate = previousTemplateId != null && previousTemplateId.equalsIgnoreCase(invite.getTemplateId());
            int current = sameTemplate ? TemplateVersions.of(invite) : TemplateVersions.V1;
            boolean asksForV2 = request.getInvitationData() != null && "v2".equals(request.getInvitationData().get("engine"));

            if (TemplateVersions.isV2Only(invite.getTemplateId()) || current == TemplateVersions.V2) {
                version = TemplateVersions.V2;
            } else if (asksForV2) {
                if (!isAdmin(user) && !featureFlagService.isReleased(invite.getTemplateId())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "This template is not available in the new editor yet.");
                }
                version = TemplateVersions.V2;
            } else {
                version = TemplateVersions.V1;
            }
            invite.setTemplateVersion(version);
        }

        // A classic invite must not pick up V2 data, or older code would read it as a V2 invite.
        if (version == TemplateVersions.V1 && request.getInvitationData() != null) {
            Map<String, Object> data = new java.util.HashMap<>(request.getInvitationData());
            data.remove("engine");
            data.remove("v2Document");
            request.setInvitationData(data);
        }
    }

    private void applyStatusIfAdmin(User user, Invite invite, InviteRequest request) {
        if (request.getStatus() == null || !isAdmin(user)) {
            return;
        }
        try {
            invite.setStatus(Invite.InviteStatus.valueOf(request.getStatus()));
        } catch (IllegalArgumentException ignored) {
            // keep current status
        }
    }

    private void claimCoupon(String couponCode, Invite invite) {
        couponRepository.findByCodeIgnoreCase(couponCode).ifPresent(coupon -> {
            if (coupon.isAvailable()) {
                coupon.setAvailable(false);
                coupon.setPurchasedDate(LocalDateTime.now());
                coupon.setInviteId(invite.getId());
                couponRepository.save(coupon);
            }
        });
    }

    private String generateUniqueCode() {
        String code;
        do {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
            }
            code = sb.toString();
        } while (inviteRepository.existsByCode(code));
        return code;
    }
}
