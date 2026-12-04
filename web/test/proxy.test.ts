import { afterEach, describe, expect, it, vi } from "vitest";
import { proxyToBackend } from "@/lib/server/proxy";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

describe("proxyToBackend", () => {
  it("forwards the bearer token, path and query to the backend and passes cookies back", async () => {
    const fetchMock = vi.fn(async () => new Response("ok", {
      status: 303,
      headers: { location: "/", "content-encoding": "gzip", "set-cookie": "__Host-ao_gate=x; Path=/" },
    }));
    vi.stubGlobal("fetch", fetchMock);
    vi.stubEnv("BACKEND_URL", "http://backend:8000/");

    const response = await proxyToBackend(new Request("https://web.test/api/status/1?a=b", {
      headers: { authorization: "Bearer t", host: "web.test", cookie: "c=1" },
    }));

    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("http://backend:8000/api/status/1?a=b");
    const sent = new Headers(init.headers);
    expect(sent.get("authorization")).toBe("Bearer t");
    expect(sent.get("cookie")).toBe("c=1");
    expect(sent.has("host")).toBe(false);
    expect(init.redirect).toBe("manual");
    expect(response.status).toBe(303);
    expect(response.headers.get("set-cookie")).toContain("__Host-ao_gate");
    expect(response.headers.has("content-encoding")).toBe(false);
  });

  it("exchanges the user token through Texas when configured", async () => {
    const fetchMock = vi.fn(async (url: string) => url === "http://texas/exchange"
      ? Response.json({ access_token: "api-token" })
      : new Response("ok"));
    vi.stubGlobal("fetch", fetchMock);
    vi.stubEnv("NAIS_TOKEN_EXCHANGE_ENDPOINT", "http://texas/exchange");
    vi.stubEnv("BACKEND_TOKEN_TARGET", "api://dev-gcp.team.app/.default");

    await proxyToBackend(new Request("https://web.test/api/x", { headers: { authorization: "Bearer user" } }));

    const [, exchangeInit] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(JSON.parse(exchangeInit.body as string)).toMatchObject({ user_token: "user", target: "api://dev-gcp.team.app/.default" });
    const [, init] = fetchMock.mock.calls[1] as unknown as [string, RequestInit];
    expect(new Headers(init.headers).get("authorization")).toBe("Bearer api-token");
  });

  it("reuses an exchanged token until it nears expiry", async () => {
    const fetchMock = vi.fn(async (url: string) => url === "http://texas/exchange"
      ? Response.json({ access_token: "api-token", expires_in: 3600 })
      : new Response("ok"));
    vi.stubGlobal("fetch", fetchMock);
    vi.stubEnv("NAIS_TOKEN_EXCHANGE_ENDPOINT", "http://texas/exchange");
    vi.stubEnv("BACKEND_TOKEN_TARGET", "t");
    const request = () => new Request("https://web.test/api/x", { headers: { authorization: "Bearer cached-user" } });
    await proxyToBackend(request());
    await proxyToBackend(request());
    expect(fetchMock.mock.calls.filter(([url]) => url === "http://texas/exchange")).toHaveLength(1);
  });

  it("returns 503 when the exchange fails", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response("no", { status: 500 })));
    vi.stubEnv("NAIS_TOKEN_EXCHANGE_ENDPOINT", "http://texas/exchange");
    vi.stubEnv("BACKEND_TOKEN_TARGET", "t");
    const response = await proxyToBackend(new Request("https://web.test/api/x", { headers: { authorization: "Bearer user" } }));
    expect(response.status).toBe(503);
  });
});
