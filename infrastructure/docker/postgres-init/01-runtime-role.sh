#!/bin/sh
set -eu

if [ -z "${HUMANCRAFT_APP_DB_PASSWORD:-}" ] || [ "${#HUMANCRAFT_APP_DB_PASSWORD}" -lt 32 ]; then
  echo "HUMANCRAFT_APP_DB_PASSWORD must contain at least 32 bytes" >&2
  exit 1
fi

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<SQL
DO \$\$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'humancraft_app') THEN
    CREATE ROLE humancraft_app LOGIN PASSWORD '${HUMANCRAFT_APP_DB_PASSWORD}' NOSUPERUSER NOBYPASSRLS;
  ELSE
    ALTER ROLE humancraft_app LOGIN PASSWORD '${HUMANCRAFT_APP_DB_PASSWORD}' NOSUPERUSER NOBYPASSRLS;
  END IF;
END;
\$\$;
SQL
