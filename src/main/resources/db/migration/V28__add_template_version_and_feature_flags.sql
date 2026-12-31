-- Which engine an invite was made with: 1 = classic builder, 2 = live editor.
-- NULL means the invite is older than this column; the server then works it out from the invite itself
-- (see TemplateVersions). Existing rows are deliberately not filled in.
ALTER TABLE invites ADD COLUMN IF NOT EXISTS template_version INTEGER;

-- Switches for the V2 rollout. A missing row means "off".
-- They only decide what a NEW customer gets; existing invites follow invites.template_version.
CREATE TABLE IF NOT EXISTS feature_flags (
    flag_key VARCHAR(100) PRIMARY KEY,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    released_at TIMESTAMP WITH TIME ZONE,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW(),
    updated_by VARCHAR(255)
);

-- Chapel of Grace and Eternal Bloom only exist in V2 and are already available, so they stay on.
INSERT INTO feature_flags (flag_key, enabled, released_at) VALUES
('v2.enabled', FALSE, NULL),
('v2.template.chapel-of-grace', TRUE, NOW()),
('v2.template.eternal-bloom', TRUE, NOW())
ON CONFLICT (flag_key) DO NOTHING;
