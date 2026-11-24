BEGIN;

CREATE TABLE focusbuddy.ai_job (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES focusbuddy.app_user (id) ON DELETE RESTRICT,
    operation VARCHAR(40) NOT NULL CHECK (operation = 'TASK_SUGGESTION'),
    status VARCHAR(12) NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0 CHECK (generation >= 0),
    lease_until TIMESTAMPTZ,
    result JSONB CHECK (jsonb_typeof(result) = 'object'),
    error_code VARCHAR(40) CHECK (error_code IN (
        'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'MODEL_BUSY', 'ADMISSION_EXPIRED',
        'PROVIDER_OUTCOME_UNKNOWN', 'MODEL_NOT_SENT', 'INVALID_MODEL_OUTPUT', 'MODEL_UNAVAILABLE', 'MODEL_TIMEOUT'
    )),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    finished_at TIMESTAMPTZ,
    result_expires_at TIMESTAMPTZ,
    result_purged_at TIMESTAMPTZ,
    UNIQUE (user_id, id, operation),
    CONSTRAINT ck_ai_job_state CHECK (
        (status = 'PENDING' AND generation = 0 AND lease_until IS NULL
            AND finished_at IS NULL AND result IS NULL AND error_code IS NULL)
        OR (status = 'RUNNING' AND generation > 0 AND lease_until IS NOT NULL
            AND finished_at IS NULL AND result IS NULL AND error_code IS NULL)
        OR (status = 'SUCCEEDED' AND generation > 0 AND lease_until IS NULL
            AND finished_at IS NOT NULL AND error_code IS NULL)
        OR (status = 'FAILED' AND generation > 0 AND lease_until IS NULL
            AND finished_at IS NOT NULL AND result IS NULL AND error_code IS NOT NULL
            AND error_code IN ('PROVIDER_OUTCOME_UNKNOWN', 'MODEL_NOT_SENT', 'INVALID_MODEL_OUTPUT',
                               'MODEL_UNAVAILABLE', 'MODEL_TIMEOUT'))
        OR (status = 'REJECTED' AND generation = 0 AND lease_until IS NULL
            AND finished_at IS NOT NULL AND result IS NULL AND error_code IS NOT NULL
            AND error_code IN ('ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'MODEL_BUSY', 'ADMISSION_EXPIRED'))
    ),
    CONSTRAINT ck_ai_job_result_retention CHECK (
        (status = 'SUCCEEDED' AND result_expires_at IS NOT NULL AND result_expires_at > finished_at
            AND ((result IS NOT NULL AND result_purged_at IS NULL)
                 OR (result IS NULL AND result_purged_at IS NOT NULL AND result_purged_at >= result_expires_at)))
        OR (status <> 'SUCCEEDED' AND result_expires_at IS NULL AND result_purged_at IS NULL)
    )
);

CREATE TABLE focusbuddy.ai_job_request (
    user_id BIGINT NOT NULL,
    request_id UUID NOT NULL,
    operation VARCHAR(40) NOT NULL,
    request_digest BYTEA NOT NULL CHECK (octet_length(request_digest) = 32),
    job_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (user_id, request_id),
    FOREIGN KEY (user_id, job_id, operation)
        REFERENCES focusbuddy.ai_job (user_id, id, operation) ON DELETE RESTRICT
);

CREATE INDEX ix_ai_job_request_job ON focusbuddy.ai_job_request (user_id, job_id, operation);
CREATE INDEX ix_ai_job_result_expiry ON focusbuddy.ai_job (result_expires_at, id)
    WHERE status = 'SUCCEEDED' AND result_purged_at IS NULL;

COMMIT;
