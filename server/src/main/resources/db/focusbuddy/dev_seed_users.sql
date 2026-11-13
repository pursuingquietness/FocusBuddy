-- Manual local development seed, not a migration or an automatic initializer.
-- Verify the target first; run only once against an EMPTY app_user table.
-- Save the returned IDs and configure one as FOCUSBUDDY_DEV_USER_ID.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '15s';

DO $$
BEGIN
    IF current_database() <> 'sharkat'
       OR inet_server_addr() IS DISTINCT FROM '127.0.0.1'::inet THEN
        RAISE EXCEPTION 'Seed requires the agreed loopback sharkat database';
    END IF;
END;
$$;

LOCK TABLE focusbuddy.app_user IN SHARE ROW EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM focusbuddy.app_user) THEN
        RAISE EXCEPTION 'app_user is not empty; reuse existing IDs instead of repeating the seed';
    END IF;
END;
$$;

INSERT INTO focusbuddy.app_user (display_name, status)
VALUES ('FocusBuddy Local A', 'ACTIVE'), ('FocusBuddy Local B', 'ACTIVE')
RETURNING id, display_name, status;
COMMIT;
