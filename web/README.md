# Transkriberit web

React + TypeScript + Next.js (App Router) port of the vanilla-JS UI in `../ui`. It keeps the original DOM and CSS classes (`app/legacy.css`) and calls the FastAPI backend directly.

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
| `BACKEND_URL` | web, runtime | API base URL (default `http://localhost:8000`). Next.js proxies `/api/*` and `/login` there. |
| `BACKEND_TOKEN_TARGET` | web, runtime | Entra scope of the API, e.g. `api://prod-gcp.ao-ki-taskforce.ao-ki-transkribering-api/.default`. Set in `.nais/web-*.yaml`. |
| `NAIS_TOKEN_EXCHANGE_ENDPOINT` | web, runtime | Injected by Nais. With the target set, the proxy exchanges the user token on behalf of the user. |
| `NEXT_PUBLIC_API_BASE_URL` | web, build time | Leave empty to use the proxy. Set only to call the API cross-origin. |
| `WEB_ALLOWED_ORIGINS` | FastAPI | Only for cross-origin calls: comma-separated origins allowed by CORS. |
| `FEEDBACK_ALLOWED_ORIGINS` | FastAPI | Must include the web origin, otherwise deployed environments return 403. |

Local example: run the API on `:8000` and `npm run dev`. No other configuration is needed.

## Auth

The browser only talks to Next.js. Wonderwall puts a token for this app on requests, and the proxy in `lib/server/proxy.ts` exchanges it through Texas for a token for the API, then forwards it (and cookies, including the password-gate cookie) to FastAPI, so the backend's auth works unchanged. The API allows the web app through `accessPolicy.inbound` in `.nais/dev.yaml` and `prod.yaml`.

## Deployment

`web/Dockerfile` builds the standalone server. `.github/workflows/deploy.yml` builds it as the `-web` image and deploys `.nais/web-dev.yaml` and `web-prod.yaml`. The web app owns the existing public hostnames (`ao-ki-transkribering.*`), so those are already in the API's `FEEDBACK_ALLOWED_ORIGINS`. The API has no ingress and is only reachable from the web app in-cluster.

## Not yet done

- Browser verification of live recording and audio.
