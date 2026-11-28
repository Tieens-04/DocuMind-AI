-- ============================================================================
-- DocuMind AI — V8 Session Family ID (sid) for Per-Session Revocation Parity
-- ============================================================================

ALTER TABLE refresh_tokens
    ADD COLUMN session_id UUID DEFAULT gen_random_uuid();

UPDATE refresh_tokens
SET session_id = id
WHERE session_id IS NULL;

ALTER TABLE refresh_tokens
    ALTER COLUMN session_id SET NOT NULL;

CREATE INDEX idx_refresh_tokens_session_revoked
    ON refresh_tokens (session_id, revoked_at);
