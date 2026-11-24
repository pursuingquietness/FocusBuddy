BEGIN;

ALTER TABLE focusbuddy.ai_job
    ADD COLUMN schedule_date DATE,
    ADD COLUMN schedule_feedback_event_id BIGINT CHECK (schedule_feedback_event_id > 0),
    ADD COLUMN schedule_result_version BIGINT CHECK (schedule_result_version > 0),
    ADD COLUMN result_source VARCHAR(5) CHECK (result_source IN ('QWEN', 'RULES')),
    ADD COLUMN provider_outcome VARCHAR(20) CHECK (provider_outcome IN ('NOT_SENT', 'UNKNOWN', 'RESPONSE_OBSERVED')),
    DROP CONSTRAINT ai_job_operation_check,
    DROP CONSTRAINT ai_job_error_code_check,
    DROP CONSTRAINT ck_ai_job_state,
    ADD CONSTRAINT ck_ai_job_operation CHECK (operation IN ('TASK_SUGGESTION', 'SCHEDULE_GENERATE')),
    ADD CONSTRAINT ck_ai_job_schedule CHECK (
        (operation = 'TASK_SUGGESTION' AND schedule_date IS NULL AND schedule_feedback_event_id IS NULL
            AND schedule_result_version IS NULL AND result_source IS NULL AND provider_outcome IS NULL)
        OR (operation = 'SCHEDULE_GENERATE' AND schedule_date IS NOT NULL AND input_digest IS NOT NULL
            AND (provider_outcome IS NULL OR send_intent_generation IS NOT NULL)
            AND ((status = 'SUCCEEDED' AND schedule_result_version IS NOT NULL AND result_source IS NOT NULL
                     AND provider_outcome IS NOT NULL
                     AND (result_source = 'RULES' OR provider_outcome = 'RESPONSE_OBSERVED'))
                 OR (status <> 'SUCCEEDED' AND schedule_result_version IS NULL AND result_source IS NULL)))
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
            AND error_code IN ('ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE', 'MODEL_BUSY', 'ADMISSION_EXPIRED')
            AND (generation = 0 OR (operation = 'SCHEDULE_GENERATE' AND generation > 1 AND error_code = 'MODEL_BUSY')))
    );

-- A copied schedule request key must not be accepted as a new schedule operation by a different owner.
CREATE UNIQUE INDEX uq_ai_schedule_request_id ON focusbuddy.ai_job_request (request_id)
    WHERE operation = 'SCHEDULE_GENERATE';

CREATE INDEX ix_ai_job_schedule_result ON focusbuddy.ai_job (user_id, schedule_date, schedule_result_version)
    WHERE operation = 'SCHEDULE_GENERATE' AND status = 'SUCCEEDED';

COMMIT;
