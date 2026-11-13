BEGIN;

ALTER TABLE focusbuddy.task
    ADD COLUMN estimated_minutes SMALLINT CHECK (estimated_minutes BETWEEN 1 AND 720);
ALTER TABLE focusbuddy.task_step
    ADD COLUMN estimated_minutes SMALLINT CHECK (estimated_minutes BETWEEN 1 AND 720);

CREATE TABLE focusbuddy.schedule_day (
    user_id BIGINT NOT NULL REFERENCES focusbuddy.app_user (id) ON DELETE CASCADE,
    day DATE NOT NULL,
    zone VARCHAR(80) NOT NULL,
    version BIGINT NOT NULL CHECK (version > 0),
    windows JSONB NOT NULL CHECK (jsonb_typeof(windows) = 'array'),
    draft JSONB CHECK (jsonb_typeof(draft) = 'object'),
    confirmed_basis VARCHAR(64),
    dismissed_basis VARCHAR(64),
    PRIMARY KEY (user_id, day)
);

CREATE TABLE focusbuddy.schedule_block (
    user_id BIGINT NOT NULL,
    day DATE NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    ends_at TIMESTAMPTZ NOT NULL CHECK (ends_at > starts_at),
    task_id BIGINT,
    step_id BIGINT CHECK (step_id IS NULL OR task_id IS NOT NULL),
    manual BOOLEAN NOT NULL,
    PRIMARY KEY (user_id, day, starts_at),
    FOREIGN KEY (user_id, day) REFERENCES focusbuddy.schedule_day (user_id, day) ON DELETE CASCADE,
    FOREIGN KEY (task_id, user_id) REFERENCES focusbuddy.task (id, user_id) ON DELETE CASCADE,
    FOREIGN KEY (step_id, task_id, user_id) REFERENCES focusbuddy.task_step (id, task_id, user_id) ON DELETE CASCADE
);

CREATE INDEX ix_schedule_block_user_start ON focusbuddy.schedule_block (user_id, starts_at);
CREATE INDEX ix_schedule_block_upcoming ON focusbuddy.schedule_block (starts_at) WHERE task_id IS NOT NULL;

COMMIT;
