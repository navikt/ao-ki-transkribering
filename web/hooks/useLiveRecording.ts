"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { useApp } from "@/components/AppProvider";
import { currentMeetingId } from "@/lib/meeting";
import { LiveRecorder, MIC_OFF, type MicLevel } from "@/lib/recording/live-recorder";
import type { LifecycleState } from "@/lib/recording/lifecycle";
import { RecordingArchive, type ChunkRow, type RecordingTransport } from "@/lib/recording/transport";
import { appendLiveSegments, type DialogLine } from "@/lib/transcript";
import type { CaptureGap } from "@/lib/types";
import { downloadBlob } from "@/lib/util";

interface Options {
  model: string;
  speakers: number;
  onModelResolved: (model: string) => void;
}

export function useLiveRecording({ model, speakers, onModelResolved }: Options) {
  const { session, onLoginRestored } = useApp();
  const [active, setActive] = useState(false);
  const [status, setStatus] = useState("");
  const [seconds, setSeconds] = useState(0);
  const [level, setLevel] = useState<MicLevel>(MIC_OFF);
  const [coverage, setCoverage] = useState<{ processed: number; captured: number } | null>(null);
  const [health, setHealth] = useState<LifecycleState | null>(null);
  const [gaps, setGaps] = useState<CaptureGap[]>([]);
  const [diagnostics, setDiagnostics] = useState<string[] | null>(null);
  const [archive, setArchive] = useState<RecordingTransport | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [lines, setLines] = useState<DialogLine[]>([]);
  const [started, setStarted] = useState(false);
  const [restorable, setRestorable] = useState<ChunkRow[] | null>(null);

  const recorder = useRef<LiveRecorder | null>(null);
  const latest = useRef({ model, speakers, onModelResolved });
  latest.current = { model, speakers, onModelResolved };

  const getRecorder = useCallback(() => {
    if (recorder.current) return recorder.current;
    recorder.current = new LiveRecorder({
      request: session.fetch,
      getMeetingId: currentMeetingId,
      getModel: () => latest.current.model || null,
      getSpeakers: () => latest.current.speakers,
      onModelResolved: value => latest.current.onModelResolved(value),
      events: {
        status: setStatus,
        segments: (segments, currentGaps) => setLines(prev => appendLiveSegments(prev, segments, currentGaps)),
        seconds: setSeconds,
        level: setLevel,
        coverage: (processed, captured) => setCoverage({ processed, captured }),
        health: setHealth,
        gaps: setGaps,
        diagnostics: setDiagnostics,
        active: setActive,
        archive: setArchive,
        error: setError,
        closed: () => {},
      },
    });
    return recorder.current;
  }, [session]);

  const start = useCallback(async (restored: ChunkRow[] = []) => {
    setError(null);
    setHealth(null);
    setCoverage(null);
    setRestorable(null);
    if (!restored.length) setLines([]);
    setStarted(true);
    await getRecorder().start(restored);
  }, [getRecorder]);

  const stop = useCallback(() => recorder.current?.stop(), []);
  const resume = useCallback(() => recorder.current?.resume(), []);

  const reset = useCallback(async () => {
    recorder.current?.stop();
    setLines([]);
    setStarted(false);
    setStatus("");
    setSeconds(0);
    setCoverage(null);
    setGaps([]);
    setHealth(null);
    await recorder.current?.dispose();
  }, []);

  const download = useCallback(async () => {
    const current = archive;
    if (!current) return;
    try {
      const blob = await current.wav();
      downloadBlob(blob, `opptak_${new Date().toISOString().slice(0, 10)}.wav`);
    } catch {
      setStatus("Kunne ikke laste ned lyden. Den lokale kopien er beholdt.");
    }
  }, [archive]);

  const downloadGapLog = useCallback(() => {
    if (!archive?.gaps?.length) return;
    downloadBlob(new Blob([JSON.stringify({ timeline: "captured_audio", possible_gaps: archive.gaps }, null, 2)],
      { type: "application/json" }), "opptak-avbrudd.json");
  }, [archive]);

  const deleteAudio = useCallback(async () => {
    if (active || !archive) return;
    if (!confirm("Slette lokal lyd og avbryte eventuell ventende behandling? Teksten beholdes.")) return;
    try {
      await recorder.current?.dispose();
      setGaps([]);
      setStatus("Lokal lyd slettet");
    } catch {
      setStatus("Kunne ikke slette lokal lyd. Prøv igjen.");
    }
  }, [active, archive]);

  const checkRestorable = useCallback(async () => {
    if (typeof indexedDB === "undefined") return;
    const store = new RecordingArchive();
    try {
      await store.open();
      const rows = await store.all();
      store.db?.close();
      if (!rows?.length) return;
      const first = rows[0].session;
      setRestorable(rows.filter(row => row.session === first));
    } catch { /* Recording startup reports storage failures before capturing audio. */ }
  }, []);

  useEffect(() => { checkRestorable(); }, [checkRestorable]);

  useEffect(() => onLoginRestored(() => recorder.current?.archive?.resumeAfterLogin()), [onLoginRestored]);

  useEffect(() => {
    const onVisible = () => { if (document.visibilityState === "visible") recorder.current?.resume(); };
    document.addEventListener("visibilitychange", onVisible);
    return () => document.removeEventListener("visibilitychange", onVisible);
  }, []);

  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (recorder.current?.active) { event.preventDefault(); event.returnValue = ""; }
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, []);

  return {
    active, status, seconds, level, coverage, health, gaps, diagnostics, archive, error, setError,
    lines, started, restorable, start, stop, resume, reset, download, downloadGapLog, deleteAudio,
  };
}
