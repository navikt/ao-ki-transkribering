#!/usr/bin/env bash
# Run the ported contract tests against the Kotlin API (see with-kotlin-api.sh).
set -euo pipefail
cd "$(dirname "$0")/.."

python="${PYTHON:-.venv/bin/python}"
tests=$(grep -Ev '^\s*(#|$)' api/contract-tests.txt | sed 's|^|tests/contract/test_web_calls.py::|')
# shellcheck disable=SC2016,SC2086
scripts/with-kotlin-api.sh sh -c 'CONTRACT_BASE_URL="$API_URL" exec "$0" -m pytest -q "$@"' "$python" $tests
