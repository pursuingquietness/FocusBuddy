BEGIN;

CREATE TABLE focusbuddy.ai_job_usage_round (
    job_id UUID NOT NULL,
    round SMALLINT NOT NULL CHECK (round BETWEEN 1 AND 20),
    user_id BIGINT NOT NULL,
    operation VARCHAR(40) NOT NULL,
    model VARCHAR(80),
    provider_outcome VARCHAR(20) NOT NULL CHECK (provider_outcome IN ('NOT_SENT', 'UNKNOWN', 'RESPONSE_OBSERVED')),
    usage_status VARCHAR(16) NOT NULL CHECK (usage_status IN ('ACTUAL', 'PARTIAL', 'MISSING', 'NOT_SENT')),
    estimable_missing BOOLEAN NOT NULL DEFAULT FALSE,
    prompt_tokens INTEGER CHECK (prompt_tokens IS NULL OR prompt_tokens >= 0),
    completion_tokens INTEGER CHECK (completion_tokens IS NULL OR completion_tokens >= 0),
    total_tokens INTEGER CHECK (total_tokens IS NULL OR total_tokens >= 0),
    failure_category VARCHAR(32),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (job_id, round),
    FOREIGN KEY (user_id, job_id, operation)
        REFERENCES focusbuddy.ai_job (user_id, id, operation) ON DELETE RESTRICT,
    CONSTRAINT ck_ai_job_usage_round_state CHECK (
        (usage_status = 'NOT_SENT' AND provider_outcome = 'NOT_SENT' AND NOT estimable_missing
            AND prompt_tokens IS NULL AND completion_tokens IS NULL AND total_tokens IS NULL)
        OR (usage_status = 'ACTUAL' AND provider_outcome <> 'NOT_SENT' AND NOT estimable_missing
            AND prompt_tokens IS NOT NULL AND completion_tokens IS NOT NULL AND total_tokens IS NOT NULL)
        OR (usage_status = 'PARTIAL' AND provider_outcome <> 'NOT_SENT'
            AND (prompt_tokens IS NOT NULL OR completion_tokens IS NOT NULL OR total_tokens IS NOT NULL)
            AND NOT (prompt_tokens IS NOT NULL AND completion_tokens IS NOT NULL AND total_tokens IS NOT NULL))
        OR (usage_status = 'MISSING' AND provider_outcome <> 'NOT_SENT'
            AND prompt_tokens IS NULL AND completion_tokens IS NULL AND total_tokens IS NULL)
    )
);

CREATE TABLE focusbuddy.ai_job_usage_summary (
    job_id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    operation VARCHAR(40) NOT NULL,
    usage_status VARCHAR(16) NOT NULL CHECK (usage_status IN ('ACTUAL', 'ESTIMATED', 'UNKNOWN', 'NOT_SENT')),
    actual_prompt_tokens INTEGER NOT NULL DEFAULT 0 CHECK (actual_prompt_tokens >= 0),
    actual_completion_tokens INTEGER NOT NULL DEFAULT 0 CHECK (actual_completion_tokens >= 0),
    actual_total_tokens INTEGER NOT NULL DEFAULT 0 CHECK (actual_total_tokens >= 0),
    estimated_total_tokens INTEGER NOT NULL DEFAULT 0 CHECK (estimated_total_tokens >= 0),
    estimate_baseline_tokens INTEGER CHECK (estimate_baseline_tokens IS NULL OR estimate_baseline_tokens >= 0),
    estimate_sample_count SMALLINT NOT NULL DEFAULT 0 CHECK (estimate_sample_count >= 0),
    total_rounds SMALLINT NOT NULL DEFAULT 0 CHECK (total_rounds >= 0),
    actual_rounds SMALLINT NOT NULL DEFAULT 0 CHECK (actual_rounds >= 0),
    missing_rounds SMALLINT NOT NULL DEFAULT 0 CHECK (missing_rounds >= 0),
    estimated_at TIMESTAMPTZ,
    estimate_replaced_at TIMESTAMPTZ,
    finalized_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (user_id, job_id, operation)
        REFERENCES focusbuddy.ai_job (user_id, id, operation) ON DELETE RESTRICT,
    CONSTRAINT ck_ai_job_usage_summary_state CHECK (
        (usage_status = 'NOT_SENT'
            AND actual_prompt_tokens = 0 AND actual_completion_tokens = 0 AND actual_total_tokens = 0
            AND estimated_total_tokens = 0 AND estimate_baseline_tokens IS NULL AND estimate_sample_count = 0
            AND actual_rounds = 0 AND missing_rounds = 0
            AND estimated_at IS NULL AND estimate_replaced_at IS NULL)
        OR (usage_status = 'ACTUAL'
            AND estimated_total_tokens = 0 AND missing_rounds = 0 AND actual_rounds > 0
            AND ((estimated_at IS NULL AND estimate_replaced_at IS NULL
                  AND estimate_baseline_tokens IS NULL AND estimate_sample_count = 0)
                 OR (estimated_at IS NOT NULL AND estimate_replaced_at IS NOT NULL
                     AND estimate_baseline_tokens IS NOT NULL AND estimate_sample_count > 0)))
        OR (usage_status = 'ESTIMATED'
            AND missing_rounds > 0 AND estimate_baseline_tokens IS NOT NULL
            AND estimate_sample_count > 0 AND estimated_at IS NOT NULL
            AND estimate_replaced_at IS NULL
            AND estimated_total_tokens = GREATEST(0, estimate_baseline_tokens - actual_total_tokens))
        OR (usage_status = 'UNKNOWN'
            AND missing_rounds > 0 AND estimated_total_tokens = 0
            AND ((estimated_at IS NULL AND estimate_replaced_at IS NULL
                  AND estimate_baseline_tokens IS NULL AND estimate_sample_count = 0)
                 OR (estimated_at IS NOT NULL AND estimate_replaced_at IS NOT NULL
                     AND estimate_baseline_tokens IS NOT NULL AND estimate_sample_count > 0)))
    )
);

CREATE INDEX ix_ai_job_usage_round_owner
    ON focusbuddy.ai_job_usage_round (user_id, job_id, round);

-- Physically exclude estimated, unknown, not-sent, and partially interrupted jobs from the historical average pool.
CREATE INDEX ix_ai_job_usage_actual_history
    ON focusbuddy.ai_job_usage_summary (user_id, operation, finalized_at DESC, job_id)
    WHERE usage_status = 'ACTUAL' AND missing_rounds = 0 AND actual_rounds > 0 AND actual_rounds = total_rounds;

COMMIT;
