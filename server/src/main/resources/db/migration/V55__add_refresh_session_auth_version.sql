ALTER TABLE refresh_sessions
    ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 0;
