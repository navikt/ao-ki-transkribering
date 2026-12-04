// Empty base URL means same origin, where Next.js proxies /api and /login to the backend (see lib/server/proxy.ts).
// Set it only to call the API cross-origin, which needs CORS on the backend.
export const API_BASE = (process.env.NEXT_PUBLIC_API_BASE_URL ?? "").replace(/\/$/, "");

export const apiUrl = (path: string) => `${API_BASE}${path}`;
