#!/usr/bin/env bash
# Legt die beiden Login-Rollen an und sperrt die DB für alle anderen.
# Läuft einmal beim ersten Start des Containers (docker-entrypoint-initdb.d),
# genauso in den Tests. Passwörter nur als psql-Variablen, nie per String-Bau.
set -euo pipefail

: "${YB_DB_MIGRATOR_PASSWORD:?fehlt}"
: "${YB_DB_KERNEL_PASSWORD:?fehlt}"

psql -v ON_ERROR_STOP=1 \
    --username "$POSTGRES_USER" \
    --dbname yb \
    -v migrator_pw="$YB_DB_MIGRATOR_PASSWORD" \
    -v kernel_pw="$YB_DB_KERNEL_PASSWORD" <<'SQL'
CREATE ROLE yb_migrator LOGIN CREATEROLE NOINHERIT PASSWORD :'migrator_pw';
CREATE ROLE yb_kernel LOGIN NOINHERIT PASSWORD :'kernel_pw';
ALTER DATABASE yb OWNER TO yb_migrator;
REVOKE ALL ON DATABASE yb FROM PUBLIC;
GRANT CONNECT ON DATABASE yb TO yb_kernel;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
-- Erweiterungen für alle Module lesbar, aber nur vom Superuser installierbar (earthdistance ist nicht trusted).
-- Eigenes Schema ext: Module rufen schema-qualifiziert auf (ext.ll_to_earth, ext.earth_distance).
CREATE SCHEMA ext;
CREATE EXTENSION cube SCHEMA ext;
CREATE EXTENSION earthdistance SCHEMA ext;
GRANT USAGE ON SCHEMA ext TO PUBLIC;
SQL
