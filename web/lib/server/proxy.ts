const HOP_BY_HOP = ["connection", "keep-alive", "transfer-encoding", "te", "upgrade", "proxy-authorization", "proxy-authenticate", "trailer"];

const backendUrl = () => (process.env.BACKEND_URL ?? "http://localhost:8000").replace(/\/$/, "");

const exchanged = new Map<string, { token: string; expiresAt: number }>();

// The token Wonderwall injects is issued for this app, so the backend only accepts it after an on-behalf-of exchange.
async function exchangeToken(userToken: string): Promise<string> {
  const endpoint = process.env.NAIS_TOKEN_EXCHANGE_ENDPOINT;
  const target = process.env.BACKEND_TOKEN_TARGET;
  if (!endpoint || !target) return userToken;
  const cached = exchanged.get(userToken);
  if (cached && cached.expiresAt > Date.now()) return cached.token;
  const response = await fetch(endpoint, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ identity_provider: "entra_id", target, user_token: userToken }),
    cache: "no-store",
  });
  if (!response.ok) throw new Error(`Token exchange failed with status ${response.status}`);
  const { access_token: token, expires_in: expiresIn } = await response.json();
  if (exchanged.size > 200) exchanged.clear();
  // Leave a minute of margin so a cached token never expires in flight.
  exchanged.set(userToken, { token, expiresAt: Date.now() + Math.max(0, (Number(expiresIn) || 0) - 60) * 1000 });
  return token;
}

async function withBackendAuth(source: Headers, host: string): Promise<Headers> {
  const headers = new Headers(source);
  for (const name of [...HOP_BY_HOP, "host", "content-length", "expect"]) headers.delete(name);
  headers.set("x-forwarded-host", host);
  const [scheme, userToken] = (headers.get("authorization") ?? "").split(" ");
  if (scheme?.toLowerCase() === "bearer" && userToken) headers.set("authorization", `Bearer ${await exchangeToken(userToken)}`);
  return headers;
}

// True when the backend asks for the pilot password, so the page can redirect before rendering anything.
export async function passwordRequired(source: Headers): Promise<boolean> {
  try {
    const headers = await withBackendAuth(source, source.get("host") ?? "");
    const response = await fetch(`${backendUrl()}/api/config`, { headers, redirect: "manual", cache: "no-store" });
    return response.status === 401 && response.headers.get("x-access-password-required") === "true";
  } catch {
    return false;
  }
}

// Forwards the request, with an exchanged bearer token, to the FastAPI backend.
export async function proxyToBackend(request: Request): Promise<Response> {
  const incoming = new URL(request.url);
  let headers: Headers;
  try {
    headers = await withBackendAuth(request.headers, incoming.host);
  } catch {
    return Response.json({ detail: "Innlogging kunne ikke kontrolleres" }, { status: 503, headers: { "Cache-Control": "no-store" } });
  }

  const hasBody = request.method !== "GET" && request.method !== "HEAD";
  const init: RequestInit & { duplex?: "half" } = {
    method: request.method,
    headers,
    body: hasBody ? request.body : undefined,
    redirect: "manual",
    cache: "no-store",
    signal: request.signal,
    duplex: "half",
  };
  const upstream = await fetch(`${backendUrl()}${incoming.pathname}${incoming.search}`, init);

  // fetch has already decoded the body, so the encoding and length headers no longer apply.
  const responseHeaders = new Headers(upstream.headers);
  for (const name of [...HOP_BY_HOP, "content-encoding", "content-length"]) responseHeaders.delete(name);
  return new Response(upstream.body, { status: upstream.status, statusText: upstream.statusText, headers: responseHeaders });
}
