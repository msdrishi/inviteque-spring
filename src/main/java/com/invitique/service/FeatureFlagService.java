package com.invitique.service;

import com.invitique.domain.model.FeatureFlag;
import com.invitique.domain.repository.FeatureFlagRepository;
import com.invitique.domain.repository.TemplateRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Switches for the V2 rollout: "v2.enabled" for everything, "v2.template.&lt;id&gt;" for one template.
 * Both must be on for new customers to get V2. V2-only templates ignore the global switch;
 * for them the template flag means "on sale".
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FeatureFlagService {

    public static final String GLOBAL = "v2.enabled";
    public static final String TEMPLATE_PREFIX = "v2.template.";

    private final FeatureFlagRepository repository;
    private final TemplateRepository templateRepository;

    public Map<String, Boolean> getAll() {
        Map<String, Boolean> flags = new TreeMap<>();
        repository.findAll().forEach(f -> flags.put(f.getKey(), f.isEnabled()));
        return flags;
    }

    public List<FeatureFlag> list() {
        return repository.findAll().stream().sorted(Comparator.comparing(FeatureFlag::getKey)).toList();
    }

    /**
     * Whether customers may save a new V2 invite of this template. True once it has been released, even if
     * the flag is off now: someone who designed an invite before the switch-off can still finish it.
     */
    public boolean isReleased(String templateId) {
        return templateId != null && repository.findById(templateKey(templateId))
                .map(f -> f.getReleasedAt() != null)
                .orElse(false);
    }

    @Transactional
    public FeatureFlag update(String rawKey, boolean enabled, String updatedBy) {
        String key = rawKey == null ? "" : rawKey.trim().toLowerCase();
        requireKnown(key);

        FeatureFlag flag = repository.findById(key).orElseGet(() -> FeatureFlag.builder().key(key).build());
        flag.setEnabled(enabled);
        flag.setUpdatedAt(Instant.now());
        flag.setUpdatedBy(updatedBy);
        repository.save(flag);
        markReleased(flag);
        log.info("Feature flag {} set to {}", key, enabled);
        return flag;
    }

    /** Records the first time a template is really open to customers (its own flag and the global one both on). */
    private void markReleased(FeatureFlag changed) {
        if (!changed.isEnabled()) return;
        boolean global = GLOBAL.equals(changed.getKey())
                || repository.findById(GLOBAL).map(FeatureFlag::isEnabled).orElse(false);
        List<FeatureFlag> candidates = GLOBAL.equals(changed.getKey()) ? repository.findAll() : List.of(changed);
        for (FeatureFlag f : candidates) {
            if (!f.isEnabled() || f.getReleasedAt() != null || !f.getKey().startsWith(TEMPLATE_PREFIX)) continue;
            if (global || TemplateVersions.isV2Only(f.getKey().substring(TEMPLATE_PREFIX.length()))) {
                f.setReleasedAt(Instant.now());
                repository.save(f);
            }
        }
    }

    private void requireKnown(String key) {
        if (GLOBAL.equals(key)) return;
        if (key.startsWith(TEMPLATE_PREFIX) && templateRepository.existsById(key.substring(TEMPLATE_PREFIX.length()))) return;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown feature flag.");
    }

    private static String templateKey(String templateId) {
        return TEMPLATE_PREFIX + templateId.trim().toLowerCase();
    }
}
