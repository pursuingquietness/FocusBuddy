#!/bin/sh
set -eu

# A fixed-length hex password can be written to Redis configuration without escaping.
case "${REDIS_PASSWORD:-}" in
    ""|*[!0-9a-fA-F]*)
        echo 'Redis requires a 64-character hexadecimal password' >&2
        exit 1
        ;;
esac
if [ "${#REDIS_PASSWORD}" -ne 64 ]; then
    echo 'Redis requires a 64-character hexadecimal password' >&2
    exit 1
fi

umask 077
config=/data/focusbuddy.conf
cat > "$config" <<EOF
bind 0.0.0.0
protected-mode yes
requirepass $REDIS_PASSWORD
maxmemory 64mb
maxmemory-policy noeviction
save ""
appendonly no
EOF
chown redis:redis "$config"
unset REDIS_PASSWORD
exec /usr/local/bin/docker-entrypoint.sh redis-server "$config"
