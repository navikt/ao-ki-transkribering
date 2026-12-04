"use client";

import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import { SessionAccess } from "@/lib/session-access";
import { currentMeetingId } from "@/lib/meeting";

interface AppContextValue {
  session: SessionAccess;
  loginRequired: boolean;
  loginUrl: string;
  recover: () => Promise<boolean>;
  reportUsage: (action: string) => void;
  copy: (text: string, options?: { html?: string; button?: HTMLElement | null }) => Promise<boolean>;
  copyStatus: { outcome: "pending" | "success" | "error"; message: string } | null;
  onLoginRestored: (callback: () => void) => () => void;
}

const AppContext = createContext<AppContextValue | null>(null);

export function useApp(): AppContextValue {
  const value = useContext(AppContext);
  if (!value) throw new Error("AppProvider missing");
  return value;
}

export function AppProvider({ children }: { children: ReactNode }) {
  const [loginRequired, setLoginRequired] = useState(false);
  const [loginUrl, setLoginUrl] = useState("/oauth2/login");
  const restoredCallbacks = useRef(new Set<() => void>());
  const [session] = useState(() => new SessionAccess(undefined, (required, url) => {
    setLoginRequired(required);
    setLoginUrl(url);
    if (!required) restoredCallbacks.current.forEach(callback => callback());
  }));

  useEffect(() => {
    const onVisible = () => {
      if (document.visibilityState === "visible" && session.required) session.recover();
    };
    document.addEventListener("visibilitychange", onVisible);
    return () => document.removeEventListener("visibilitychange", onVisible);
  }, [session]);

  const reportUsage = useCallback((action: string) => {
    session.fetch("/api/diagnostics/usage", {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ meeting_id: currentMeetingId(), action }), keepalive: true,
    }).catch(() => {});
  }, [session]);

  // Button press feedback and usage reporting apply to every button, as in the old UI.
  useEffect(() => {
    const timers = new WeakMap<Element, ReturnType<typeof setTimeout>>();
    const handler = (event: MouseEvent) => {
      const button = (event.target as Element | null)?.closest?.("button");
      if (!button || button.disabled) return;
      const action = button.dataset.usageAction;
      if (action) reportUsage(action);
      clearTimeout(timers.get(button));
      button.dataset.interacted = "true";
      timers.set(button, setTimeout(() => { delete button.dataset.interacted; }, 700));
    };
    document.addEventListener("click", handler, true);
    return () => document.removeEventListener("click", handler, true);
  }, [reportUsage]);

  const [copyStatus, setCopyStatus] = useState<AppContextValue["copyStatus"]>(null);
  const sequence = useRef(0);
  const statusTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const buttonTimers = useRef(new WeakMap<HTMLElement, ReturnType<typeof setTimeout>>());

  const copy: AppContextValue["copy"] = useCallback(async (text, { html, button } = {}) => {
    const current = ++sequence.current;
    clearTimeout(statusTimer.current);
    setCopyStatus({ outcome: "pending", message: "Kopierer …" });
    if (button) {
      clearTimeout(buttonTimers.current.get(button));
      button.setAttribute("aria-busy", "true");
      delete button.dataset.feedback;
    }
    let copied = false;
    let message: string;
    try {
      if (!text?.trim()) {
        message = "Ingen tekst å kopiere.";
      } else {
        if (html && globalThis.ClipboardItem) {
          await navigator.clipboard.write([new ClipboardItem({
            "text/plain": new Blob([text], { type: "text/plain" }),
            "text/html": new Blob([html], { type: "text/html" }),
          })]);
        } else {
          await navigator.clipboard.writeText(text);
        }
        copied = true;
        message = "Kopiert til utklippstavlen";
      }
    } catch {
      message = "Kunne ikke kopiere. Marker teksten og kopier manuelt.";
    }
    if (current === sequence.current) {
      setCopyStatus({ outcome: copied ? "success" : "error", message });
      statusTimer.current = setTimeout(() => setCopyStatus(null), 5000);
    }
    if (button) {
      button.setAttribute("aria-busy", "false");
      button.dataset.feedback = copied ? "success" : "error";
      buttonTimers.current.set(button, setTimeout(() => { delete button.dataset.feedback; }, 5000));
    }
    return copied;
  }, []);

  const onLoginRestored = useCallback((callback: () => void) => {
    restoredCallbacks.current.add(callback);
    return () => { restoredCallbacks.current.delete(callback); };
  }, []);

  const recover = useCallback(() => session.recover(), [session]);

  return (
    <AppContext.Provider value={{ session, loginRequired, loginUrl, recover, reportUsage, copy, copyStatus, onLoginRestored }}>
      {children}
    </AppContext.Provider>
  );
}
