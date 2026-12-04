import { apiUrl } from "./config";

export type Request = (url: string, init?: RequestInit) => Promise<Response>;

export const defaultRequest: Request = (url, init) =>
  fetch(apiUrl(url), { credentials: "include", ...init });

const OAUTH_LOGIN = "/oauth2/login";
const PASSWORD_LOGIN = "/login";

/* A lost browser session must not discard audio or reload the recording page. */
export class SessionAccess {
  required = false;
  loginUrl = apiUrl(OAUTH_LOGIN);
  private waiters = new Set<() => void>();
  private recovering: Promise<boolean> | null = null;

  constructor(
    private request: Request = defaultRequest,
    public onChange: (required: boolean, loginUrl: string) => void = () => {},
  ) {}

  private requireLogin(loginPath: string) {
    const loginUrl = apiUrl(loginPath);
    if (this.required && this.loginUrl === loginUrl) return;
    this.required = true;
    this.loginUrl = loginUrl;
    this.onChange(true, loginUrl);
  }

  private flagUnauthorized(response: Response) {
    const passwordRequired = response.headers?.get("X-Access-Password-Required") === "true";
    this.requireLogin(passwordRequired ? PASSWORD_LOGIN : OAUTH_LOGIN);
  }

  fetch: Request = async (url, init) => {
    if (this.required) {
      init?.signal?.throwIfAborted();
      return new Response(null, { status: 401 });
    }
    const response = await this.request(url, init);
    if (response.status === 401) this.flagUnauthorized(response);
    return response;
  };

  async recover(): Promise<boolean> {
    if (!this.required) return true;
    if (this.recovering) return this.recovering;
    this.recovering = (async () => {
      const controller = new AbortController();
      const timeout = setTimeout(() => controller.abort(), 10000);
      try {
        const response = await this.request("/api/system/status", {
          cache: "no-store", redirect: "error", signal: controller.signal,
        });
        if (response.status === 401) this.flagUnauthorized(response);
        if (!response.ok) return false;
        this.required = false;
        this.loginUrl = apiUrl(OAUTH_LOGIN);
        for (const resolve of this.waiters) resolve();
        this.waiters.clear();
        this.onChange(false, this.loginUrl);
        return true;
      } catch {
        return false;
      } finally {
        clearTimeout(timeout);
      }
    })();
    try {
      return await this.recovering;
    } finally {
      this.recovering = null;
    }
  }

  waitForAuthentication(signal?: AbortSignal): Promise<void> {
    signal?.throwIfAborted();
    if (!this.required) return Promise.resolve();
    return new Promise((resolve, reject) => {
      const cleanup = () => {
        this.waiters.delete(done);
        signal?.removeEventListener("abort", abort);
      };
      const done = () => { cleanup(); resolve(); };
      const abort = () => { cleanup(); reject(signal?.reason); };
      this.waiters.add(done);
      signal?.addEventListener("abort", abort, { once: true });
    });
  }
}
