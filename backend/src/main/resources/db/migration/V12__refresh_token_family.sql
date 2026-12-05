ALTER TABLE refresh_tokens ADD COLUMN family_id CHAR(36) NOT NULL DEFAULT (UUID());
CREATE INDEX idx_refresh_tokens_family ON refresh_tokens (family_id);
