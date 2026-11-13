-- Apply once after V003 with ON_ERROR_STOP. No existing account is automatically linked.
BEGIN;

CREATE TABLE focusbuddy.wechat_identity (
    app_id VARCHAR(64) NOT NULL,
    open_id VARCHAR(128) NOT NULL,
    user_id BIGINT NOT NULL REFERENCES focusbuddy.app_user(id) ON DELETE CASCADE,
    PRIMARY KEY (app_id, open_id),
    UNIQUE (user_id, app_id)
);

CREATE TABLE focusbuddy.wechat_ticket (
    scene VARCHAR(32) PRIMARY KEY CHECK (scene ~ '^[A-Za-z0-9_-]{32}$'),
    app_id VARCHAR(64) NOT NULL,
    browser_hash VARCHAR(64) NOT NULL,
    target_user_id BIGINT REFERENCES focusbuddy.app_user(id) ON DELETE CASCADE,
    target_version BIGINT,
    state VARCHAR(10) NOT NULL CHECK (state IN ('WAITING','PENDING','APPROVED','CONSUMED','CANCELLED','CONFLICT')),
    proof_hash VARCHAR(64),
    open_id VARCHAR(128),
    expires_at TIMESTAMPTZ NOT NULL,
    poll_after TIMESTAMPTZ NOT NULL DEFAULT '-infinity',
    CHECK ((target_user_id IS NULL) = (target_version IS NULL)),
    CHECK ((state IN ('PENDING','APPROVED')) = (open_id IS NOT NULL)),
    CHECK ((state = 'PENDING') = (proof_hash IS NOT NULL))
);
CREATE UNIQUE INDEX wechat_ticket_one_live_browser ON focusbuddy.wechat_ticket(browser_hash)
    WHERE state IN ('WAITING','PENDING','APPROVED');
CREATE INDEX wechat_ticket_expiry_idx ON focusbuddy.wechat_ticket(expires_at);

CREATE TABLE focusbuddy.wechat_used_code (
    code_hash VARCHAR(64) PRIMARY KEY,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX wechat_used_code_expiry_idx ON focusbuddy.wechat_used_code(expires_at);

COMMIT;
