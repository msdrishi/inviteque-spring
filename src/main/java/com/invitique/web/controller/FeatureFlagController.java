package com.invitique.web.controller;

import com.invitique.domain.model.FeatureFlag;
import com.invitique.domain.model.User;
import com.invitique.service.FeatureFlagService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Reading flags is public. "/api/admin/**" is limited to admins by SecurityConfig. */
@RestController
@RequiredArgsConstructor
public class FeatureFlagController {

    private final FeatureFlagService featureFlagService;

    @GetMapping("/api/public/feature-flags")
    public ResponseEntity<Map<String, Object>> getFlags() {
        // Short cache, so switching a template off reaches new visitors quickly.
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(30)).cachePublic())
                .body(Map.of("flags", featureFlagService.getAll()));
    }

    @GetMapping("/api/admin/feature-flags")
    public List<FeatureFlag> list() {
        return featureFlagService.list();
    }

    @PutMapping("/api/admin/feature-flags/{key}")
    public FeatureFlag update(@PathVariable String key, @AuthenticationPrincipal User admin, @RequestBody UpdateRequest request) {
        if (request.getEnabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "\"enabled\" is required.");
        }
        return featureFlagService.update(key, request.getEnabled(), admin != null ? admin.getEmail() : null);
    }

    @Data
    public static class UpdateRequest {
        private Boolean enabled;
    }
}
