# Transkriberit web

React + TypeScript + Next.js (App Router) UI. It keeps the DOM and CSS classes of the earlier vanilla-JS UI (`app/legacy.css`) and proxies API calls to the Kotlin API in `../api`.

## Commands

```bash
npm install
npm run dev        # http://localhost:3000
npm run typecheck
npm run lint
npm test
npm run build      # standalone output
../scripts/e2e-kotlin.sh   # Playwright tests (e2e/) against the Kotlin API and a fake model API
```

Run `npx playwright install chromium` once before the browser tests. They cover file upload, transcription and summary; live recording is not covered.

## Configuration

| Variable | Where | Purpose |
| --- | --- | --- |
| `BACKEND_URL` | web, runtime | API base URL (default `http://localhost:8080`). Next.js proxies `/api/*` and `/login` there. |
| `BACKEND_TOKEN_TARGET` | web, runtime | Entra scope of the API, e.g. `api://prod-gcp.ao-ki-taskforce.ao-ki-transkribering-api/.default`. Set in `.nais/web-*.yaml`. |
| `NAIS_TOKEN_EXCHANGE_ENDPOINT` | web, runtime | Injected by Nais. With the target set, the proxy exchanges the user token on behalf of the user. |
| `NEXT_PUBLIC_API_BASE_URL` | web, build time | Leave empty to use the proxy. Set only to call the API cross-origin. |
| `WEB_ALLOWED_ORIGINS` | API | Only for cross-origin calls: comma-separated origins allowed by CORS. |
| `FEEDBACK_ALLOWED_ORIGINS` | API | Must include the web origin, otherwise deployed environments return 403. |

Local example: run the API on `:8080` (see `../api/README.md`) and `npm run dev`. No other configuration is needed.

## Auth

The browser only talks to Next.js. Wonderwall puts a token for this app on requests, and the proxy in `lib/server/proxy.ts` exchanges it through Texas for a token for the API, then forwards it (and cookies, including the password-gate cookie) to the API. The API allows the web app through `accessPolicy.inbound` in `.nais/api-dev.yaml` and `api-prod.yaml`.

## Deployment

`web/Dockerfile` builds the standalone server. `.github/workflows/deploy.yml` builds it as the `-web` image and deploys `.nais/web-dev.yaml` and `web-prod.yaml`. The web app owns the existing public hostnames (`ao-ki-transkribering.*`), so those are already in the API's `FEEDBACK_ALLOWED_ORIGINS`. The API has no ingress and is only reachable from the web app in-cluster.

## Not yet done

- Browser verification of live recording and audio.
