#!/bin/sh
(
    set -eu
    : "${PGVECTOR_PASSWORD:?Missing runtime database password}"
    : "${FOCUSBUDDY_MIGRATIONS_DIR:?Missing migrations directory}"
    export PGVECTOR_PASSWORD

    # The official entrypoint calls this only when initializing a new volume.
    for version in 001 002 003 004 005 006 007 008 018 019; do
        set -- "$FOCUSBUDDY_MIGRATIONS_DIR"/V"${version}"__*.sql
        test "$#" -eq 1
        test -f "$1"
        psql -X -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --file "$1"
    done

    psql -X -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
\getenv app_password PGVECTOR_PASSWORD
CREATE ROLE focusbuddy_app LOGIN PASSWORD :'app_password';
GRANT CONNECT ON DATABASE sharkat TO focusbuddy_app;
GRANT USAGE ON SCHEMA focusbuddy TO focusbuddy_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA focusbuddy TO focusbuddy_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA focusbuddy TO focusbuddy_app;
SQL
)
