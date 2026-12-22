# Transkriberit API (Kotlin)

Spring Boot/Kotlin replacement for the Python API in `frontend/`. It is ported route group by
route group against the shared contract in `../contract/` and is not deployed yet.

## Run and test

Requires JDK 21.

```bash
./gradlew test                                     # unit tests
AUTH_REQUIRED=false ./gradlew bootRun              # http://localhost:8080, metrics on :9091
../scripts/contract-kotlin.sh                      # ported contract tests against the built jar
../scripts/e2e-kotlin.sh                           # web/ browser tests against the built jar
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
`REMOTE_DIARIZATION_MODEL`, `ECAPA_MODELL`, `TRANSKRIPSJON_API_PATH`, `TRANSKRIPSJON_API_KEY`,
`JOB_RETENTION_SECONDS`, `LLM_CONTEXT_TOKENS`, `LLM_NUM_CTX`, `OLLAMA_NUM_CTX`, `FEEDBACK_BUCKET`,
`FEEDBACK_ALLOWED_ORIGINS`, `WEB_ALLOWED_ORIGINS`, `ACCESS_PASSWORD_REQUIRED`, `ACCESS_PASSWORD`,
`ACCESS_SESSION_KEY`, `NAIS_APP_IMAGE`, `LANGFUSE_ENABLED`, `LANGFUSE_BASE_URL`, `LANGFUSE_PUBLIC_KEY`,
`LANGFUSE_SECRET_KEY`, `LANGFUSE_ENVIRONMENT`, `LANGFUSE_RELEASE`). On NAIS, authentication is
always on: Entra ID tokens are validated through Texas (`NAIS_TOKEN_INTROSPECTION_ENDPOINT`), and
owner IDs are computed the same way as in Python so job ownership carries over.

Feedback is stored in `FEEDBACK_BUCKET` through the GCS JSON API with application default credentials.
Without a bucket, `/api/feedback/config` reports feedback as off. CORS is enabled only when
`WEB_ALLOWED_ORIGINS` is set.

Audio is decoded with `ffmpeg`, which must be on `PATH`. The Docker image installs it. Batch jobs,
summary jobs and recording sessions are kept in memory, so the API must run as a single replica, like the
Python API.

## Ported

- `/isAlive`, `/isReady`
- `/api/config`
- `/api/system/status`
- `/api/llm/handlinger`, `/api/llm/referat-scenarier`, `/api/llm/prompt-definitions/{id}`
- `POST /api/transkriber`, `/api/status/{jobb_id}`, `/api/resultat/{jobb_id}`
- `POST /api/recordings/{key}/chunks/{sequence}`
- `POST /api/llm/handlinger/{handling_id}/jobber/{jobb_id}`, `/api/llm/jobber/{jobb_id}`, with
  the summary engine checked against `tests/golden/`
- `POST /api/diagnostics/{usage,recording-close,recording-capture}`
- `GET /api/feedback/config`, `PUT /api/feedback/{submission_id}`
- The password gate (`/login`, `/logout`, session cookie), without the WebSocket handling the Python
  API has, since `web/` uploads recordings in chunks
- Entra ID authentication and `{"detail": ...}` error bodies
- Langfuse tracing (`LANGFUSE_*`): `summary` and `llm_call` spans with the same allowlisted attributes the
  Python SDK exports, sent over OTLP from an isolated tracer provider, and the feedback usefulness score

## Deploy

`.nais/api-dev.yaml` and `.nais/api-prod.yaml` deploy the API as `ao-ki-transkribering-api`, beside the Python
API, with its own feedback bucket. In `.github/workflows/deploy.yml`, `deploy-api-dev` runs after the unit and
contract tests pass, and `deploy-api-prod` follows it. `BACKEND_URL` and `BACKEND_TOKEN_TARGET` in
`.nais/web-*.yaml` choose which API `web/` uses. Before the API can call the model API in a cluster, add its
service account there to
`nais_invoker_service_accounts` in `terraform/gke/security.tf`.
