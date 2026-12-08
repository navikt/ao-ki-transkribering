"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useApp } from "@/components/AppProvider";
import { runLlmJob } from "@/lib/llm-job";
import { currentMeetingId } from "@/lib/meeting";
import { baselineDraft, draftValues, isValid, isVersioned, overrides as draftOverrides, type PromptDraft } from "@/lib/prompts";
import type { LlmResult, PromptDefinition, PromptValues, ScenarioInfo, SummaryChoice, TranscriptSource } from "@/lib/types";

export const LIVE_THRESHOLD = 200;
export const LIVE_DELTA = 150;

const FALLBACK_SCENARIOS: ScenarioInfo[] = [
  { id: "basis_0_4", tittel: "Basis 0.4", standard: true },
  { id: "utfyllende_0_4", tittel: "Utfyllende 0.4" },
  { id: "generell_0_4", tittel: "Generell 0.4" },
  { id: "egendefinert", tittel: "Egendefinert" },
];

export interface GenerationRecord {
  key: string;
  transcript: string;
  summary: string;
  title: string;
  source: TranscriptSource | null;
  at: Date;
}

export interface LastRequest {
  transcript: string;
  model: string;
  scenario: string;
  overrides: PromptValues | null;
  definition: PromptDefinition | null;
}

export interface SummaryState {
  generating: boolean;
  visible: boolean;
  title: string;
  progress: string;
  text: string;
  model: string;
  promptTitle: string;
  warnings: string[];
  error: string | null;
  previous: string | null;
}

export interface LiveSummaryState {
  visible: boolean;
  open: boolean;
  auto: boolean;
  updating: boolean;
  status: string;
  text: string;
  info: string;
  title: string;
  warnings: string[];
  previous: string | null;
}

const EMPTY_SUMMARY: SummaryState = {
  generating: false, visible: false, title: "Møtereferat", progress: "", text: "", model: "",
  promptTitle: "", warnings: [], error: null, previous: null,
};

const EMPTY_LIVE: LiveSummaryState = {
  visible: false, open: false, auto: true, updating: false, status: "", text: "", info: "",
  title: "Utkast referat", warnings: [], previous: null,
};

interface Options {
  model: string;
  llmAvailable: boolean;
  revealPrompt: () => void;
  onGenerated: (record: GenerationRecord) => void;
}

export function useSummary({ model, llmAvailable, revealPrompt, onGenerated }: Options) {
  const { session } = useApp();
  const [scenarios, setScenarios] = useState<ScenarioInfo[]>(FALLBACK_SCENARIOS);
  const [scenario, setScenarioState] = useState("basis_0_4");
  const [instructions, setInstructions] = useState("");
  const [templateStatus, setTemplateStatus] = useState("");

  const [definition, setDefinition] = useState<PromptDefinition | null>(null);
  const [draft, setDraftState] = useState<PromptDraft | null>(null);
  const [promptStatus, setPromptStatus] = useState("");
  const [promptRetry, setPromptRetry] = useState(false);
  const drafts = useRef(new Map<string, PromptDraft>());
  const revision = useRef(0);

  const [summary, setSummary] = useState<SummaryState>(EMPTY_SUMMARY);
  const [live, setLive] = useState<LiveSummaryState>(EMPTY_LIVE);
  const [lastRequest, setLastRequest] = useState<LastRequest | null>(null);
  const liveAbort = useRef<AbortController | null>(null);
  const liveBusy = useRef(false);
  const liveWords = useRef(0);
  const summaryBusy = useRef(false);
  const latest = useRef({ model, llmAvailable, revealPrompt, onGenerated });
  latest.current = { model, llmAvailable, revealPrompt, onGenerated };

  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const res = await session.fetch("/api/llm/referat-scenarier");
        if (!res.ok) throw new Error("HTTP " + res.status);
        const data = await res.json();
        const list: ScenarioInfo[] = data.scenarier || [];
        if (cancelled || !list.length) return;
        setScenarios(list);
        setScenarioState(current => list.some(item => item.id === current)
          ? current : list.find(item => item.standard)?.id ?? list[0].id);
      } catch { /* The built-in choices stay in place. */ }
    })();
    return () => { cancelled = true; };
  }, [session]);

  const loadPrompt = useCallback(async (id: string) => {
    const current = ++revision.current;
    setDefinition(null);
    setDraftState(null);
    setPromptRetry(false);
    if (!isVersioned(id)) {
      setPromptStatus("Egendefinert mal · parameterredigering er ikke tilgjengelig");
      return;
    }
    setPromptStatus("Henter tekstmal …");
    try {
      const res = await session.fetch("/api/llm/prompt-definitions/" + encodeURIComponent(id), { cache: "no-store" });
      if (!res.ok) throw new Error("prompt unavailable");
      const loaded: PromptDefinition = await res.json();
      if (current !== revision.current) return;
      setDefinition(loaded);
      setDraftState(drafts.current.get(id) ?? baselineDraft(loaded));
      setPromptStatus("");
    } catch {
      if (current === revision.current) {
        setPromptStatus("Kunne ikke hente tekstmalen. Prøv igjen.");
        setPromptRetry(true);
      }
    }
  }, [session]);

  useEffect(() => { loadPrompt(scenario); }, [scenario, loadPrompt]);

  const setScenario = useCallback((id: string) => {
    setScenarioState(id);
    setTemplateStatus("");
  }, []);

  const setDraftField = useCallback((field: keyof PromptDraft, value: string) => {
    setDraftState(prev => {
      if (!prev) return prev;
      const next = { ...prev, [field]: value };
      drafts.current.set(scenario, next);
      return next;
    });
  }, [scenario]);

  const resetPrompt = useCallback(() => {
    if (!definition) return;
    const base = baselineDraft(definition);
    drafts.current.set(scenario, base);
    setDraftState(base);
  }, [definition, scenario]);

  const activeOverrides = useMemo(
    () => definition && draft && definition.prompt.id === scenario ? draftOverrides(draft, definition) : null,
    [definition, draft, scenario],
  );

  const promptValid = useMemo(
    () => !definition || !draft || isValid(draft, definition), [definition, draft]);

  const buildChoice = useCallback((reveal: boolean): SummaryChoice | null => {
    if (scenario !== "egendefinert") {
      if (!definition && isVersioned(scenario)) {
        setPromptStatus("Tekstmalen er ikke klar. Hent tekstmalen på nytt før generering.");
        if (reveal) latest.current.revealPrompt();
        return null;
      }
      if (activeOverrides && definition && draft && !isValid(draft, definition)) {
        if (reveal) latest.current.revealPrompt();
        setPromptStatus("Kontroller parametergrensene. Brukerprompten må inneholde {transkripsjon} nøyaktig én gang.");
        return null;
      }
      return { scenario, ...(activeOverrides ? { overrides: draftValues(draft!, definition!) } : {}) };
    }
    const text = instructions.trim();
    if (!text) {
      setTemplateStatus("Skriv egne instruksjoner før du lager referatet.");
      return null;
    }
    setTemplateStatus("");
    return { scenario, instruksjoner: text };
  }, [scenario, definition, draft, activeOverrides, instructions]);

  const scenarioTitle = useCallback((id: string) =>
    scenarios.find(item => item.id === id)?.tittel
    ?? FALLBACK_SCENARIOS.find(item => item.id === id)?.tittel ?? "Møtereferat", [scenarios]);

  const capture = useCallback((payload: Record<string, unknown> & { transkripsjon: string; scenario: string; overrides?: PromptValues }) => {
    setLastRequest({
      transcript: payload.transkripsjon, model: (payload.modell as string) || "",
      scenario: payload.scenario, overrides: payload.overrides ?? null,
      definition: definition?.prompt.id === payload.scenario ? definition : null,
    });
  }, [definition]);

  const generate = useCallback(async (transcript: string, source: TranscriptSource | null) => {
    if (summaryBusy.current) return;
    if (!transcript.trim()) { alert("Ingen transkripsjon å generere referat fra."); return; }
    const choice = buildChoice(true);
    if (!choice) return;
    const title = "📝 " + scenarioTitle(choice.scenario);
    summaryBusy.current = true;
    liveAbort.current?.abort();
    setSummary(prev => ({ ...prev, generating: true, error: null, progress: "Kobler til …" }));
    setLive(prev => ({ ...prev, visible: true, open: true, updating: true, status: "Kobler til …" }));
    const payload = { transkripsjon: transcript, ...choice, ...(latest.current.model ? { modell: latest.current.model } : {}) };
    capture(payload);
    try {
      const { key, result } = await runLlmJob({
        session, action: "referat", payload, meetingId: currentMeetingId(),
        onProgress: message => {
          setSummary(prev => ({ ...prev, progress: message }));
          setLive(prev => ({ ...prev, status: message }));
        },
      });
      setSummary(prev => ({
        generating: false, visible: true, title, progress: "", text: result.tekst, model: result.modell ?? "",
        promptTitle: result.prompt?.title ?? "", warnings: cleanWarnings(result), error: null,
        previous: prev.text || null,
      }));
      setLive(prev => ({
        ...prev, updating: false, previous: prev.text || null, text: result.tekst, title,
        warnings: cleanWarnings(result),
        status: "generert " + new Date().toLocaleTimeString("nb-NO", { hour: "2-digit", minute: "2-digit" }),
        info: "Modell: " + (result.modell || "") + (result.prompt ? " · " + result.prompt.title : ""),
      }));
      latest.current.onGenerated({ key, transcript, summary: result.tekst, title: result.prompt?.title || "Referat", source, at: new Date() });
    } catch (error) {
      setSummary(prev => ({ ...prev, generating: false, error: (error as Error).message }));
      setLive(prev => ({ ...prev, updating: false, status: "Kunne ikke generere: " + (error as Error).message }));
    } finally {
      summaryBusy.current = false;
    }
  }, [buildChoice, scenarioTitle, capture, session]);

  const updateLive = useCallback(async (transcript: string, words: number, source: TranscriptSource | null = "sanntid") => {
    if (!latest.current.llmAvailable || liveBusy.current || !transcript.trim()) return;
    const choice = buildChoice(false);
    if (!choice) return;
    liveBusy.current = true;
    liveWords.current = words;
    const controller = new AbortController();
    liveAbort.current = controller;
    setLive(prev => ({ ...prev, visible: true, open: true, updating: true, status: "oppdaterer …" }));
    const payload = { transkripsjon: transcript, ...choice, ...(latest.current.model ? { modell: latest.current.model } : {}) };
    capture(payload);
    try {
      const { key, result } = await runLlmJob({
        session, action: "rullerende_referat", payload, meetingId: currentMeetingId(),
        onProgress: message => setLive(prev => ({ ...prev, status: message })), signal: controller.signal,
      });
      setLive(prev => ({
        ...prev, updating: false, previous: prev.text || null, text: result.tekst,
        warnings: cleanWarnings(result), title: "Utkast: " + scenarioTitle(choice.scenario),
        status: "sist oppdatert " + new Date().toLocaleTimeString("nb-NO", { hour: "2-digit", minute: "2-digit" }),
        info: "Modell: " + (result.modell || "") + (result.prompt ? " · " + result.prompt.title : ""),
      }));
      latest.current.onGenerated({ key, transcript, summary: result.tekst, title: result.prompt?.title || "Referat", source, at: new Date() });
    } catch (error) {
      if (!controller.signal.aborted) {
        const message = "Kunne ikke oppdatere: " + (error as Error).message;
        setLive(prev => ({ ...prev, updating: false, status: message }));
      }
    } finally {
      liveBusy.current = false;
      liveAbort.current = null;
      setLive(prev => prev.updating ? { ...prev, updating: false } : prev);
    }
  }, [buildChoice, capture, scenarioTitle, session]);

  const checkLiveThreshold = useCallback((words: number, transcript: string) => {
    if (!live.auto || liveBusy.current) return;
    const first = liveWords.current === 0 && words >= LIVE_THRESHOLD;
    const next = liveWords.current > 0 && words - liveWords.current >= LIVE_DELTA;
    if (first || next) updateLive(transcript, words);
  }, [live.auto, updateLive]);

  const setLiveAuto = useCallback((auto: boolean) => setLive(prev => ({ ...prev, auto })), []);
  const toggleLiveOpen = useCallback(() => setLive(prev => ({ ...prev, open: !prev.open })), []);

  const resetSummary = useCallback(() => {
    liveAbort.current?.abort();
    liveBusy.current = false;
    liveWords.current = 0;
    setSummary(EMPTY_SUMMARY);
    setLive(EMPTY_LIVE);
  }, []);

  const resetBatchSummary = useCallback(() => {
    setSummary(EMPTY_SUMMARY);
    setLive(EMPTY_LIVE);
  }, []);

  const busy = summary.generating || live.updating;

  return {
    scenarios, scenario, setScenario, scenarioTitle, instructions, setInstructions, templateStatus,
    definition, draft, setDraftField, resetPrompt, promptStatus, promptRetry,
    retryPrompt: () => loadPrompt(scenario), activeOverrides, promptValid, buildChoice,
    summary, live, lastRequest, busy,
    generate, updateLive, checkLiveThreshold, setLiveAuto, toggleLiveOpen, resetSummary, resetBatchSummary,
  };
}

function cleanWarnings(result: LlmResult): string[] {
  return Array.isArray(result.advarsler)
    ? result.advarsler.filter(value => typeof value === "string" && value.trim()) : [];
}
