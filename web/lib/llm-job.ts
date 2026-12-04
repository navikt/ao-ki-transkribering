import type { LlmResult } from "./types";
import type { SessionAccess } from "./session-access";

interface Options {
  session: SessionAccess;
  action: string;
  payload: Record<string, unknown>;
  meetingId: string;
  onProgress: (message: string) => void;
  signal?: AbortSignal;
}

/** Submits an idempotent LLM job and polls it, surviving lost connections and logins. */
export async function runLlmJob({ session, action, payload, meetingId, onProgress, signal }: Options): Promise<{ key: string; result: LlmResult }> {
  const key = crypto.randomUUID();
  const submitUrl = `/api/llm/handlinger/${action}/jobber/${key}`;
  let accepted = false;
  while (true) {
    signal?.throwIfAborted();
    const controller = new AbortController();
    const abort = () => controller.abort();
    signal?.addEventListener("abort", abort, { once: true });
    const timeout = setTimeout(() => controller.abort(), 20000);
    let state: { status?: string; melding?: string; [k: string]: unknown } | undefined;
    try {
      const res = await session.fetch(accepted ? `/api/llm/jobber/${key}` : submitUrl, {
        ...(accepted ? {} : {
          method: "POST",
          headers: { "Content-Type": "application/json", "X-Meeting-ID": meetingId },
          body: JSON.stringify(payload),
        }),
        cache: "no-store", signal: controller.signal,
      });
      if (res.redirected || res.headers?.get("content-type")?.includes("text/html")) {
        state = { status: "feil", melding: "Innloggingen er utløpt. Logg inn på nytt." };
      } else if (res.status === 401) {
        onProgress("Innlogging kreves. Genereringen venter på ny innlogging …");
      } else if (res.status === 403) {
        state = { status: "feil", melding: "Innlogging kreves. Logg inn på nytt." };
      } else if (!res.ok && [429, 502, 503, 504].includes(res.status)) {
        onProgress("Venter på tilkobling. Genereringen fortsetter automatisk …");
      } else {
        state = await res.json();
        if (!res.ok) {
          const detail = (state as { detail?: unknown }).detail;
          state = { status: "feil", melding: typeof detail === "string" ? detail : "Kunne ikke hente genereringen. Prøv igjen." };
        } else {
          accepted = true;
        }
      }
    } catch {
      signal?.throwIfAborted();
      onProgress("Tilkoblingen ble avbrutt. Kobler til igjen …");
    } finally {
      clearTimeout(timeout);
      signal?.removeEventListener("abort", abort);
    }
    await session.waitForAuthentication(signal);
    if (state?.status === "ferdig") return { key, result: state as unknown as LlmResult };
    if (state?.status === "feil") throw new Error(state.melding);
    if (state?.melding) onProgress(state.melding);
    await new Promise(resolve => setTimeout(resolve, 1500));
  }
}
