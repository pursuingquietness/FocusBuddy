BEGIN;

ALTER TABLE focusbuddy.app_user
    ADD COLUMN schedule_reminder_lead_minutes SMALLINT NOT NULL DEFAULT 0
    CHECK (schedule_reminder_lead_minutes IN (0, 5, 10, 15));

CREATE TABLE focusbuddy.schedule_reminder (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    day DATE NOT NULL,
    starts_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'OPENED', 'SKIPPED', 'DISMISSED')),
    snoozed_until TIMESTAMPTZ CHECK (snoozed_until IS NULL OR status = 'PENDING'),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    UNIQUE (user_id, day, starts_at),
    FOREIGN KEY (user_id, day, starts_at) REFERENCES focusbuddy.schedule_block (user_id, day, starts_at) ON DELETE CASCADE
);

CREATE INDEX ix_schedule_reminder_pending ON focusbuddy.schedule_reminder (user_id, starts_at)
    WHERE status = 'PENDING';

INSERT INTO focusbuddy.schedule_reminder (user_id, day, starts_at)
SELECT user_id, day, starts_at FROM focusbuddy.schedule_block WHERE task_id IS NOT NULL;

COMMIT;
