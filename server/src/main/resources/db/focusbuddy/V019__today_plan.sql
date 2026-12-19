BEGIN;

CREATE TABLE focusbuddy.today_plan (
    user_id BIGINT NOT NULL REFERENCES focusbuddy.app_user (id) ON DELETE CASCADE,
    day DATE NOT NULL,
    zone VARCHAR(80) NOT NULL,
    version BIGINT NOT NULL CHECK (version > 0),
    budget_minutes SMALLINT NOT NULL CHECK (budget_minutes BETWEEN 5 AND 720),
    preference_text TEXT NOT NULL DEFAULT '',
    confirmed_plan JSONB CHECK (confirmed_plan IS NULL OR jsonb_typeof(confirmed_plan) = 'object'),
    draft_plan JSONB CHECK (draft_plan IS NULL OR jsonb_typeof(draft_plan) = 'object'),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, day)
);

CREATE TABLE focusbuddy.today_plan_request (
    user_id BIGINT NOT NULL REFERENCES focusbuddy.app_user (id) ON DELETE CASCADE,
    request_id UUID NOT NULL,
    request_digest VARCHAR(64) NOT NULL,
    day DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, request_id)
);

COMMIT;
