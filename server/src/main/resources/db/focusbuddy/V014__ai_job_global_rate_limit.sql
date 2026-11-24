BEGIN;

ALTER TABLE focusbuddy.ai_job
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
                                'MODEL_UNAVAILABLE', 'MODEL_TIMEOUT', 'GLOBAL_RATE_LIMITED',
                                'GLOBAL_LIMITER_UNAVAILABLE', 'GLOBAL_PERMIT_EXPIRED')
                 OR (operation = 'TASK_SUGGESTION' AND error_code = 'MODEL_BUSY'
                         AND generation > 1 AND send_intent_generation IS NULL)
                 OR (operation = 'SCHEDULE_GENERATE' AND error_code = 'SCHEDULE_CONFLICT')))
        OR (status = 'REJECTED' AND lease_until IS NULL AND send_intent_generation IS NULL
            AND finished_at IS NOT NULL AND result IS NULL AND error_code IS NOT NULL
            AND error_code IN ('USER_RATE_LIMITED', 'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE',
                               'MODEL_BUSY', 'ADMISSION_EXPIRED')
            AND (generation = 0 OR (operation = 'SCHEDULE_GENERATE' AND generation > 1 AND error_code = 'MODEL_BUSY')))
    );

COMMIT;
