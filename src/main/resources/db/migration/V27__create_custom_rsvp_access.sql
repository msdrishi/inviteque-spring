-- PIN access to the RSVP dashboard of fully customized invites (the couple has no account).
-- Kept apart from "invites" because invite records are readable publicly.
CREATE TABLE IF NOT EXISTS custom_rsvp_access (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    invite_id UUID NOT NULL UNIQUE REFERENCES invites(id) ON DELETE CASCADE,
    invite_path VARCHAR(200) NOT NULL,
    pin_hash VARCHAR(100) NOT NULL,
    pin_version INTEGER NOT NULL DEFAULT 1,
    failed_attempts INTEGER NOT NULL DEFAULT 0,
    locked_until TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT NOW()
);
