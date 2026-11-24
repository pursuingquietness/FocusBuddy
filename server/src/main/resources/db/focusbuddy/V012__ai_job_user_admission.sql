BEGIN;

ALTER TABLE focusbuddy.ai_job
    ADD COLUMN user_admission_required BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN user_admission_approved_at TIMESTAMPTZ,
    DROP CONSTRAINT ck_ai_job_state,
    ADD CONSTRAINT ck_ai_job_user_admission CHECK (
        (NOT user_admission_required AND user_admission_approved_at IS NULL)
        OR (user_admission_required AND (
            status IN ('PENDING', 'REJECTED')
            OR user_admission_approved_at IS NOT NULL
        ))
    ),
    ADD CONSTRAINT ck_ai_job_state CHECK (
        (status = 'PENDING' AND generation = 0 AND lease_until IS NULL
            AND finished_at IS NULL AND result IS NULL AND error_code IS NULL)
        OR (status = 'RUNNING' AND generation > 0 AND lease_until IS NOT NULL
            AND finished_at IS NULL AND result IS NULL AND error_code IS NULL)
        OR (status = 'SUCCEEDED' AND generation > 0 AND lease_until IS NULL
            AND finished_at IS NOT NULL AND error_code IS NULL
            AND (input_digest IS NULL OR send_intent_generation IS NOT NULL))
        OR (status = 'FAILED' AND generation > 0 AND lease_until IS NULL
            AND finished_at IS NOT NULL AND result IS NULL AND error_code IS NOT NULL
            AND (error_code IN ('PROVIDER_OUTCOME_UNKNOWN', 'MODEL_NOT_SENT', 'INVALID_MODEL_OUTPUT',
                                'MODEL_UNAVAILABLE', 'MODEL_TIMEOUT')
                 OR (operation = 'TASK_SUGGESTION' AND error_code = 'MODEL_BUSY'
                         AND generation > 1 AND send_intent_generation IS NULL)
                 OR (operation = 'SCHEDULE_GENERATE' AND error_code = 'SCHEDULE_CONFLICT')))
        OR (status = 'REJECTED' AND lease_until IS NULL AND send_intent_generation IS NULL
            AND finished_at IS NOT NULL AND result IS NULL AND error_code IS NOT NULL
            AND error_code IN ('USER_RATE_LIMITED', 'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE',
                               'MODEL_BUSY', 'ADMISSION_EXPIRED')
            AND (generation = 0 OR (operation = 'SCHEDULE_GENERATE' AND generation > 1 AND error_code = 'MODEL_BUSY')))
    );

CREATE TABLE focusbuddy.ai_job_user_admission (
    job_id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    operation VARCHAR(40) NOT NULL CHECK (operation IN ('TASK_SUGGESTION', 'SCHEDULE_GENERATE')),
    claim_owner UUID NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('CLAIMED', 'APPROVED', 'REJECTED')),
    expires_at TIMESTAMPTZ NOT NULL,
    approved_at TIMESTAMPTZ,
    redis_run_id VARCHAR(64) CHECK (redis_run_id IS NULL OR redis_run_id ~ '^[0-9a-f]{40}$'),
    error_code VARCHAR(40),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (user_id, job_id, operation)
        REFERENCES focusbuddy.ai_job (user_id, id, operation) ON DELETE RESTRICT,
    CONSTRAINT ck_ai_job_user_admission_state CHECK (
        (status = 'CLAIMED' AND approved_at IS NULL AND redis_run_id IS NULL AND error_code IS NULL)
        OR (status = 'APPROVED' AND approved_at IS NOT NULL AND error_code IS NULL)
        OR (status = 'REJECTED' AND approved_at IS NULL AND redis_run_id IS NULL AND error_code IS NOT NULL
            AND error_code IN ('USER_RATE_LIMITED', 'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'ADMISSION_EXPIRED'))
    )
);

CREATE INDEX ix_ai_job_user_admission_claimed_expiry
    ON focusbuddy.ai_job_user_admission (expires_at, job_id)
    WHERE status = 'CLAIMED';

COMMIT;
