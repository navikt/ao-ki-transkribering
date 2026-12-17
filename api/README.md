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
there when its endpoints are ported. The script points the API at `tests/contract/fake_model_api.py`,
which gives the same answers as the in-process fakes.

The prompts in `../prompts/` are shared with the Python worker and packaged into the jar at build
time, so the Docker image is built from the repository root:

```bash
docker build -f api/Dockerfile .
```

## Configuration

Same environment variables and defaults as the Python API (`AUTH_REQUIRED`, `LLM_BACKEND`,
`LLM_MODELL`, `TRANSKRIPSJON_MODELL`, `TRANSKRIPSJON_SERVICE_URL`, `AI_PROXY_URL`,
`AI_PROXY_API_KEY`, `OLLAMA_URL`, `MODEL_API_IAM_AUTH`, `MODEL_API_AUDIENCE`,
`REMOTE_DIARIZATION_MODEL`, `ECAPA_MODELL`). On NAIS, authentication is
always on: Entra ID tokens are validated through Texas (`NAIS_TOKEN_INTROSPECTION_ENDPOINT`), and
owner IDs are computed the same way as in Python so job ownership carries over.

## Ported

- `/isAlive`, `/isReady`
- `/api/config`
- `/api/system/status`
- `/api/llm/handlinger`, `/api/llm/referat-scenarier`, `/api/llm/prompt-definitions/{id}`
- Entra ID authentication and `{"detail": ...}` error bodies
