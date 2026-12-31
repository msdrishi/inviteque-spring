package com.invitique.service;

import com.invitique.domain.model.FeatureFlag;
import com.invitique.domain.repository.FeatureFlagRepository;
import com.invitique.domain.repository.TemplateRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class FeatureFlagServiceTest {

    private static final String SERENADE = "v2.template.southern-serenade";

    private final Map<String, FeatureFlag> rows = new HashMap<>();
    private FeatureFlagService service;

    @BeforeEach
    void setUp() {
        FeatureFlagRepository repository = mock(FeatureFlagRepository.class);
        when(repository.findById(any())).thenAnswer(i -> Optional.ofNullable(rows.get((String) i.getArgument(0))));
        when(repository.findAll()).thenAnswer(i -> new ArrayList<>(rows.values()));
        when(repository.save(any())).thenAnswer(i -> {
            FeatureFlag f = i.getArgument(0);
            rows.put(f.getKey(), f);
            return f;
        });
        TemplateRepository templates = mock(TemplateRepository.class);
        when(templates.existsById("southern-serenade")).thenReturn(true);
        when(templates.existsById("chapel-of-grace")).thenReturn(true);
        service = new FeatureFlagService(repository, templates);
    }

    @Test
    void aFlagWithoutARowIsNotReleased() {
        assertThat(service.isReleased("southern-serenade")).isFalse();
        assertThat(service.isReleased(null)).isFalse();
    }

    @Test
    void aTemplateIsReleasedOnlyWhenBothSwitchesAreOnInEitherOrder() {
        service.update(SERENADE, true, "admin");
        assertThat(service.isReleased("southern-serenade")).isFalse();
        service.update("v2.enabled", true, "admin");
        assertThat(service.isReleased("southern-serenade")).isTrue();

        rows.clear();
        service.update("v2.enabled", true, "admin");
        assertThat(service.isReleased("southern-serenade")).isFalse();
        service.update(SERENADE, true, "admin");
        assertThat(service.isReleased("southern-serenade")).isTrue();
    }

    @Test
    void switchingOffKeepsTheReleaseSoDraftsCanBeFinished() {
        service.update("v2.enabled", true, "admin");
        service.update(SERENADE, true, "admin");
        service.update(SERENADE, false, "admin");
        assertThat(service.getAll()).containsEntry(SERENADE, false);
        assertThat(service.isReleased("Southern-Serenade")).isTrue();
    }

    @Test
    void v2OnlyTemplateIgnoresTheGlobalSwitch() {
        service.update("v2.template.chapel-of-grace", true, "admin");
        assertThat(service.isReleased("chapel-of-grace")).isTrue();
    }

    @Test
    void unknownKeysAreRefused() {
        assertThatThrownBy(() -> service.update("v2.template.nope", true, "admin")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.update("something", true, "admin")).isInstanceOf(ResponseStatusException.class);
        assertThat(rows).isEmpty();
    }
}
