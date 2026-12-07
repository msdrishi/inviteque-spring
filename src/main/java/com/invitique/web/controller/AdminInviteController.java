package com.invitique.web.controller;

import com.invitique.domain.model.Invite;
import com.invitique.domain.repository.InviteRepository;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * Admin-only invite operations. Secured by the "/api/admin/**" hasRole(ADMIN) rule in SecurityConfig.
 * Used by admin custom-invite provisioning, which saves the invite under the client's account and then
 * marks it paid here (regular users can no longer set status=PAID themselves).
 */
@RestController
@RequestMapping("/api/admin/invites")
@RequiredArgsConstructor
@Slf4j
public class AdminInviteController {

    private final InviteRepository inviteRepository;

    @PostMapping("/{code}/mark-paid")
    @Transactional
    public ResponseEntity<?> markPaid(@PathVariable String code, @RequestBody(required = false) MarkPaidRequest request) {
        return inviteRepository.findByCode(code.trim().toUpperCase())
                .<ResponseEntity<?>>map(invite -> {
                    boolean hasRsvp = request != null && Boolean.TRUE.equals(request.getHasRsvp());
                    invite.setStatus(Invite.InviteStatus.PAID);
                    invite.setHasRsvp(hasRsvp || Boolean.TRUE.equals(invite.getHasRsvp()));
                    if (request != null && request.getAmountPaid() != null && request.getAmountPaid() >= 0) {
                        invite.setAmountPaid(request.getAmountPaid());
                    }
                    if (invite.getPaidAt() == null) invite.setPaidAt(LocalDateTime.now());

                    Map<String, Object> rData = invite.getRsvpData() != null ? new HashMap<>(invite.getRsvpData()) : new HashMap<>();
                    rData.put("hasRsvp", invite.getHasRsvp());
                    rData.put("isPaid", invite.getHasRsvp());
                    invite.setRsvpData(rData);

                    inviteRepository.save(invite);
                    log.info("Admin marked invite {} as PAID (hasRsvp={})", invite.getCode(), invite.getHasRsvp());
                    return ResponseEntity.ok(Map.of("success", true, "code", invite.getCode()));
                })
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Invite not found")));
    }

    @Data
    public static class MarkPaidRequest {
        private Double amountPaid;
        private Boolean hasRsvp;
    }
}
