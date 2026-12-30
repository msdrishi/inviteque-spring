package com.invitique.web.controller;

import com.invitique.domain.model.User;
import com.invitique.service.CustomRsvpService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Sets up RSVP for customized invites. Secured by the "/api/admin/**" hasRole(ADMIN) rule in SecurityConfig. */
@RestController
@RequestMapping("/api/admin/custom-rsvp")
@RequiredArgsConstructor
public class AdminCustomRsvpController {

    private final CustomRsvpService customRsvpService;

    @GetMapping
    public List<CustomRsvpService.AdminResponse> list() {
        return customRsvpService.list();
    }

    @PostMapping
    public ResponseEntity<CustomRsvpService.AdminResponse> create(@AuthenticationPrincipal User admin,
                                                                  @RequestBody CustomRsvpService.SaveRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(customRsvpService.create(admin, request));
    }

    @PutMapping("/{code}")
    public CustomRsvpService.AdminResponse update(@PathVariable String code, @RequestBody CustomRsvpService.SaveRequest request) {
        return customRsvpService.update(code, request);
    }

    @PutMapping("/{code}/pin")
    public Map<String, Object> changePin(@PathVariable String code, @RequestBody CustomRsvpController.PinRequest request) {
        customRsvpService.changePin(code, request.getPin());
        return Map.of("success", true);
    }
}
