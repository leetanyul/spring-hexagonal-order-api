#!/bin/sh
# 격리된 기본 Compose 프로젝트에서만 실행한다.
set -eu
cd "$(dirname "$0")/.."
test "${ALLOW_LOCAL_LOAD:-}" = 1 || { echo '격리된 로컬에서 ALLOW_LOCAL_LOAD=1 필요' >&2; exit 1; }
DEMO_PASSWORD=$(docker compose exec -T api cat /run/order/demo.password)
export DEMO_PASSWORD
output=$(mktemp)
trap 'rm -f "$output"' EXIT
k6 run --quiet perf/stock.js > "$output" 2>&1 || { cat "$output"; exit 1; }
cat "$output"
id=$(sed -n 's/.*productId=\([a-f0-9-]*\).*/\1/p' "$output" | head -n 1)
test -n "$id"
report=$(docker compose exec -T postgres psql -U postgres -d sandbox_order -v ON_ERROR_STOP=1 -At -v product_id="$id" < perf/audit.sql)
echo "$report"
case "$report" in
  *"|t") echo "주문 및 결제 원장 검증 통과" ;;
  *) exit 1 ;;
esac
