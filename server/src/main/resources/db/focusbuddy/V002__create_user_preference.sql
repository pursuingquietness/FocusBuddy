-- FocusBuddy user preferences V002, PostgreSQL 16. Apply once after V001.
-- Manual execution only; no Flyway or Spring SQL initialization is configured.
-- Verify the target database first. Use psql -X -v ON_ERROR_STOP=1 -f <this-file>.
-- Adds one table; existing core tables and public.vector_store are not modified.
-- A table collision intentionally fails so an incompatible schema is never hidden.

BEGIN;

CREATE TABLE focusbuddy.user_preference (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    pref_key VARCHAR(64) NOT NULL,
    pref_value VARCHAR(1000) NOT NULL,
    source VARCHAR(16) NOT NULL DEFAULT 'USER',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_user_preference_key UNIQUE (user_id, pref_key),
    CONSTRAINT fk_user_preference_user FOREIGN KEY (user_id)
        REFERENCES focusbuddy.app_user (id) ON DELETE RESTRICT,
    CONSTRAINT ck_user_preference_key CHECK (pref_key ~ '[^[:space:]]'),
    CONSTRAINT ck_user_preference_value CHECK (pref_value ~ '[^[:space:]]'),
    -- Only explicit user input; inferred/model-generated preferences have no accepted source.
    CONSTRAINT ck_user_preference_source CHECK (source = 'USER')
);

COMMIT;
