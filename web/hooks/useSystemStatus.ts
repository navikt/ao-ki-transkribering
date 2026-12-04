"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useApp } from "@/components/AppProvider";
import { fromConfig, fromStatus, type ModelSelectState } from "@/lib/models";
import type { AppConfig, SystemStatus } from "@/lib/types";

export type StatusLoad = "loading" | "ready" | "unauthorized" | "error";

interface Options {
  transcriptionLocked: boolean;
  summaryLocked: boolean;
}

const EMPTY: ModelSelectState = { options: [], value: "", multiple: false, locked: true };

export function useSystemStatus({ transcriptionLocked, summaryLocked }: Options) {
  const { session, onLoginRestored } = useApp();
  const [config, setConfig] = useState<AppConfig | null>(null);
  const [status, setStatus] = useState<SystemStatus | null>(null);
  const [load, setLoad] = useState<StatusLoad>("loading");
  const [transcriptionModel, setTranscriptionModel] = useState("");
  const [summaryModel, setSummaryModel] = useState("");
  const selected = useRef({ transcription: "", summary: "" });
  selected.current = { transcription: transcriptionModel, summary: summaryModel };

  const refresh = useCallback(async () => {
    try {
      const res = await session.fetch("/api/system/status");
      if (res.status === 401) { setLoad("unauthorized"); return; }
      if (!res.ok) throw new Error("HTTP " + res.status);
      setStatus(await res.json());
      setLoad("ready");
    } catch {
      setStatus(null);
      setLoad("error");
    }
  }, [session]);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const res = await session.fetch("/api/config");
        if (res.ok && !cancelled) setConfig(await res.json());
      } catch { /* The status request fills the model choices again if this fails. */ }
      if (!cancelled) refresh();
    })();
    const timer = setInterval(refresh, 30000);
    const stopRestored = onLoginRestored(refresh);
    return () => { cancelled = true; clearInterval(timer); stopRestored(); };
  }, [session, refresh, onLoginRestored]);

  const transcription = useMemo(() => {
    const fromState = fromStatus(status?.transcription, transcriptionModel, transcriptionLocked);
    return { select: fromState?.select ?? fromConfig(config?.transcription) ?? EMPTY, state: fromState?.state ?? status?.transcription };
  }, [status, config, transcriptionModel, transcriptionLocked]);

  const summary = useMemo(() => {
    const fromState = fromStatus(status?.llm, summaryModel, summaryLocked);
    return { select: fromState?.select ?? fromConfig(config?.summary) ?? EMPTY, state: fromState?.state ?? status?.llm };
  }, [status, config, summaryModel, summaryLocked]);

  // Keep the chosen value valid when the available options change.
  useEffect(() => {
    if (transcription.select.value && transcription.select.value !== transcriptionModel
      && !transcription.select.options.some(option => option.id === transcriptionModel)) {
      setTranscriptionModel(transcription.select.value);
    }
  }, [transcription.select, transcriptionModel]);
  useEffect(() => {
    if (summary.select.value && summary.select.value !== summaryModel
      && !summary.select.options.some(option => option.id === summaryModel)) {
      setSummaryModel(summary.select.value);
    }
  }, [summary.select, summaryModel]);

  const effectiveTranscription = status ? { ...status, transcription: transcription.state } : null;
  const full = effectiveTranscription && { ...effectiveTranscription, llm: summary.state };

  const transcriptionAvailable = load === "ready" && ["ok", "starting"].includes(full?.transcription?.status ?? "");
  const llmAvailable = load === "ready" && full?.llm?.status === "ok";

  return {
    status: full, load, refresh,
    transcriptionModels: transcription.select, summaryModels: summary.select,
    transcriptionModel, setTranscriptionModel, summaryModel, setSummaryModel,
    transcriptionAvailable, llmAvailable,
    transcriptionMessage: load === "error" ? "App-status kunne ikke sjekkes" : full?.transcription?.message,
    llmMessage: load === "error" ? "App-status kunne ikke sjekkes" : full?.llm?.message,
  };
}
