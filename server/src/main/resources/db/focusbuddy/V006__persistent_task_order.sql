-- Add independent task and step presentation orders. Existing IDs and original step order stay intact.
BEGIN;

ALTER TABLE focusbuddy.app_user
    ADD COLUMN task_order_version BIGINT NOT NULL DEFAULT 0 CHECK (task_order_version >= 0);

ALTER TABLE focusbuddy.task
    ADD COLUMN custom_rank BIGINT CHECK (custom_rank > 0),
    ADD COLUMN random_rank BIGINT CHECK (random_rank > 0),
    ADD COLUMN step_order_version BIGINT NOT NULL DEFAULT 0 CHECK (step_order_version >= 0),
    ADD COLUMN step_flexible_links SMALLINT NOT NULL DEFAULT 0 CHECK (step_flexible_links BETWEEN 0 AND 15),
    ADD COLUMN step_custom_order BIGINT[] CHECK (cardinality(step_custom_order) BETWEEN 2 AND 5),
    ADD COLUMN step_random_order BIGINT[] CHECK (cardinality(step_random_order) BETWEEN 2 AND 5);

CREATE INDEX task_user_custom_rank_idx ON focusbuddy.task
    (user_id, (status NOT IN ('TODO','IN_PROGRESS')),
     (CASE WHEN status NOT IN ('TODO','IN_PROGRESS') THEN id ELSE COALESCE(custom_rank, id) END), id);
CREATE INDEX task_user_random_rank_idx ON focusbuddy.task
    (user_id, (status NOT IN ('TODO','IN_PROGRESS')),
     (CASE WHEN status NOT IN ('TODO','IN_PROGRESS') THEN id ELSE COALESCE(random_rank, id) END), id);

COMMIT;
