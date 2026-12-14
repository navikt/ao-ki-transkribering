# API protocols

`openapi.json` describes the request and response bodies of the HTTP routes. It cannot express the WebSocket, the SSE event streams, the polling flows or the auth behaviour. This document covers those. Together the two files are the contract a replacement implementation (Spring Boot/Kotlin in `api/`) must keep.

Regenerate the spec with `.venv/bin/python scripts/export-openapi.py`. `tests/test_contract.py` fails when it is out of date.

All routes below sit under the `/api` prefix unless noted.

## Health (outside `/api`)

| Route | Purpose |
|---|---|
| `GET /isAlive` | Liveness. `200 {"status":"ok"}`. |
| `GET /isReady` | Readiness. `200` when the service can take requests. |

These are not in the OpenAPI spec and are excluded from the HTTP metrics route labels.

## Authentication

- Every `/api` route requires `Authorization: Bearer <Entra ID token>`, validated by token introspection (`EntraAuthMiddleware`). A missing or invalid token gives `401`.
- Optional pilot password gate (`PasswordGateMiddleware`): when it is enabled and the `__Host-ao_gate` cookie is missing, `/api/*` answers `401` with the header `X-Access-Password-Required: true`. `POST /login` (form) sets the cookie. The Next.js app redirects to `/login` when it sees that header on `GET /api/config`.
- The WebSocket authenticates on the upgrade request with the same headers. A rejected handshake gives HTTP `401`/`403`.
- Job ownership: job ids are scoped to the calling identity. Another identity gets `404`.
- Browsers never talk to this API directly. The web app's server proxies `/api/*`, exchanging the user's token for an on-behalf-of token first.

## Batch transcription (polling)

1. `POST /api/transkriber` (multipart: `lydfil`, `n_talere`, `modell`) returns `{"jobb_id": "..."}`.
2. `GET /api/status/{jobb_id}` until `status` is `ferdig` or `feil`. Statuses: `ko`, `transkriberer`, `ferdig`, `feil`. Other fields: `elapsed_s`, `fase`, `fremdrift`, `estimert_total_s`, `lyd_varighet_s`, `feilmelding`.
3. `GET /api/resultat/{jobb_id}` returns `{jobb_id, tekst, segmenter, advarsler?}`. `409` while not finished, `500` if the job failed.

## LLM jobs (polling)

`POST /api/llm/handlinger/{handling_id}/jobber/{jobb_id}` starts a job and returns `202`. The body is `LlmForesporsel`. The optional `x-meeting-id` header correlates diagnostics. The call is idempotent: the same `jobb_id` with the same SHA-256 fingerprint of handling plus body returns the existing job; a different body returns `409`. A full queue returns `429`.

`GET /api/llm/jobber/{jobb_id}` returns the job state: running, with the latest partial text, or finished with the `ferdig` payload, or failed with a message. The handling ids are `referat`, `rullerende_referat` and `sammendrag`; `GET /api/llm/handlinger` lists them.

## Server-sent events

These routes stream `text/event-stream` with `Cache-Control: no-cache` and `X-Accel-Buffering: no`:

- `POST /api/referat/stream`
- `POST /api/sammendrag/stream`
- `POST /api/referat/rullerende/stream`
- `POST /api/llm/handlinger/{handling_id}/stream`

Each event is one line `data: {json}` followed by a blank line. A comment line `: keepalive` is sent while the model is silent. The JSON `type` is one of:

| type | Fields |
|---|---|
| `start` | `estimert_sek`, `modell`, `handling`, `scenario`, prompt metadata |
| `token` | `tekst`: a text delta. Only simple actions (for example `avtaler`) stream tokens; the grounded summaries (`referat`, `rullerende_referat`, `sammendrag`) send only progress and the final text. |
| `progress` | `melding`: a human-readable status line (for example "Behandler del 2 av 5 …") |
| `ferdig` | `tekst`, `advarsler`, `modell`, `handling`, `scenario`, `prompt`. Always the last event of a successful stream. |
| `feil` | `melding`. Ends the stream. |

Clients must ignore unknown event types. `ferdig` always carries the complete text, so a client may ignore `token` events.

A stream that ends without `ferdig` or `feil` is an error for the client.

## WebSocket `/api/ws/sanntid`

Live transcription. One connection is one recording.

Client to server:

- Binary frames: raw float32 little-endian PCM, 16 kHz, mono. Any frame size.
- Text `{"type":"stopp"}`: flush the buffered audio and finish.
- Text `{"type":"heartbeat_ack","sequence":N}`: reply to a server heartbeat. Must be under 128 characters.

Server to client (JSON text frames):

- `{"type":"session","recording_id":"<uuid>"}`: first message.
- `{"type":"heartbeat","sequence":N}` every 15 s.
- `{"type":"segment","tekst":"...","segmenter":[{"start":s,"slutt":s,"tekst":"...","taler":"SPEAKER_00"}]}`: finished text for one audio chunk, with times relative to the recording start. Overlap with the previous chunk is already removed.
- `{"type":"feil","melding":"..."}`: transcription failed after retries. The text sent so far is kept.

The server cuts audio with an energy-based VAD at pauses or at the maximum buffer length, sends each chunk to the transcription service, and closes the socket after `stopp` once all queued chunks are answered. At most 4 chunks are queued; a full queue applies backpressure to reading.

## Resumable chunks `POST /api/recordings/{key}/chunks/{sequence}`

The HTTP alternative to the WebSocket.

- Query: `start_sample` (required), `modell`, `talere`.
- Body: raw float32 LE PCM, 16 kHz mono, at most 15 s.
- Sessions live in memory: TTL 600 s, at most 64 sessions, sequence at most 2200.
- Sequences must be contiguous. A repeated sequence with identical content returns the stored response. A different content, or a gap, returns `409`.
- Response: `{"type":"segment","sequence","start_sample","end_sample","state","tekst","segmenter"}`.

## Diagnostics and feedback

- `POST /api/diagnostics/usage`, `/recording-close`, `/recording-capture` return `204` and only log metadata.
- `GET /api/feedback/config` returns `{"enabled": bool}`.
- `PUT /api/feedback/{submission_id}` takes `{rating 1-5, category, comment (max 4000), job_id?}`. The `Origin` header must be in the allowlist. A different body for the same id returns `409`. Feedback never contains transcripts, summaries or audio.
