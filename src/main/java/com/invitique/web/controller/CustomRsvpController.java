package com.invitique.web.controller;

import com.invitique.service.CustomRsvpService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** The couple's side of a customized invite's RSVP: PIN in, view-only guest list out. */
@RestController
@RequestMapping("/api/public/custom-rsvp/{code}")
@RequiredArgsConstructor
public class CustomRsvpController {

    private final CustomRsvpService customRsvpService;

    @PostMapping("/unlock")
    public ResponseEntity<?> unlock(@PathVariable String code, @RequestBody PinRequest request) {
        return ResponseEntity.ok(Map.of("token", customRsvpService.unlock(code, request.getPin())));
    }

    /** The pass has its own header, so it never mixes with a user login in "Authorization". */
    @GetMapping("/dashboard")
    public ResponseEntity<?> dashboard(@PathVariable String code,
                                       @RequestHeader(value = "X-Rsvp-Pass", required = false) String pass) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(customRsvpService.getDashboard(code, pass));
    }

    @Data
    public static class PinRequest {
        private String pin;
    }
}
