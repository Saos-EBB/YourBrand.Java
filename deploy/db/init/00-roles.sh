#!/usr/bin/env bash
# Legt die beiden Login-Rollen an und sperrt die DB für alle anderen.
# Läuft einmal beim ersten Start des Containers (docker-entrypoint-initdb.d),
# genauso in den Tests. Passwörter nur als psql-Variablen, nie per String-Bau.
set -euo pipefail

: "${YB_DB_MIGRATOR_PASSWORD:?fehlt}"
: "${YB_DB_APP_PASSWORD:?fehlt}"

psql -v ON_ERROR_STOP=1 \
    --username "$POSTGRES_USER" \
    --dbname yb \
    -v migrator_pw="$YB_DB_MIGRATOR_PASSWORD" \
    -v app_pw="$YB_DB_APP_PASSWORD" <<'SQL'
CREATE ROLE yb_migrator LOGIN CREATEROLE NOINHERIT PASSWORD :'migrator_pw';
CREATE ROLE yb_app LOGIN NOINHERIT PASSWORD :'app_pw';
ALTER DATABASE yb OWNER TO yb_migrator;
REVOKE ALL ON DATABASE yb FROM PUBLIC;
GRANT CONNECT ON DATABASE yb TO yb_app;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
SQL
