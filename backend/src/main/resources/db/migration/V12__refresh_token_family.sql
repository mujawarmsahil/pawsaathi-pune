-- Added nullable first, then filled per row, then made NOT NULL. A DEFAULT (UUID()) on ADD COLUMN
-- is rejected by MySQL 8.4 when binary logging is on ("Statement is unsafe"). The end result is the
-- same: every existing row gets its own family id and new rows must supply one.
ALTER TABLE refresh_tokens ADD COLUMN family_id CHAR(36) NULL;
UPDATE refresh_tokens SET family_id = UUID() WHERE family_id IS NULL;
ALTER TABLE refresh_tokens MODIFY family_id CHAR(36) NOT NULL;
CREATE INDEX idx_refresh_tokens_family ON refresh_tokens (family_id);
