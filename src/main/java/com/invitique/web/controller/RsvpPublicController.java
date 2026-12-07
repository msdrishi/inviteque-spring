package com.invitique.web.controller;

import com.invitique.domain.model.Invite;
import com.invitique.domain.model.Role;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.InviteRepository;
import com.invitique.dto.rsvp.RsvpPublicConfigResponse;
import com.invitique.dto.rsvp.RsvpSubmissionRequest;
import com.invitique.dto.rsvp.RsvpSubmissionResponse;
import com.invitique.service.RsvpService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/public/rsvp")
@RequiredArgsConstructor
public class RsvpPublicController {

    private final RsvpService rsvpService;
    private final InviteRepository inviteRepository;

    @PostMapping
    public ResponseEntity<RsvpSubmissionResponse> submitRsvp(@RequestBody RsvpSubmissionRequest request) {
        RsvpSubmissionResponse response = rsvpService.submitRsvp(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/config/{code}")
    public ResponseEntity<RsvpPublicConfigResponse> getPublicRsvpConfig(
            @PathVariable String code,
            @RequestParam(required = false) String group) {
        RsvpPublicConfigResponse config = rsvpService.getPublicRsvpConfig(code, group);
        return ResponseEntity.ok(config);
    }

    // ---- Guest-list endpoints: despite the "/public" prefix these require login (SecurityConfig)
    // ---- and the caller must own the invite or be an admin.

    @GetMapping("/weddings/{code}/rsvp-summary")
    public ResponseEntity<?> getPublicRsvpSummary(@PathVariable String code, @AuthenticationPrincipal User user) {
        ResponseEntity<?> denied = denyUnlessOwnerOrAdmin(user, code);
        if (denied != null) return denied;
        return ResponseEntity.ok(rsvpService.getPublicRsvpSummary(code));
    }

    @GetMapping("/weddings/{code}/rsvps")
    public ResponseEntity<?> getPublicRsvps(@PathVariable String code, @AuthenticationPrincipal User user) {
        ResponseEntity<?> denied = denyUnlessOwnerOrAdmin(user, code);
        if (denied != null) return denied;
        return ResponseEntity.ok(rsvpService.getPublicRsvps(code));
    }

    @GetMapping(value = "/weddings/{code}/rsvps/export", produces = "text/csv")
    public ResponseEntity<?> exportRsvpsCsv(@PathVariable String code, @AuthenticationPrincipal User user) {
        ResponseEntity<?> denied = denyUnlessOwnerOrAdmin(user, code);
        if (denied != null) return denied;
        return ResponseEntity.ok(rsvpService.getPublicExportRsvpsCsv(code));
    }

    /** Returns an error response when the caller may not read this wedding's guest list, else null. */
    private ResponseEntity<?> denyUnlessOwnerOrAdmin(User user, String code) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Login required"));
        }
        Optional<Invite> invite = inviteRepository.findByCode(code.trim().toUpperCase());
        if (invite.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Invite not found"));
        }
        boolean isOwner = invite.get().getUser() != null && invite.get().getUser().getId().equals(user.getId());
        boolean isAdmin = user.getRoles() != null && user.getRoles().contains(Role.ADMIN);
        if (!isOwner && !isAdmin) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Only the invitation owner can view RSVPs"));
        }
        return null;
    }
}