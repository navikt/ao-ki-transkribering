# Transkriberit API (Kotlin)

Spring Boot/Kotlin replacement for the Python API in `frontend/`. It is ported route group by
route group against the shared contract in `../contract/` and is not deployed yet.

## Run and test

Requires JDK 21.

```bash
./gradlew test                                     # unit tests
AUTH_REQUIRED=false ./gradlew bootRun              # http://localhost:8080, metrics on :9091
../scripts/contract-kotlin.sh                      # ported contract tests against the built jar
```

`contract-tests.txt` lists the tests from `tests/contract/` the Kotlin API must pass. Add a test
there when its endpoints are ported.

## Configuration

Same environment variables and defaults as the Python API (`AUTH_REQUIRED`, `LLM_BACKEND`,
`LLM_MODELL`, `TRANSKRIPSJON_MODELL`, `TRANSKRIPSJON_SERVICE_URL`). On NAIS, authentication is
always on: Entra ID tokens are validated through Texas (`NAIS_TOKEN_INTROSPECTION_ENDPOINT`), and
owner IDs are computed the same way as in Python so job ownership carries over.

## Ported

- `/isAlive`, `/isReady`
- `/api/config`
- Entra ID authentication and `{"detail": ...}` error bodies
