#!/usr/bin/env bash
# Run the web/ browser tests against the Kotlin API (see with-kotlin-api.sh).
set -euo pipefail
cd "$(dirname "$0")/.."

scripts/with-kotlin-api.sh sh -c 'cd web && exec npx playwright test "$@"' sh "$@"
