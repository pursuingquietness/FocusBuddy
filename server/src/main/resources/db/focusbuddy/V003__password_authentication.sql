-- Apply once after V002 with ON_ERROR_STOP. Adds credentials and sessions without reassigning users.
BEGIN;

ALTER TABLE focusbuddy.app_user ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE focusbuddy.password_credential (
    user_id BIGINT PRIMARY KEY REFERENCES focusbuddy.app_user(id) ON DELETE CASCADE,
    username VARCHAR(32) NOT NULL UNIQUE CHECK (username ~ '^[a-z0-9_]{3,32}$'),
    password_hash VARCHAR(60) NOT NULL
);

-- Spring Session JDBC PostgreSQL schema, scoped to FocusBuddy.
CREATE TABLE focusbuddy.spring_session (
    primary_id CHAR(36) NOT NULL PRIMARY KEY,
    session_id CHAR(36) NOT NULL UNIQUE,
    creation_time BIGINT NOT NULL,
    last_access_time BIGINT NOT NULL,
    max_inactive_interval INT NOT NULL,
    expiry_time BIGINT NOT NULL,
    principal_name VARCHAR(100)
);
CREATE INDEX spring_session_expiry_idx ON focusbuddy.spring_session(expiry_time);
CREATE INDEX spring_session_principal_idx ON focusbuddy.spring_session(principal_name);

CREATE TABLE focusbuddy.spring_session_attributes (
    session_primary_id CHAR(36) NOT NULL REFERENCES focusbuddy.spring_session(primary_id) ON DELETE CASCADE,
    attribute_name VARCHAR(200) NOT NULL,
    attribute_bytes BYTEA NOT NULL,
    PRIMARY KEY (session_primary_id, attribute_name)
);

CREATE TABLE focusbuddy.auth_rate_limit (
    bucket VARCHAR(64) PRIMARY KEY,
    hits INT NOT NULL CHECK (hits > 0),
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX auth_rate_limit_expiry_idx ON focusbuddy.auth_rate_limit(expires_at);

COMMIT;
