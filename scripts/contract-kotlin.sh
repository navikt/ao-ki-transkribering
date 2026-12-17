#!/usr/bin/env bash
# Build the Kotlin API, start it with authentication off and run the ported contract tests against it.
set -euo pipefail
cd "$(dirname "$0")/.."

port="${CONTRACT_PORT:-18080}"
python="${PYTHON:-.venv/bin/python}"
(cd api && ./gradlew bootJar -q)

AUTH_REQUIRED=false PORT="$port" METRICS_PORT="$((port + 1))" java -jar api/build/libs/app.jar >api/build/contract-api.log 2>&1 &
pid=$!
trap 'kill "$pid" 2>/dev/null || true' EXIT
for _ in $(seq 60); do
  curl -sf "http://localhost:$port/isAlive" >/dev/null && break
  kill -0 "$pid" 2>/dev/null || { cat api/build/contract-api.log; exit 1; }
  sleep 1
done

tests=$(grep -Ev '^\s*(#|$)' api/contract-tests.txt | sed 's|^|tests/contract/test_web_calls.py::|')
# shellcheck disable=SC2086
CONTRACT_BASE_URL="http://localhost:$port" "$python" -m pytest -q $tests
