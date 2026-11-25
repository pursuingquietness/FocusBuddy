BEGIN;

CREATE TABLE focusbuddy.agent_candidate_slot (
    user_id BIGINT NOT NULL REFERENCES focusbuddy.app_user (id) ON DELETE RESTRICT,
    job_id UUID NOT NULL,
    job_operation VARCHAR(40) NOT NULL DEFAULT 'AGENT_CHAT' CHECK (job_operation = 'AGENT_CHAT'),
    slot_no SMALLINT NOT NULL CHECK (slot_no > 0),
    source_generation BIGINT NOT NULL CHECK (source_generation > 0),
    source_batch_id UUID NOT NULL,
    source_call_index INTEGER NOT NULL CHECK (source_call_index > 0),
    action_type VARCHAR(32) NOT NULL DEFAULT 'CREATE_MICRO_TASK' CHECK (action_type = 'CREATE_MICRO_TASK'),
    confirmation_key UUID NOT NULL,
    snapshot_version SMALLINT NOT NULL DEFAULT 1 CHECK (snapshot_version = 1),
    candidate_snapshot JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    snapshot_purged_at TIMESTAMPTZ,

    CONSTRAINT pk_agent_candidate_slot PRIMARY KEY (user_id, job_id, slot_no),
    CONSTRAINT fk_agent_candidate_job FOREIGN KEY (user_id, job_id, job_operation)
        REFERENCES focusbuddy.ai_job (user_id, id, operation) ON DELETE RESTRICT,
    CONSTRAINT uq_agent_candidate_call
        UNIQUE (user_id, job_id, source_generation, source_batch_id, source_call_index),
    CONSTRAINT uq_agent_candidate_confirmation UNIQUE (user_id, action_type, confirmation_key),
    CONSTRAINT ck_agent_candidate_snapshot CHECK (
        CASE
            WHEN candidate_snapshot IS NULL THEN
                snapshot_purged_at IS NOT NULL AND snapshot_purged_at >= created_at
            WHEN jsonb_typeof(candidate_snapshot) = 'object'
                AND jsonb_typeof(candidate_snapshot -> 'steps') = 'array' THEN
                snapshot_purged_at IS NULL
                AND candidate_snapshot ?& ARRAY['title', 'category', 'steps']
                AND (candidate_snapshot - ARRAY['title', 'category', 'steps']) = '{}'::jsonb
                AND jsonb_typeof(candidate_snapshot -> 'title') = 'string'
                AND jsonb_typeof(candidate_snapshot -> 'category') = 'string'
                AND jsonb_array_length(candidate_snapshot -> 'steps') BETWEEN 2 AND 5
            ELSE FALSE
        END
    )
);

COMMIT;
