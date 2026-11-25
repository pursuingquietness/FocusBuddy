BEGIN;

DROP INDEX focusbuddy.ix_ai_job_result_expiry;

ALTER TABLE focusbuddy.ai_job
    DROP CONSTRAINT ck_ai_job_operation,
    DROP CONSTRAINT ck_ai_job_schedule,
    DROP CONSTRAINT ck_ai_job_send_intent,
    DROP CONSTRAINT ck_ai_job_state,
    DROP CONSTRAINT ck_ai_job_result_retention,
    ALTER COLUMN status TYPE VARCHAR(20),
    ADD COLUMN agent_conversation_id UUID,
    ADD COLUMN agent_tool_checkpoint JSONB;

ALTER TABLE focusbuddy.ai_job
    ADD CONSTRAINT ck_ai_job_operation
        CHECK (operation IN ('TASK_SUGGESTION', 'SCHEDULE_GENERATE', 'AGENT_CHAT')),
    ADD CONSTRAINT ck_ai_job_schedule CHECK (
        (operation IN ('TASK_SUGGESTION', 'AGENT_CHAT') AND schedule_date IS NULL AND schedule_feedback_event_id IS NULL
            AND schedule_result_version IS NULL AND result_source IS NULL AND provider_outcome IS NULL)
        OR (operation = 'SCHEDULE_GENERATE' AND schedule_date IS NOT NULL AND input_digest IS NOT NULL
            AND (provider_outcome IS NULL OR send_intent_generation IS NOT NULL)
            AND ((status = 'SUCCEEDED' AND schedule_result_version IS NOT NULL AND result_source IS NOT NULL
                     AND provider_outcome IS NOT NULL
                     AND (result_source = 'RULES' OR provider_outcome = 'RESPONSE_OBSERVED'))
                 OR (status <> 'SUCCEEDED' AND schedule_result_version IS NULL AND result_source IS NULL)))
    ),
    ADD CONSTRAINT ck_ai_job_agent CHECK (
        (operation <> 'AGENT_CHAT'
            AND agent_conversation_id IS NULL AND agent_tool_checkpoint IS NULL)
        OR (operation = 'AGENT_CHAT'
            AND agent_conversation_id IS NOT NULL AND input_digest IS NOT NULL
            AND NOT coalescible AND user_admission_required
            AND (agent_tool_checkpoint IS NULL OR (
                status = 'RUNNING' AND send_intent_generation IS NOT NULL
                AND CASE WHEN jsonb_typeof(agent_tool_checkpoint) = 'array'
                    THEN jsonb_array_length(agent_tool_checkpoint) BETWEEN 1 AND 4
                    ELSE FALSE END
            )))
    ),
    ADD CONSTRAINT ck_ai_job_send_intent CHECK (
        (send_intent_generation IS NULL AND send_intent_at IS NULL)
        OR (send_intent_generation IS NOT NULL AND send_intent_at IS NOT NULL
            AND send_intent_generation = generation AND input_digest IS NOT NULL
            AND status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'PARTIALLY_SUCCEEDED'))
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
                                'MODEL_UNAVAILABLE', 'MODEL_TIMEOUT', 'GLOBAL_RATE_LIMITED',
                                'GLOBAL_LIMITER_UNAVAILABLE', 'GLOBAL_PERMIT_EXPIRED')
                 OR (operation = 'TASK_SUGGESTION' AND error_code = 'MODEL_BUSY'
                         AND generation > 1 AND send_intent_generation IS NULL)
                 OR (operation = 'SCHEDULE_GENERATE' AND error_code = 'SCHEDULE_CONFLICT')
                 OR (operation = 'AGENT_CHAT' AND error_code IN (
                         'MODEL_BUSY', 'MODEL_DISCONNECTED', 'CLIENT_DISCONNECTED', 'AGENT_INTERRUPTED',
                         'AGENT_LIMIT_REACHED', 'TOOL_NOT_ALLOWED', 'TOOL_FAILURE', 'INVALID_EVIDENCE',
                         'EVIDENCE_UNAVAILABLE', 'STORAGE_UNAVAILABLE'))))
        OR (status = 'REJECTED' AND lease_until IS NULL AND send_intent_generation IS NULL
            AND finished_at IS NOT NULL AND result IS NULL AND error_code IS NOT NULL
            AND error_code IN ('USER_RATE_LIMITED', 'ADMISSION_DENIED', 'ADMISSION_UNAVAILABLE',
                               'MODEL_BUSY', 'ADMISSION_EXPIRED')
            AND (generation = 0 OR (operation = 'SCHEDULE_GENERATE' AND generation > 1 AND error_code = 'MODEL_BUSY')))
        OR (status = 'PARTIALLY_SUCCEEDED' AND operation = 'AGENT_CHAT'
            AND generation > 0 AND send_intent_generation IS NOT NULL AND lease_until IS NULL
            AND finished_at IS NOT NULL AND error_code IS NOT NULL
            AND error_code IN (
                'GLOBAL_RATE_LIMITED', 'GLOBAL_LIMITER_UNAVAILABLE', 'GLOBAL_PERMIT_EXPIRED',
                'MODEL_TIMEOUT', 'MODEL_DISCONNECTED', 'CLIENT_DISCONNECTED', 'AGENT_INTERRUPTED',
                'PROVIDER_OUTCOME_UNKNOWN', 'MODEL_NOT_SENT', 'INVALID_MODEL_OUTPUT',
                'MODEL_UNAVAILABLE', 'MODEL_BUSY', 'AGENT_LIMIT_REACHED', 'TOOL_NOT_ALLOWED',
                'TOOL_FAILURE', 'INVALID_EVIDENCE', 'EVIDENCE_UNAVAILABLE', 'STORAGE_UNAVAILABLE')
            AND (result IS NULL OR CASE
                WHEN jsonb_typeof(result #> '{reply,toolResults}') = 'array'
                THEN jsonb_array_length(result #> '{reply,toolResults}') BETWEEN 1 AND 4
                ELSE FALSE END))
    ),
    ADD CONSTRAINT ck_ai_job_result_retention CHECK (
        (status IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED')
            AND result_expires_at IS NOT NULL AND result_expires_at > finished_at
            AND ((result IS NOT NULL AND result_purged_at IS NULL)
                 OR (result IS NULL AND result_purged_at IS NOT NULL AND result_purged_at >= result_expires_at)))
        OR (status NOT IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED')
            AND result_expires_at IS NULL AND result_purged_at IS NULL)
    );

ALTER TABLE focusbuddy.ai_job_user_admission
    DROP CONSTRAINT ai_job_user_admission_operation_check,
    ADD CONSTRAINT ai_job_user_admission_operation_check
        CHECK (operation IN ('TASK_SUGGESTION', 'SCHEDULE_GENERATE', 'AGENT_CHAT'));

CREATE INDEX ix_ai_job_result_expiry ON focusbuddy.ai_job (result_expires_at, id)
    WHERE status IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED') AND result_purged_at IS NULL;

COMMIT;
