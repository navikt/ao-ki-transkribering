# API protocols

`openapi.json` describes the request and response bodies of the HTTP routes. It cannot express the polling flows, the chunked upload or the auth behaviour. This document covers those. Together the two files are the contract between `web/` and the API in `api/`. Both are maintained by hand: update them in the same change as the routes, and run `scripts/contract-kotlin.sh`.

All routes below sit under the `/api` prefix unless noted.

## Health (outside `/api`)

| Route | Purpose |
|---|---|
| `GET /isAlive` | Liveness. `200 {"status":"ok"}`. |
| `GET /isReady` | Readiness. `200` when the service can take requests. |

These are not in the OpenAPI spec and are excluded from the HTTP metrics route labels.

## Authentication

- Every `/api` route requires `Authorization: Bearer <Entra ID token>`, validated by token introspection. A missing or invalid token gives `401`.
- Optional pilot password gate: when it is enabled and the `__Host-ao_gate` cookie is missing, `/api/*` answers `401` with the header `X-Access-Password-Required: true`. `POST /login` (form) sets the cookie. The Next.js app redirects to `/login` when it sees that header on `GET /api/config`.
- Job ownership: job ids are scoped to the calling identity. Another identity gets `404`.
- Browsers never talk to this API directly. The web app's server proxies `/api/*`, exchanging the user's token for an on-behalf-of token first.

## Batch transcription (polling)

1. `POST /api/transkriber` (multipart: `lydfil`, `n_talere`, `modell`) returns `{"jobb_id": "..."}`.
2. `GET /api/status/{jobb_id}` until `status` is `ferdig` or `feil`. Statuses: `ko`, `transkriberer`, `ferdig`, `feil`. Other fields: `elapsed_s`, `fase`, `fremdrift`, `estimert_total_s`, `lyd_varighet_s`, `feilmelding`.
3. `GET /api/resultat/{jobb_id}` returns `{jobb_id, tekst, segmenter, advarsler?}`. `409` while not finished, `500` if the job failed.

## LLM jobs (polling)

`POST /api/llm/handlinger/{handling_id}/jobber/{jobb_id}` starts a job and returns `202`. The body is `LlmForesporsel`. The optional `x-meeting-id` header correlates diagnostics. The call is idempotent: the same `jobb_id` with the same SHA-256 fingerprint of handling plus body returns the existing job; a different body returns `409`. A full queue returns `429`.

`GET /api/llm/jobber/{jobb_id}` returns the job state: running, with the latest partial text, or finished with the `ferdig` payload, or failed with a message. The handling ids are `referat`, `rullerende_referat` and `sammendrag`; `GET /api/llm/handlinger` lists them.

## Resumable chunks `POST /api/recordings/{key}/chunks/{sequence}`

- Query: `start_sample` (required), `modell`, `talere`.
- Body: raw float32 LE PCM, 16 kHz mono, at most 15 s.
- Sessions live in memory: TTL 600 s, at most 64 sessions, sequence at most 2200.
- Sequences must be contiguous. A repeated sequence with identical content returns the stored response. A different content, or a gap, returns `409`.
- Response: `{"type":"segment","sequence","start_sample","end_sample","state","tekst","segmenter"}`.

## Diagnostics and feedback

- `POST /api/diagnostics/usage`, `/recording-close`, `/recording-capture` return `204` and only log metadata.
- `GET /api/feedback/config` returns `{"enabled": bool}`.
- `PUT /api/feedback/{submission_id}` takes `{rating 1-5, category, comment (max 4000), job_id?}`. The `Origin` header must be in the allowlist. A different body for the same id returns `409`. Feedback never contains transcripts, summaries or audio.

