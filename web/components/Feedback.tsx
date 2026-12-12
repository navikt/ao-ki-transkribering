"use client";

import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { useApp } from "./AppProvider";
import type { GenerationRecord } from "@/hooks/useSummary";
import type { FeedbackConfig } from "@/lib/types";

export function useFeedbackConfig() {
  const { session } = useApp();
  const [config, setConfig] = useState<FeedbackConfig>({ enabled: false });
  useEffect(() => {
    let cancelled = false;
    (async () => {
      try {
        const res = await session.fetch("/api/feedback/config", { cache: "no-store" });
        if (res.ok && !cancelled) setConfig(await res.json());
      } catch { /* Feedback availability must not affect recording. */ }
    })();
    return () => { cancelled = true; };
  }, [session]);
  return config;
}

interface Props {
  config: FeedbackConfig;
  generations: GenerationRecord[];
  openSignal: number;
}

interface Pending {
  id: string;
  body: Record<string, unknown>;
}

const CATEGORIES: [string, string][] = [
  ["general", "Generelt"], ["transcription", "Ord eller setninger i transkripsjonen"],
  ["speakers", "Hvem som sa hva"], ["summary_accuracy", "Feil i referatet"],
  ["missing_content", "Noe mangler"], ["speed", "Ventetid"], ["usability", "Brukervennlighet"],
];

const RATING_LABELS = ["Ikke nyttig", "Lite nyttig", "Middels nyttig", "Nyttig", "Svært nyttig"];

export function Feedback({ config, generations, openSignal }: Props) {
  const { session } = useApp();
  const root = useRef<HTMLDetailsElement>(null);
  const [open, setOpen] = useState(false);
  const [target, setTarget] = useState("general");
  const [rating, setRating] = useState(0);
  const [category, setCategory] = useState("general");
  const [comment, setComment] = useState("");
  const [status, setStatus] = useState("");
  const [sending, setSending] = useState(false);
  const [buttonText, setButtonText] = useState("Send tilbakemelding");
  const [done, setDone] = useState(false);
  const [caseId, setCaseId] = useState("");
  const pending = useRef<Pending | null>(null);
  const dirty = useRef(false);
  const lastSignal = useRef(openSignal);

  const mark = <T,>(setter: (value: T) => void) => (value: T) => { dirty.current = true; setter(value); };

  // Prefer the latest generated referat as default target until the user has edited the form.
  useEffect(() => {
    if (dirty.current || pending.current) return;
    const latestGeneration = generations.at(-1);
    if (latestGeneration) setTarget(latestGeneration.key);
  }, [generations, open]);

  useEffect(() => {
    if (openSignal === lastSignal.current) return;
    lastSignal.current = openSignal;
    setOpen(true);
    requestAnimationFrame(() => root.current?.scrollIntoView({ behavior: "smooth", block: "start" }));
  }, [openSignal]);

  const generation = generations.find(item => item.key === target);
  const chooseTarget = (value: string) => {
    dirty.current = true;
    setTarget(value);
  };

  const reset = () => {
    pending.current = null;
    dirty.current = false;
    setRating(0); setCategory("general"); setComment("");
    setStatus(""); setDone(false); setCaseId(""); setButtonText("Send tilbakemelding");
  };

  const submit = useCallback(async (event: FormEvent) => {
    event.preventDefault();
    if (sending) return;
    if (!pending.current) {
      if (!Number.isInteger(rating) || rating < 1 || rating > 5) {
        setStatus("Velg en vurdering fra 1 til 5.");
        return;
      }
      pending.current = {
        id: crypto.randomUUID(),
        body: { rating, category, comment, ...(generation ? { job_id: target } : {}) },
      };
    }
    const current = pending.current!;
    setSending(true);
    setButtonText("Sender …");
    let definitive = false;
    try {
      setStatus("Lagrer tilbakemeldingen …");
      const response = await session.fetch(`/api/feedback/${current.id}`, {
        method: "PUT", headers: { "Content-Type": "application/json" }, body: JSON.stringify(current.body),
      });
      if (!response.ok) {
        definitive = [403, 404, 409, 413, 422].includes(response.status);
        const error = await response.json().catch(() => ({}));
        throw new Error(typeof error.detail === "string" ? error.detail : "Kunne ikke lagre tilbakemeldingen.");
      }
      const result = await response.json();
      setStatus("Takk! Tilbakemeldingen din hjelper oss å forbedre Transkriberit.");
      setCaseId(result.case_id);
      setDone(true);
    } catch (error) {
      if (definitive) pending.current = null;
      setStatus(definitive ? (error as Error).message
        : "Kunne ikke bekrefte lagring. Prøv igjen – du trenger ikke fylle ut på nytt.");
      setButtonText(definitive ? "Send tilbakemelding" : "Prøv igjen");
    } finally {
      setSending(false);
    }
  }, [sending, rating, category, comment, generation, target, session]);

  if (!config.enabled) return null;

  return (
    <details ref={root} className="session-feedback" open={open} onToggle={event => setOpen(event.currentTarget.open)}>
      <summary><span>Hvordan fungerte det?</span><span className="feedback-subtitle">Gi oss en kort tilbakemelding</span></summary>
      <form onSubmit={submit}>
        <fieldset disabled={sending} hidden={done}>
          <legend className="feedback-sr-only">Tilbakemelding</legend>
          <div className="feedback-field">
            <label htmlFor="feedback-target">Hva vil du vurdere?</label>
            <select id="feedback-target" value={target} onChange={event => chooseTarget(event.target.value)}>
              <option value="general">Tjenesten generelt</option>
              {generations.map(item => (
                <option key={item.key} value={item.key}>
                  {item.title} · {item.at.toLocaleTimeString("nb-NO", { hour: "2-digit", minute: "2-digit" })}
                </option>
              ))}
            </select>
          </div>
          <div className="feedback-field">
            <p id="feedback-rating-label">Hvor nyttig var det?</p>
            <div className="feedback-ratings" role="group" aria-labelledby="feedback-rating-label">
              {RATING_LABELS.map((label, i) => (
                <button key={i} type="button" aria-pressed={rating === i + 1} aria-label={`${i + 1} – ${label}`}
                  onClick={() => mark(setRating)(i + 1)}>{i + 1}</button>
              ))}
            </div>
            <div className="feedback-scale"><span>Ikke nyttig</span><span>Svært nyttig</span></div>
          </div>
          <div className="feedback-field">
            <label htmlFor="feedback-category">Hva gjelder det? <span className="feedback-optional">Valgfritt</span></label>
            <select id="feedback-category" value={category} onChange={event => mark(setCategory)(event.target.value)}>
              {CATEGORIES.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select>
          </div>
          <div className="feedback-field">
            <label htmlFor="feedback-comment">Er det noe vi bør vite? <span className="feedback-optional">Valgfritt</span></label>
            <textarea id="feedback-comment" rows={3} maxLength={4000} value={comment}
              placeholder="Hva fungerte bra, eller hva kunne vært bedre?" aria-describedby="feedback-comment-help"
              onChange={event => mark(setComment)(event.target.value)} />
            <p id="feedback-comment-help" className="feedback-help">Unngå navn og andre personopplysninger i kommentaren.</p>
          </div>
        </fieldset>
        <details className="feedback-privacy">
          <summary>Hvem kan se tilbakemeldingen?</summary>
          <p>Teamet som forbedrer Transkriberit, følger opp tilbakemeldingen. Vurdering, kommentar og teknisk informasjon lagres.
            Transkripsjon, referat og lyd lagres ikke. Opprydding starter etter 30 dager.</p>
        </details>
        <div className="feedback-actions">
          <button type="submit" className="knapp knapp-primær" hidden={done} disabled={sending}>{buttonText}</button>
          <button type="button" className="knapp knapp-sekundær" hidden={!done} onClick={reset}>Gi en ny tilbakemelding</button>
        </div>
        <p role="status" aria-live="polite" className="feedback-status">{status}</p>
        {done && <details className="feedback-privacy"><summary>Vis referanse</summary><p>{caseId}</p></details>}
      </form>
    </details>
  );
}
