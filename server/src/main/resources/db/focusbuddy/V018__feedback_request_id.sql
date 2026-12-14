BEGIN;

ALTER TABLE focusbuddy.task_event
    ADD COLUMN feedback_request_id UUID,
    ADD CONSTRAINT ck_feedback_request_event CHECK (
        feedback_request_id IS NULL OR event_type IN ('USER_REPORTED_STARTED', 'USER_REPORTED_NOT_STARTED')
    );

CREATE UNIQUE INDEX uq_feedback_request
    ON focusbuddy.task_event (user_id, feedback_request_id)
    WHERE feedback_request_id IS NOT NULL;

COMMIT;
