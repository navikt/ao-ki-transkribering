"use client";

import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { useApp } from "./AppProvider";
import type { GenerationRecord } from "@/hooks/useSummary";
import type { AudioSource, FeedbackConfig, TranscriptSource } from "@/lib/types";

export function useFeedbackConfig() {
  const { session } = useApp();
  const [config, setConfig] = useState<FeedbackConfig>({ enabled: false, attachments: false, audio: false });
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
  currentTarget: TranscriptSource | null;
  transcriptFor: (source: TranscriptSource) => string;
  audioFor: (source: TranscriptSource | null) => AudioSource | null;
  openSignal: number;
}

interface Pending {
  id: string;
  audioSource: AudioSource | null;
  audio: Blob | null;
  body: Record<string, unknown>;
}

const CATEGORIES: [string, string][] = [
  ["general", "Generelt"], ["transcription", "Ord eller setninger i transkripsjonen"],
  ["speakers", "Hvem som sa hva"], ["summary_accuracy", "Feil i referatet"],
  ["missing_content", "Noe mangler"], ["speed", "Ventetid"], ["usability", "Brukervennlighet"],
];

const RATING_LABELS = ["Ikke nyttig", "Lite nyttig", "Middels nyttig", "Nyttig", "Svært nyttig"];
const AUDIO_TYPES: Record<string, string> = {
  wav: "audio/wav", mp3: "audio/mpeg", m4a: "audio/mp4", mp4: "audio/mp4",
  webm: "audio/webm", ogg: "audio/ogg", flac: "audio/flac",
};

export function Feedback({ config, generations, currentTarget, transcriptFor, audioFor, openSignal }: Props) {
  const { session } = useApp();
  const root = useRef<HTMLDetailsElement>(null);
  const [open, setOpen] = useState(false);
  const [target, setTarget] = useState("general");
  const [rating, setRating] = useState(0);
  const [category, setCategory] = useState("general");
  const [comment, setComment] = useState("");
  const [attach, setAttach] = useState(false);
  const [withAudio, setWithAudio] = useState(false);
  const [file, setFile] = useState<File | null>(null);
  const [status, setStatus] = useState("");
  const [sending, setSending] = useState(false);
  const [buttonText, setButtonText] = useState("Send tilbakemelding");
  const [done, setDone] = useState(false);
  const [caseId, setCaseId] = useState("");
  const pending = useRef<Pending | null>(null);
  const dirty = useRef(false);
  const lastSignal = useRef(openSignal);

  const mark = <T,>(setter: (value: T) => void) => (value: T) => { dirty.current = true; setter(value); };

  // Prefer the active transcript as default target until the user has edited the form.
  useEffect(() => {
    if (dirty.current || pending.current) return;
    const latestGeneration = generations.at(-1);
    if (latestGeneration) setTarget(latestGeneration.key);
    else if (currentTarget && transcriptFor(currentTarget)?.trim()) setTarget(prev => prev === "general" ? currentTarget : prev);
  }, [generations, currentTarget, transcriptFor, open]);

  useEffect(() => {
    if (openSignal === lastSignal.current) return;
    lastSignal.current = openSignal;
    setOpen(true);
    requestAnimationFrame(() => root.current?.scrollIntoView({ behavior: "smooth", block: "start" }));
  }, [openSignal]);

  const generation = generations.find(item => item.key === target);
  const content = generation
    ? { transcript: generation.transcript, summary: generation.summary, audio: audioFor(generation.source) }
    : target === "batch" || target === "sanntid"
      ? { transcript: transcriptFor(target), summary: undefined, audio: audioFor(target) }
      : { transcript: "", summary: undefined, audio: null };

  const chooseTarget = (value: string) => {
    dirty.current = true;
    setTarget(value);
    setWithAudio(false);
    setFile(null);
  };

  const reset = () => {
    pending.current = null;
    dirty.current = false;
    setRating(0); setCategory("general"); setComment(""); setAttach(false); setWithAudio(false);
    setFile(null); setStatus(""); setDone(false); setCaseId(""); setButtonText("Send tilbakemelding");
  };

  const submit = useCallback(async (event: FormEvent) => {
    event.preventDefault();
    if (sending) return;
    if (!pending.current) {
      if (!Number.isInteger(rating) || rating < 1 || rating > 5) {
        setStatus("Velg en vurdering fra 1 til 5.");
        return;
      }
      const doAttach = config.attachments && attach;
      if (doAttach && !content.transcript?.trim()) {
        setStatus("Ingen transkripsjon å dele. Velg et referat eller en transkripsjon ovenfor.");
        return;
      }
      const includeAudio = doAttach && config.audio && withAudio;
      const source: AudioSource | null = file ? { label: file.name, read: async () => file } : content.audio;
      if (includeAudio && !source) {
        setStatus("Velg en lydfil, eller fjern avhukingen for lyd.");
        return;
      }
      pending.current = {
        id: crypto.randomUUID(), audioSource: includeAudio ? source : null, audio: null,
        body: {
          rating, category, comment, attach: doAttach,
          ...(generation ? { job_id: target } : doAttach ? { transcript: content.transcript } : {}),
        },
      };
    }
    const current = pending.current!;
    setSending(true);
    setButtonText("Sender …");
    let definitive = false;
    try {
      if (current.audioSource && !current.body.audio_sha256) {
        setStatus("Klargjør lyd …");
        if (!current.audio) {
          try { current.audio = await current.audioSource.read(); }
          catch {
            definitive = true;
            throw new Error("Kunne ikke hente lyden. Stopp opptaket, eller velg lydfilen manuelt.");
          }
        }
        const audio = current.audio;
        if (!audio?.size || audio.size > (config.max_audio_bytes ?? 350 * 1024 * 1024)) {
          definitive = true;
          throw new Error("Velg en lydfil på under 350 MB.");
        }
        const suffix = (audio as File).name?.split(".").pop()?.toLowerCase() ?? "";
        const type = audio.type && audio.type !== "application/octet-stream" ? audio.type : AUDIO_TYPES[suffix];
        setStatus("Laster opp lyd … Dette kan ta litt tid.");
        const response = await session.fetch(`/api/feedback/${current.id}/audio`, {
          method: "PUT", headers: { "Content-Type": type || "application/octet-stream" }, body: audio,
        });
        if (!response.ok) {
          definitive = [403, 404, 409, 413, 415, 422].includes(response.status);
          const error = await response.json().catch(() => ({}));
          throw new Error(typeof error.detail === "string" ? error.detail : "Kunne ikke laste opp lyden.");
        }
        const uploaded = await response.json();
        if (!/^[0-9a-f]{64}$/.test(uploaded.sha256 || "")) throw new Error("Ufullstendig svar fra lydopplastingen.");
        current.body.audio_sha256 = uploaded.sha256;
      }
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
      current.audio = null;
    } catch (error) {
      if (definitive) pending.current = null;
      setStatus(definitive ? (error as Error).message
        : "Kunne ikke bekrefte lagring. Prøv igjen – du trenger ikke fylle ut på nytt.");
      setButtonText(definitive ? "Send tilbakemelding" : "Prøv igjen");
    } finally {
      setSending(false);
    }
  }, [sending, rating, config, attach, content.transcript, content.audio, withAudio, file, category, comment, generation, target, session]);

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
              <option value="batch">Transkripsjonen fra lydfil</option>
              <option value="sanntid">Transkripsjonen fra opptaket</option>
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
          {config.attachments && (
            <div className="feedback-attachments">
              <label className="feedback-check">
                <input type="checkbox" checked={attach} onChange={event => mark(setAttach)(event.target.checked)} />
                <span>Del møteinnhold for å hjelpe oss å undersøke</span>
              </label>
              <p className="feedback-help">Valgfritt. Del bare innhold som er avklart for dette formålet.</p>
              {attach && (
                <div>
                  <p>{content.summary
                    ? "Du deler transkripsjonen som ble brukt, og det opprinnelige referatet. Bearbeidet tekst deles ikke."
                    : "Du deler den valgte transkripsjonen."}</p>
                  <details className="feedback-preview-details">
                    <summary>Se teksten som blir delt</summary>
                    <pre>{`Transkripsjon:\n${content.transcript || "(ingen tekst)"}${content.summary ? "\n\nReferat:\n" + content.summary : ""}`}</pre>
                  </details>
                  {config.audio && (
                    <div>
                      <label className="feedback-check">
                        <input type="checkbox" checked={withAudio} onChange={event => mark(setWithAudio)(event.target.checked)} />
                        <span>{content.audio ? "Del lyden som allerede finnes i denne nettleseren" : "Legg også ved lyd"}</span>
                      </label>
                      {withAudio && (
                        <div>
                          <p className="feedback-help">{file
                            ? `Valgt lydfil: ${file.name} (${(file.size / 1024 / 1024).toFixed(1)} MB)`
                            : content.audio?.label || "Ingen lokal lyd er tilgjengelig for dette valget. Gjenopprett opptaket hvis det finnes, eller velg en lydfil."}</p>
                          <details open={!content.audio || !!file}>
                            <summary>{content.audio ? "Bruk en annen lydfil" : "Velg lydfil"}</summary>
                            <label htmlFor="feedback-audio-file">Lydfil</label>
                            <input id="feedback-audio-file" type="file" accept="audio/*,video/webm"
                              onChange={event => mark(setFile)(event.target.files?.[0] ?? null)} />
                          </details>
                          <p className="feedback-help">Hele lydfilen deles. Maks. 350 MB.</p>
                        </div>
                      )}
                    </div>
                  )}
                </div>
              )}
            </div>
          )}
        </fieldset>
        <details className="feedback-privacy">
          <summary>Hvem kan se tilbakemeldingen?</summary>
          <p>Teamet som forbedrer Transkriberit, følger opp tilbakemeldingen. Vurdering, kommentar og teknisk informasjon lagres.
            Møteinnhold og lyd deles bare når du velger det. Opprydding starter etter 30 dager.</p>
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
