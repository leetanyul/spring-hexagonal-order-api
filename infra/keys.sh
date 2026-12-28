#!/bin/sh
set -eu
umask 077
generate() {
  if [ ! -s "$1" ]; then
    od -An -N32 -tx1 /dev/urandom | tr -d ' \n' > "$1"
  fi
  test "$(wc -c < "$1")" -eq 64
}
generate /app-keys/database.password
generate /app-keys/signing.key
generate /app-keys/demo.password
generate /db-keys/root.password
cp /app-keys/database.password /db-keys/database.password
chown -R 10001:10001 /app-keys
chown -R 70:70 /db-keys
chmod 700 /app-keys /db-keys
chmod 400 /app-keys/* /db-keys/*
