"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useApp } from "@/components/AppProvider";
import type { JobStatus, TranscriptionResult } from "@/lib/types";

const PHASE_TEXT: Record<string, string> = {
  konverterer: "Forbereder lyd", transkriberer: "Transkriberer", diariserer: "Identifiserer talere",
};

export interface BatchProgress {
  text: string;
  phase: string;
  fraction: number | null;
  elapsedSeconds: number;
  estimatedTotal: number | null;
}

export function useBatchTranscription(options: { model: string; speakers: number }) {
  const { session } = useApp();
  const [progress, setProgress] = useState<BatchProgress | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<TranscriptionResult | null>(null);
  const [audio, setAudio] = useState<Blob | null>(null);
  const opts = useRef(options);
  opts.current = options;
  const cancelled = useRef(false);
  const uploads = useRef(new Map<string, Blob>());

  useEffect(() => () => { cancelled.current = true; }, []);

  const upload = useCallback(async (blob: Blob, filename: string) => {
    cancelled.current = false;
    setError(null);
    const begin = { text: "Laster opp …", phase: "", fraction: null, elapsedSeconds: 0, estimatedTotal: null };
    setProgress(begin);

    const form = new FormData();
    form.append("lydfil", blob, filename);
    form.append("n_talere", String(opts.current.speakers));
    if (opts.current.model) form.append("modell", opts.current.model);

    let jobId: string;
    try {
      const res = await session.fetch("/api/transkriber", { method: "POST", body: form });
      if (!res.ok) throw new Error("Opplasting feilet: " + res.status);
      jobId = (await res.json()).jobb_id;
      uploads.current.set(jobId, blob);
      if (uploads.current.size > 10) uploads.current.delete(uploads.current.keys().next().value!);
    } catch (err) {
      setProgress(null);
      setError((err as Error).message);
      return;
    }

    const startedAt = Date.now();
    let estimated: number | null = null;
    setProgress({ ...begin, text: "Transkriberer …" });
    const tick = setInterval(() => {
      setProgress(prev => prev && { ...prev, elapsedSeconds: (Date.now() - startedAt) / 1000, estimatedTotal: estimated });
    }, 1000);

    try {
      while (!cancelled.current) {
        await new Promise(resolve => setTimeout(resolve, 2000));
        if (cancelled.current) return;
        let data: JobStatus;
        try {
          data = await (await session.fetch("/api/status/" + jobId)).json();
        } catch { continue; /* Network errors during polling are ignored. */ }
        if (data.status === "ferdig") {
          const res = await session.fetch("/api/resultat/" + jobId);
          const finished = await res.json() as TranscriptionResult;
          setAudio(uploads.current.get(jobId) ?? null);
          uploads.current.delete(jobId);
          setResult(finished);
          return;
        }
        if (data.status === "feil") {
          setError(data.feilmelding || "Transkriberingen feilet. Prøv igjen.");
          return;
        }
        if (data.estimert_total_s) estimated = Number(data.estimert_total_s);
        setProgress(prev => prev && {
          ...prev,
          text: "Transkriberer …",
          phase: data.fase ? (PHASE_TEXT[data.fase] || data.fase) : prev.phase,
          fraction: data.fremdrift ?? prev.fraction,
          estimatedTotal: estimated,
        });
      }
    } finally {
      clearInterval(tick);
      setProgress(null);
    }
  }, [session]);

  const reset = useCallback(() => {
    cancelled.current = true;
    setResult(null);
    setAudio(null);
    setError(null);
    setProgress(null);
  }, []);

  return { progress, error, setError, result, audio, upload, reset };
}
