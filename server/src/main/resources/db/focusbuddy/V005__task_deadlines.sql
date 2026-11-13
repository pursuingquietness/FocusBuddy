-- Apply once after the previous migrations. Existing tasks and steps keep NULL deadlines.
BEGIN;
ALTER TABLE focusbuddy.task ADD COLUMN deadline_at TIMESTAMPTZ;
ALTER TABLE focusbuddy.task_step ADD COLUMN deadline_at TIMESTAMPTZ;

CREATE INDEX task_user_deadline_asc_idx
    ON focusbuddy.task (user_id, deadline_at ASC NULLS LAST, id DESC);
CREATE INDEX task_user_deadline_desc_idx
    ON focusbuddy.task (user_id, deadline_at DESC NULLS LAST, id DESC);
COMMIT;
