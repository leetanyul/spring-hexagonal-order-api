#!/bin/sh
(
set -eu
export ORDER_DATABASE_PASSWORD="$(cat /run/db-keys/database.password)"
psql -v ON_ERROR_STOP=1 --username postgres --dbname sandbox_order <<'SQL'
\getenv app_password ORDER_DATABASE_PASSWORD
create role sandbox login password :'app_password';
grant connect on database sandbox_order to sandbox;
grant usage, create on schema public to sandbox;
SQL
unset ORDER_DATABASE_PASSWORD
)
