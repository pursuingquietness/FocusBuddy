-- FocusBuddy core schema V001, PostgreSQL 16.
-- Manual execution only; this file does not configure Flyway or Spring SQL initialization.
-- Verify the target database first. Use psql -X -v ON_ERROR_STOP=1 -f <this-file>.
-- Creates only the focusbuddy schema; existing vector data is not modified.
-- Schema/table collisions intentionally fail instead of hiding schema drift.

BEGIN;

CREATE SCHEMA focusbuddy;

CREATE TABLE focusbuddy.app_user (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    display_name VARCHAR(80) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_app_user_name CHECK (display_name ~ '[^[:space:]]'),
    CONSTRAINT ck_app_user_status CHECK (status IN ('ACTIVE', 'DISABLED')),
    CONSTRAINT ck_app_user_time CHECK (updated_at >= created_at)
);

CREATE TABLE focusbuddy.task (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    client_request_id UUID NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL,
    title VARCHAR(200) NOT NULL,
    category VARCHAR(64) NOT NULL DEFAULT 'general',
    status VARCHAR(16) NOT NULL DEFAULT 'TODO',
    completed_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_task_owner UNIQUE (id, user_id),
    CONSTRAINT uq_task_request UNIQUE (user_id, client_request_id),
    CONSTRAINT ck_task_request_fingerprint CHECK (
        request_fingerprint ~ '^[0-9a-f]{64}$'
    ),
    CONSTRAINT fk_task_user FOREIGN KEY (user_id)
        REFERENCES focusbuddy.app_user (id) ON DELETE RESTRICT,
    CONSTRAINT ck_task_title CHECK (title ~ '[^[:space:]]'),
    CONSTRAINT ck_task_category CHECK (category ~ '[^[:space:]]'),
    CONSTRAINT ck_task_status CHECK (
        status IN ('TODO', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED')
    ),
    CONSTRAINT ck_task_completion CHECK (
        (status = 'COMPLETED') = (completed_at IS NOT NULL)
    ),
    CONSTRAINT ck_task_completed_time CHECK (
        completed_at IS NULL OR completed_at >= created_at
    ),
    CONSTRAINT ck_task_version CHECK (version >= 0),
    CONSTRAINT ck_task_time CHECK (updated_at >= created_at)
);

CREATE TABLE focusbuddy.task_step (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    step_order SMALLINT NOT NULL,
    description VARCHAR(500) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'TODO',
    completed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_task_step_owner UNIQUE (id, task_id, user_id),
    CONSTRAINT uq_task_step_order UNIQUE (task_id, step_order)
        DEFERRABLE INITIALLY IMMEDIATE,
    CONSTRAINT fk_task_step_owner FOREIGN KEY (task_id, user_id)
        REFERENCES focusbuddy.task (id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_task_step_order CHECK (step_order BETWEEN 1 AND 5),
    CONSTRAINT ck_task_step_description CHECK (description ~ '[^[:space:]]'),
    CONSTRAINT ck_task_step_status CHECK (status IN ('TODO', 'COMPLETED')),
    CONSTRAINT ck_task_step_completion CHECK (
        (status = 'COMPLETED') = (completed_at IS NOT NULL)
    ),
    CONSTRAINT ck_task_step_completed_time CHECK (
        completed_at IS NULL OR completed_at >= created_at
    ),
    CONSTRAINT ck_task_step_time CHECK (updated_at >= created_at)
);

CREATE TABLE focusbuddy.focus_session (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    step_id BIGINT,
    status VARCHAR(16) NOT NULL DEFAULT 'CREATED',
    duration_seconds INTEGER NOT NULL,
    start_at TIMESTAMPTZ,
    due_at TIMESTAMPTZ,
    remaining_seconds INTEGER,
    ended_at TIMESTAMPTZ,
    end_reason VARCHAR(24),
    start_request_id UUID,
    start_request_fingerprint VARCHAR(64),
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_focus_session_owner UNIQUE (id, task_id, user_id),
    CONSTRAINT uq_focus_session_start_request UNIQUE (user_id, start_request_id),
    CONSTRAINT ck_focus_session_start_request CHECK (
        (start_at IS NULL AND start_request_id IS NULL
            AND start_request_fingerprint IS NULL)
        OR (start_at IS NOT NULL AND start_request_id IS NOT NULL
            AND start_request_fingerprint IS NOT NULL
            AND start_request_fingerprint ~ '^[0-9a-f]{64}$')
    ),
    CONSTRAINT fk_focus_session_owner FOREIGN KEY (task_id, user_id)
        REFERENCES focusbuddy.task (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_focus_session_step FOREIGN KEY (step_id, task_id, user_id)
        REFERENCES focusbuddy.task_step (id, task_id, user_id)
        ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT ck_focus_session_status CHECK (
        status IN ('CREATED', 'RUNNING', 'PAUSED', 'ENDED', 'CANCELLED')
    ),
    CONSTRAINT ck_focus_session_duration CHECK (
        duration_seconds BETWEEN 60 AND 7200
    ),
    CONSTRAINT ck_focus_session_remaining CHECK (
        remaining_seconds IS NULL
        OR remaining_seconds BETWEEN 0 AND duration_seconds
    ),
    CONSTRAINT ck_focus_session_version CHECK (version >= 0),
    CONSTRAINT ck_focus_session_time CHECK (
        updated_at >= created_at
        AND (start_at IS NULL OR start_at >= created_at)
        AND (due_at IS NULL OR (start_at IS NOT NULL AND due_at > start_at))
        AND (ended_at IS NULL OR ended_at >= created_at)
        AND (ended_at IS NULL OR start_at IS NULL OR ended_at >= start_at)
    ),
    CONSTRAINT ck_focus_session_shape CHECK (
        (status = 'CREATED'
            AND start_at IS NULL AND due_at IS NULL
            AND remaining_seconds IS NOT NULL
            AND remaining_seconds = duration_seconds
            AND ended_at IS NULL AND end_reason IS NULL)
        OR (status = 'RUNNING'
            AND start_at IS NOT NULL AND due_at IS NOT NULL
            AND remaining_seconds IS NULL
            AND ended_at IS NULL AND end_reason IS NULL)
        OR (status = 'PAUSED'
            AND start_at IS NOT NULL AND due_at IS NULL
            AND remaining_seconds IS NOT NULL AND remaining_seconds > 0
            AND ended_at IS NULL AND end_reason IS NULL)
        OR (status = 'ENDED'
            AND start_at IS NOT NULL AND due_at IS NULL
            AND remaining_seconds IS NOT NULL AND ended_at IS NOT NULL
            AND end_reason IS NOT NULL
            AND end_reason IN ('EXPIRED', 'USER_ENDED')
            AND (end_reason <> 'EXPIRED' OR remaining_seconds = 0))
        OR (status = 'CANCELLED'
            AND due_at IS NULL AND remaining_seconds IS NOT NULL
            AND ended_at IS NOT NULL AND end_reason IS NOT NULL
            AND end_reason = 'USER_CANCELLED')
    )
);

CREATE TABLE focusbuddy.task_event (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    task_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    session_id BIGINT,
    event_type VARCHAR(40) NOT NULL,
    actor_type VARCHAR(16) NOT NULL,
    payload_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_task_event_owner FOREIGN KEY (task_id, user_id)
        REFERENCES focusbuddy.task (id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_task_event_session FOREIGN KEY (session_id, task_id, user_id)
        REFERENCES focusbuddy.focus_session (id, task_id, user_id)
        ON DELETE CASCADE,
    CONSTRAINT ck_task_event_type CHECK (event_type IN (
        'TASK_CREATED', 'TASK_UPDATED', 'TASK_COMPLETED', 'TASK_CANCELLED',
        'STEP_COMPLETED', 'STEP_REOPENED',
        'SESSION_CREATED', 'SESSION_STARTED', 'SESSION_PAUSED',
        'SESSION_RESUMED', 'SESSION_ENDED', 'SESSION_CANCELLED',
        'USER_REPORTED_STARTED', 'USER_REPORTED_NOT_STARTED'
    )),
    CONSTRAINT ck_task_event_actor CHECK (actor_type IN ('USER', 'SYSTEM')),
    CONSTRAINT ck_task_event_payload CHECK (jsonb_typeof(payload_json) = 'object'),
    CONSTRAINT ck_task_event_session_required CHECK (
        event_type NOT IN (
            'SESSION_CREATED', 'SESSION_STARTED', 'SESSION_PAUSED',
            'SESSION_RESUMED', 'SESSION_ENDED', 'SESSION_CANCELLED'
        ) OR session_id IS NOT NULL
    ),
    CONSTRAINT ck_task_created_no_session CHECK (
        event_type <> 'TASK_CREATED' OR session_id IS NULL
    )
);

CREATE INDEX ix_task_user_recent
    ON focusbuddy.task (user_id, created_at DESC, id DESC);
CREATE INDEX ix_task_user_category_recent
    ON focusbuddy.task (user_id, category, created_at DESC, id DESC);
CREATE INDEX ix_focus_session_task_recent
    ON focusbuddy.focus_session (task_id, created_at DESC, id DESC);
CREATE INDEX ix_focus_session_step
    ON focusbuddy.focus_session (step_id) WHERE step_id IS NOT NULL;
CREATE INDEX ix_focus_session_running_due
    ON focusbuddy.focus_session (due_at, id) WHERE status = 'RUNNING';
CREATE UNIQUE INDEX uq_focus_session_user_active
    ON focusbuddy.focus_session (user_id)
    WHERE status IN ('RUNNING', 'PAUSED');
CREATE INDEX ix_task_event_user_recent
    ON focusbuddy.task_event (user_id, created_at DESC, id DESC);
CREATE INDEX ix_task_event_task_recent
    ON focusbuddy.task_event (task_id, created_at DESC, id DESC);
CREATE INDEX ix_task_event_session
    ON focusbuddy.task_event (session_id) WHERE session_id IS NOT NULL;

COMMIT;
