BEGIN;

ALTER TABLE focusbuddy.ai_job_request
    ADD COLUMN request_digest_version SMALLINT NOT NULL DEFAULT 1
    CHECK (request_digest_version IN (1, 2));

ALTER TABLE focusbuddy.ai_job
    ADD COLUMN input_digest BYTEA CHECK (octet_length(input_digest) = 32),
    ADD COLUMN coalescible BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN send_intent_generation BIGINT,
    ADD COLUMN send_intent_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_ai_job_coalescible CHECK (NOT coalescible OR input_digest IS NOT NULL),
    ADD CONSTRAINT ck_ai_job_send_intent CHECK (
        (send_intent_generation IS NULL AND send_intent_at IS NULL)
        OR (send_intent_generation IS NOT NULL AND send_intent_at IS NOT NULL
            AND send_intent_generation = generation AND input_digest IS NOT NULL
            AND status IN ('RUNNING', 'SUCCEEDED', 'FAILED'))
    ),
    DROP CONSTRAINT ck_ai_job_state,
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
                 OR (error_code = 'MODEL_BUSY' AND generation > 1 AND send_intent_generation IS NULL)))
        OR (status = 'REJECTED' AND generation = 0 AND lease_until IS NULL
            AND finished_at IS NOT NULL AND result IS NULL AND error_code IS NOT NULL
            AND error_code IN ('ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'MODEL_BUSY', 'ADMISSION_EXPIRED'))
    );

CREATE UNIQUE INDEX uq_ai_job_active_input ON focusbuddy.ai_job (user_id, operation, input_digest)
    WHERE coalescible AND status IN ('PENDING', 'RUNNING');

COMMIT;
