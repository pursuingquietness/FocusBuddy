BEGIN;

ALTER TABLE focusbuddy.agent_candidate_slot
    ADD CONSTRAINT uq_agent_candidate_ledger_source
    UNIQUE (user_id, job_id, slot_no, source_generation, action_type, confirmation_key);

CREATE TABLE focusbuddy.agent_task_confirmation (
    user_id BIGINT NOT NULL,
    action_type VARCHAR(32) NOT NULL CHECK (action_type = 'CREATE_MICRO_TASK'),
    confirmation_key UUID NOT NULL,
    confirmed_command_fingerprint VARCHAR(64) NOT NULL
        CHECK (confirmed_command_fingerprint ~ '^[0-9a-f]{64}$'),
    operation_id VARCHAR(64) NOT NULL
        CHECK (operation_id ~ '^[0-9a-f]{64}$'),
    source_job_id UUID NOT NULL,
    source_job_operation VARCHAR(40) NOT NULL DEFAULT 'AGENT_CHAT'
        CHECK (source_job_operation = 'AGENT_CHAT'),
    source_slot_no SMALLINT NOT NULL,
    source_generation BIGINT NOT NULL,
    original_task_id BIGINT NOT NULL CHECK (original_task_id > 0),
    live_task_id BIGINT,
    tool_result_version SMALLINT NOT NULL DEFAULT 1 CHECK (tool_result_version = 1),
    tool_result JSONB,
    confirmed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    invalidated_at TIMESTAMPTZ,
    PRIMARY KEY (user_id, action_type, confirmation_key),
    CONSTRAINT uq_agent_task_confirmation_operation UNIQUE (operation_id),
    CONSTRAINT fk_agent_task_confirmation_slot
        FOREIGN KEY (user_id, source_job_id, source_slot_no,
                     source_generation, action_type, confirmation_key)
        REFERENCES focusbuddy.agent_candidate_slot
                   (user_id, job_id, slot_no, source_generation, action_type, confirmation_key)
        ON DELETE RESTRICT,
    CONSTRAINT fk_agent_task_confirmation_job
        FOREIGN KEY (user_id, source_job_id, source_job_operation)
        REFERENCES focusbuddy.ai_job (user_id, id, operation) ON DELETE RESTRICT,
    CONSTRAINT fk_agent_task_confirmation_live_task
        FOREIGN KEY (live_task_id, user_id)
        REFERENCES focusbuddy.task (id, user_id) ON DELETE SET NULL (live_task_id),
    CONSTRAINT ck_agent_task_confirmation_result CHECK (
        (CASE WHEN live_task_id IS NULL THEN
            tool_result IS NULL AND invalidated_at IS NOT NULL
        ELSE
            live_task_id = original_task_id AND invalidated_at IS NULL
            AND jsonb_typeof(tool_result) = 'object'
            AND tool_result ->> 'toolName' = 'create_micro_task'
            AND jsonb_typeof(tool_result -> 'result') = 'object'
            AND tool_result #>> '{result,code}' = 'SAVED'
            AND jsonb_typeof(tool_result #> '{result,task}') = 'object'
            AND tool_result #> '{result,task,id}' = to_jsonb(original_task_id)
        END) IS TRUE
    )
);

CREATE INDEX ix_agent_task_confirmation_source
    ON focusbuddy.agent_task_confirmation (user_id, source_job_id);
CREATE INDEX ix_agent_task_confirmation_live_task
    ON focusbuddy.agent_task_confirmation (live_task_id, user_id)
    WHERE live_task_id IS NOT NULL;

-- Use a single-quoted body so JDBC migration fixtures keep the body in one statement.
CREATE FUNCTION focusbuddy.invalidate_agent_task_confirmation()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog
AS '
BEGIN
    IF OLD.live_task_id IS NOT NULL AND NEW.live_task_id IS NULL THEN
        NEW.tool_result := NULL;
        NEW.invalidated_at := clock_timestamp();
    END IF;
    RETURN NEW;
END;
';

CREATE TRIGGER trg_agent_task_confirmation_invalidate
    BEFORE UPDATE OF live_task_id ON focusbuddy.agent_task_confirmation
    FOR EACH ROW
    EXECUTE FUNCTION focusbuddy.invalidate_agent_task_confirmation();

COMMIT;
