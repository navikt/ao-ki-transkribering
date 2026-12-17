#!/usr/bin/env bash
# Build the Kotlin API, start it with authentication off against a fake model API, and run the ported
# contract tests against it.
set -euo pipefail
cd "$(dirname "$0")/.."

port="${CONTRACT_PORT:-18080}"
models_port="$((port + 2))"
python="${PYTHON:-.venv/bin/python}"
(cd api && ./gradlew bootJar -q)

"$python" tests/contract/fake_model_api.py "$models_port" &
models_pid=$!
AUTH_REQUIRED=false PORT="$port" METRICS_PORT="$((port + 1))" LLM_BACKEND=openai \
  AI_PROXY_URL="http://127.0.0.1:$models_port" TRANSKRIPSJON_SERVICE_URL="http://127.0.0.1:$models_port" \
  java -jar api/build/libs/app.jar >api/build/contract-api.log 2>&1 &
pid=$!
trap 'kill "$pid" "$models_pid" 2>/dev/null || true' EXIT
for _ in $(seq 60); do
  curl -sf "http://localhost:$port/isAlive" >/dev/null && break
  kill -0 "$pid" 2>/dev/null || { cat api/build/contract-api.log; exit 1; }
  sleep 1
done

tests=$(grep -Ev '^\s*(#|$)' api/contract-tests.txt | sed 's|^|tests/contract/test_web_calls.py::|')
# shellcheck disable=SC2086
CONTRACT_BASE_URL="http://localhost:$port" "$python" -m pytest -q $tests
