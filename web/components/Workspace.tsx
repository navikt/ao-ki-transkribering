"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { AppProvider, useApp } from "./AppProvider";
import { DiagnosticsPanel, ModelSelect, PromptPanel } from "./AdvancedPanels";
import { Feedback, useFeedbackConfig } from "./Feedback";
import { ReferatEditor } from "./ReferatEditor";
import { LiveSummary, SummaryPanel } from "./Summary";
import { Dialog, SpeakerRow } from "./Transcript";
import { useBatchTranscription } from "@/hooks/useBatchTranscription";
import { useLiveRecording } from "@/hooks/useLiveRecording";
import { useSummary, type GenerationRecord } from "@/hooks/useSummary";
import { useSystemStatus } from "@/hooks/useSystemStatus";
import { resetMeetingId } from "@/lib/meeting";
import { statusClass, statusText } from "@/lib/models";
import {
  buildDialog, countWords, dialogToText, formatDuration, formatTime, speakerClass, speakerName, uniqueSpeakers,
  type DialogLine, type SpeakerNames,
} from "@/lib/transcript";
import type { AudioSource, SystemStatus, TranscriptSource } from "@/lib/types";
import { recordingTime } from "@/lib/util";

type View = "simple" | "advanced";
type Tab = "transcription" | "prompt" | "diagnostics";
const TABS: { id: Tab; label: string }[] = [
  { id: "transcription", label: "Transkripsjon" },
  { id: "prompt", label: "Prompt og modell" },
  { id: "diagnostics", label: "Diagnostikk" },
];

export function Workspace() {
  return <AppProvider><WorkspaceView /></AppProvider>;
}

function WorkspaceView() {
  const { loginRequired, loginUrl, recover, copy, copyStatus } = useApp();
  const [view, setView] = useState<View>("simple");
  const [tab, setTab] = useState<Tab>("transcription");
  const [source, setSource] = useState<TranscriptSource>("sanntid");
  const [speakers, setSpeakers] = useState("2");
  const [consent, setConsent] = useState(false);
  const [showSegments, setShowSegments] = useState(false);
  const [names, setNames] = useState<SpeakerNames>({ batch: {}, sanntid: {} });
  const [generations, setGenerations] = useState<GenerationRecord[]>([]);
  const [feedbackSignal, setFeedbackSignal] = useState(0);
  const [recoveryStatus, setRecoveryStatus] = useState("");
  const [fileRecording, setFileRecording] = useState<{ seconds: number } | null>(null);
  const [fileInputKey, setFileInputKey] = useState(0);
  const mediaRecorder = useRef<MediaRecorder | null>(null);
  const [txLocked, setTxLocked] = useState(false);
  const [sumLocked, setSumLocked] = useState(false);

  const sys = useSystemStatus({ transcriptionLocked: txLocked, summaryLocked: sumLocked });
  const feedbackConfig = useFeedbackConfig();

  const txOk = sys.load === "loading" || sys.transcriptionAvailable;
  const llmOk = sys.load === "loading" || sys.llmAvailable;
  const canUseAudio = consent && txOk;

  const live = useLiveRecording({
    model: sys.transcriptionModel, speakers: Number(speakers),
    onModelResolved: sys.setTranscriptionModel,
  });
  const batch = useBatchTranscription({ model: sys.transcriptionModel, speakers: Number(speakers) });

  const summary = useSummary({
    model: sys.summaryModel, llmAvailable: llmOk,
    revealPrompt: () => { setView("advanced"); setTab("prompt"); },
    onGenerated: record => setGenerations(prev => [...prev, record].slice(-10)),
  });

  useEffect(() => { setTxLocked(live.active || fileRecording !== null); }, [live.active, fileRecording]);
  useEffect(() => { setSumLocked(summary.busy); }, [summary.busy]);

  useEffect(() => {
    document.body.dataset.view = view;
    document.body.dataset.advancedTab = tab;
  }, [view, tab]);

  const batchLines = useMemo<DialogLine[]>(() => buildDialog(batch.result?.segmenter ?? []), [batch.result]);
  const transcriptFor = useCallback((target: TranscriptSource) => {
    if (target === "batch") return dialogToText(batchLines, names, "batch");
    return dialogToText(live.lines, names, "sanntid");
  }, [batchLines, live.lines, names]);

  const liveText = transcriptFor("sanntid");
  const liveWords = useMemo(() => countWords(live.lines.map(line => line.text).join(" ")), [live.lines]);
  const { checkLiveThreshold } = summary;
  useEffect(() => {
    if (live.active) checkLiveThreshold(liveWords, liveText);
  }, [live.active, liveWords, liveText, checkLiveThreshold]);

  const hasBatch = batch.result !== null;
  const activeSource: TranscriptSource | null = source === "batch" ? (hasBatch ? "batch" : null) : (live.started ? "sanntid" : null);

  const audioFor = useCallback((target: TranscriptSource | null): AudioSource | null => {
    if (target === "batch" && batch.audio) {
      const file = batch.audio;
      return { label: "Den opprinnelige lydfilen fra denne transkripsjonen deles i sin helhet.", read: async () => file };
    }
    const archive = live.archive;
    if (target === "sanntid" && archive && !archive.disposed) {
      return {
        label: "Opptaket hentes direkte fra nettleserlagringen. Du trenger ikke laste ned eller velge fil. Hele opptaket deles, også tale etter at referatet ble laget. Stopp opptaket før du sender.",
        read: async () => {
          if (archive.disposed || !archive.stopped) throw new Error("Opptaket er ikke tilgjengelig eller er fortsatt aktivt.");
          return archive.wav();
        },
      };
    }
    return null;
  }, [batch.audio, live.archive]);

  const setName = (src: TranscriptSource) => (n: number, name: string) =>
    setNames(prev => ({ ...prev, [src]: { ...prev[src], [n]: name } }));

  const switchSource = (next: TranscriptSource) => {
    if (live.active || fileRecording) return;
    setSource(next);
  };

  // ---- Batch: MediaRecorder capture ----
  const startFileRecording = async () => {
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      const chunks: Blob[] = [];
      const recorder = new MediaRecorder(stream);
      recorder.ondataavailable = event => { if (event.data.size > 0) chunks.push(event.data); };
      recorder.onstop = () => {
        stream.getTracks().forEach(track => track.stop());
        batch.upload(new Blob(chunks, { type: "audio/webm" }), "opptak.webm");
      };
      recorder.start(1000);
      mediaRecorder.current = recorder;
      setFileRecording({ seconds: 0 });
    } catch (err) {
      batch.setError("Mikrofontilgang nektet: " + (err as Error).message);
    }
  };
  const stopFileRecording = () => {
    if (mediaRecorder.current && mediaRecorder.current.state !== "inactive") mediaRecorder.current.stop();
    mediaRecorder.current = null;
    setFileRecording(null);
  };
  useEffect(() => {
    if (!fileRecording) return;
    const timer = setInterval(() => setFileRecording(prev => prev && { seconds: prev.seconds + 1 }), 1000);
    return () => clearInterval(timer);
  }, [fileRecording !== null]); // eslint-disable-line react-hooks/exhaustive-deps

  // ---- Reset flows ----
  const newBatch = () => {
    resetMeetingId();
    batch.reset();
    summary.resetBatchSummary();
    setFileInputKey(key => key + 1);
  };
  const resetLive = () => {
    if (live.active) return;
    if (live.archive) { live.setError("Slett lokal lyd før du nullstiller transkripsjonen."); return; }
    resetMeetingId();
    live.reset();
    summary.resetSummary();
  };

  const generate = () => {
    const target = activeSource ?? source;
    summary.generate(transcriptFor(target), activeSource);
  };

  const feedbackTarget: TranscriptSource | null = activeSource ?? (live.archive && !live.archive.disposed ? "sanntid" : null);

  const batchSpeakers = useMemo(() => uniqueSpeakers((batch.result?.segmenter ?? []).map(segment => segment.taler)), [batch.result]);
  const liveSpeakers = useMemo(() => uniqueSpeakers(live.lines.map(line => line.speaker)), [live.lines]);

  const llmTitle = llmOk ? undefined : sys.llmMessage || "AI-modellen er ikke tilgjengelig nå";
  const llmDisabled = !llmOk || summary.summary.generating;

  const warnings = capabilityWarnings(sys.status, sys.load === "error");
  const transcript = (
    <div className="transkripsjon-kolonne">
      {source === "sanntid" ? (
        <LiveTranscript
          live={live} names={names} speakers={liveSpeakers} setName={setName("sanntid")}
          onCopy={button => copy(liveText, { button })} onReset={resetLive}
        />
      ) : (
        <BatchTranscript
          lines={batchLines} result={batch.result} names={names} speakers={batchSpeakers}
          setName={setName("batch")} showSegments={showSegments} setShowSegments={setShowSegments}
          onCopy={button => copy(dialogToText(batchLines, names, "batch", true), { button })} onNew={newBatch}
        />
      )}
    </div>
  );

  const customInstructions = summary.scenario === "egendefinert" && (
    <div id="referat-egne-instruksjoner">
      <label htmlFor="referat-instruksjoner">Egne instruksjoner</label>
      <textarea id="referat-instruksjoner" rows={4} maxLength={4000} value={summary.instructions}
        onChange={event => summary.setInstructions(event.target.value)} />
    </div>
  );

  const startDisabled = !canUseAudio || live.archive !== null;

  return (
    <>
      <header className="app-header">
        <div className="app-header-innhold">
          <div className="app-header-tekst"><h1>Transkriberit</h1></div>
          <div className="view-switch" role="group" aria-label="Visning">
            <button type="button" aria-pressed={view === "simple"} onClick={() => setView("simple")}>Enkel</button>
            <button type="button" aria-pressed={view === "advanced"} onClick={() => setView("advanced")}>Avansert</button>
          </div>
          {feedbackConfig.enabled && (
            <button type="button" className="feedback-launch" data-usage-action="open_feedback"
              onClick={() => setFeedbackSignal(n => n + 1)}>Gi tilbakemelding</button>
          )}
          {summary.activeOverrides && <span className="workspace-custom" role="status">Egne innstillinger er aktive</span>}
        </div>
      </header>
      <main className="app-main">
        {loginRequired && (
          <div className="session-warning" role="alert">
            <span>Innloggingen er ikke lenger gyldig. Transkripsjon og referat venter. Et aktivt opptak fortsetter lokalt.</span>
            <a className="knapp knapp-sekundær" href={loginUrl} target="_blank" rel="noopener noreferrer">Logg inn igjen</a>
            <button className="knapp knapp-sekundær" onClick={async () => {
              setRecoveryStatus("Sjekker innlogging …");
              const restored = await recover();
              setRecoveryStatus(restored ? "Innlogging gjenopprettet" : "Innlogging mangler fortsatt. Bruk Logg inn igjen.");
            }}>Jeg har logget inn</button>
            <span role="status">{recoveryStatus}</span>
          </div>
        )}
        <div className="app-main-grid" data-lydkilde={source}>
          <div className="app-main-venstre">
            <div className="seksjon aktiv">
              {warnings && (
                <div className={"kapabilitet-varsel" + (warnings.error ? " kapabilitet-varsel--feil" : "")}
                  style={{ display: "block" }} aria-live="polite">{warnings.text}</div>
              )}
              <div className="mote-toolbar">
                <div className="mote-oppsett">
                  {view === "simple" && (
                    <ModelSelect id="transkripsjon-modell" label="Transkripsjonsmodell" state={sys.transcriptionModels}
                      value={sys.transcriptionModel} onChange={sys.setTranscriptionModel} />
                  )}
                  <label className="scenario-velger">
                    <span>Lydkilde</span>
                    <select value={source} disabled={live.active || fileRecording !== null}
                      onChange={event => switchSource(event.target.value as TranscriptSource)}>
                      <option value="sanntid">Mikrofon (sanntid)</option>
                      <option value="batch">Lydfil</option>
                    </select>
                  </label>
                  <label className="scenario-velger">
                    <span>Antall talere</span>
                    <select value={speakers} onChange={event => setSpeakers(event.target.value)}>
                      <option value="0">Auto-detekter</option>
                      <option value="2">2 (typisk Nav-møte)</option>
                      <option value="3">3</option>
                      <option value="4">4</option>
                    </select>
                  </label>
                </div>
                <div className="juridisk-kort">
                  <label className="checkbox-label juridisk-kontroll">
                    <input type="checkbox" className="checkbox-input" checked={consent}
                      onChange={event => setConsent(event.target.checked)} />
                    <span>Jeg bekrefter at opptak og transkripsjon er avklart med deltakerne, og at opplysningene kan behandles til dette formålet.</span>
                  </label>
                </div>

                {source === "batch" ? (
                  <div>
                    <h2 className="seksjon-tittel">Velg lydfil</h2>
                    <div className="opplast-rad">
                      <input key={fileInputKey} type="file" accept="audio/*,video/webm" className="form-filinngang"
                        disabled={!canUseAudio} title={txOk ? "" : sys.transcriptionMessage || "Transkripsjon er ikke tilgjengelig nå"}
                        onChange={event => { const file = event.target.files?.[0]; if (file) batch.upload(file, file.name); }} />
                    </div>
                    <details className="avansert">
                      <summary>Avanserte valg</summary>
                      <div className="avansert-innhold">
                        <div className="opptaks-rad opptaks-rad-kompakt">
                          <button className="knapp knapp-sekundær" data-usage-action="start_recording"
                            disabled={!canUseAudio || fileRecording !== null} onClick={startFileRecording}>Start opptak</button>
                          <button className="knapp knapp-sekundær" data-usage-action="stop_recording"
                            disabled={fileRecording === null} onClick={stopFileRecording}>Stopp og transkriber</button>
                          {fileRecording && (
                            <span className="timer" style={{ display: "inline" }}>
                              <span className="puls" /><span>{recordingTime(fileRecording.seconds)}</span>
                            </span>
                          )}
                        </div>
                      </div>
                    </details>
                    {batch.progress && (
                      <div className="fremdrift synlig">
                        <p className="fremdrift-tekst">{batch.progress.text}</p>
                        <div className="fremdrift-meta">
                          <span>{batch.progress.phase}</span>
                          <span>{batch.progress.elapsedSeconds > 0 ? progressTime(batch.progress.elapsedSeconds, batch.progress.estimatedTotal) : ""}</span>
                        </div>
                        <div className="fremdrift-bar-ytre">
                          <div className={"fremdrift-bar-indre" + (batch.progress.fraction == null ? " ubestemt" : "")}
                            style={batch.progress.fraction == null ? undefined : { width: (batch.progress.fraction * 100).toFixed(1) + "%" }} />
                        </div>
                      </div>
                    )}
                  </div>
                ) : (
                  <LiveControls live={live} startDisabled={startDisabled} title={txOk ? "" : sys.transcriptionMessage || "Transkripsjon er ikke tilgjengelig nå"}
                    restorable={!live.active && !live.archive && live.restorable !== null && canUseAudio}
                    onRestore={() => live.restorable && live.start(live.restorable)} />
                )}
              </div>
              {(batch.error || live.error) && (
                <div className="feil-boks" style={{ display: "block" }} role="alert">⚠️ {batch.error || live.error}</div>
              )}
            </div>
          </div>

          <div className="app-main-hoyre">
            {view === "advanced" && (
              <section className="advanced-workspace" aria-label="Avansert arbeidsflate">
                <div className="workspace-tabs" role="tablist" aria-label="Arbeidsflate" onKeyDown={event => {
                  const ids = TABS.map(item => item.id);
                  const index = ids.indexOf(tab);
                  const next = event.key === "ArrowRight" ? ids[(index + 1) % 3]
                    : event.key === "ArrowLeft" ? ids[(index + 2) % 3]
                    : event.key === "Home" ? ids[0] : event.key === "End" ? ids[2] : null;
                  if (next) {
                    event.preventDefault();
                    setTab(next);
                    requestAnimationFrame(() => document.getElementById("tab-" + next)?.focus());
                  }
                }}>
                  {TABS.map(item => (
                    <button key={item.id} type="button" id={"tab-" + item.id} role="tab" aria-controls={"workspace-" + item.id}
                      aria-selected={tab === item.id} tabIndex={tab === item.id ? 0 : -1} onClick={() => setTab(item.id)}>{item.label}</button>
                  ))}
                </div>
                <div id="workspace-transcription" role="tabpanel" aria-labelledby="tab-transcription" hidden={tab !== "transcription"}>
                  {tab === "transcription" && transcript}
                </div>
                <div id="workspace-prompt" role="tabpanel" aria-labelledby="tab-prompt" hidden={tab !== "prompt"}>
                  <PromptPanel
                    scenario={summary.scenario} definition={summary.definition} draft={summary.draft}
                    status={summary.promptStatus} retry={summary.promptRetry} busy={summary.busy}
                    custom={summary.activeOverrides !== null} onField={summary.setDraftField}
                    onReset={summary.resetPrompt} onRetry={summary.retryPrompt} model={sys.summaryModel}
                    instructions={customInstructions}
                    models={<>
                      <ModelSelect id="transkripsjon-modell" label="Transkripsjonsmodell" state={sys.transcriptionModels}
                        value={sys.transcriptionModel} onChange={sys.setTranscriptionModel} />
                      <ModelSelect id="referat-modell" label="Referatmodell" state={sys.summaryModels}
                        value={sys.summaryModel} onChange={sys.setSummaryModel} disabled={summary.busy} />
                    </>}
                  />
                </div>
                <div id="workspace-diagnostics" role="tabpanel" aria-labelledby="tab-diagnostics" hidden={tab !== "diagnostics"}>
                  <DiagnosticsPanel audio={live.diagnostics} request={summary.lastRequest} />
                </div>
              </section>
            )}
            {view === "simple" && (
              <details className="simple-transcription">
                <summary>Vis transkripsjon</summary>
                <div>{transcript}</div>
              </details>
            )}

            <div className="referat-kolonne">
              <div className="referat-oppsett">
                {view === "simple" && (
                  <ModelSelect id="referat-modell" label="Referatmodell" state={sys.summaryModels}
                    value={sys.summaryModel} onChange={sys.setSummaryModel} disabled={summary.busy} />
                )}
                <label className="scenario-velger">
                  <span>Tekstmal</span>
                  <select value={summary.scenario} disabled={summary.busy} onChange={event => summary.setScenario(event.target.value)}>
                    {summary.scenarios.map(item => (
                      <option key={item.id} value={item.id} title={item.beskrivelse || ""}>{item.tittel || summary.scenarioTitle(item.id)}</option>
                    ))}
                  </select>
                </label>
                {view === "simple" && customInstructions}
                <button className={"knapp knapp-sekundær knapp-xs" + (llmOk ? "" : " knapp-utilgjengelig")}
                  data-usage-action="generate_summary" disabled={llmDisabled} title={llmTitle} onClick={generate}>Generer</button>
                <span className="fotnote" role="status">{summary.templateStatus}</span>
              </div>
              {!summary.summary.visible && !summary.live.visible && (
                <div>
                  <h2 className="seksjon-tittel">Utkast</h2>
                  <div className="tomtilstand">Utkastet vises her når det er klart.</div>
                </div>
              )}
              {source === "sanntid" && (
                <LiveSummary live={summary.live} llmAvailable={llmOk} llmMessage={sys.llmMessage}
                  onToggle={summary.toggleLiveOpen} onAuto={summary.setLiveAuto}
                  onUpdate={() => summary.updateLive(liveText, liveWords)} />
              )}
              <SummaryPanel summary={summary.summary} />
              <ReferatEditor generatedText={summary.summary.text} />
            </div>
          </div>
        </div>
        <Feedback config={feedbackConfig} generations={generations} currentTarget={feedbackTarget}
          transcriptFor={transcriptFor} audioFor={audioFor} openSignal={feedbackSignal} />
      </main>
      {copyStatus && (
        <div className="handling-status" data-outcome={copyStatus.outcome} role="status" aria-live="polite" aria-atomic="true">
          {copyStatus.message}
        </div>
      )}
      <footer className="app-footer">
        <details className="service-status">
          <summary role="status">{footerSummary(sys.status, sys.load)}</summary>
          <div className="systeminfo-footer" aria-live="polite"><StatusChips status={sys.status} load={sys.load} /></div>
        </details>
      </footer>
    </>
  );
}

function progressTime(elapsed: number, estimate: number | null): string {
  if (!estimate) return formatDuration(elapsed);
  return `${formatDuration(elapsed)} · ca. ${formatDuration(Math.max(0, estimate - elapsed))} igjen`;
}

function capabilityWarnings(status: SystemStatus | null, failed: boolean): { text: string; error: boolean } | null {
  if (failed) return { text: "App-status kunne ikke sjekkes. Referatstatus kunne ikke sjekkes.", error: true };
  if (!status) return null;
  const messages: string[] = [];
  if (status.transcription?.status && !["ok", "starting"].includes(status.transcription.status)) {
    messages.push(status.transcription.message || "Transkripsjon er ikke tilgjengelig nå.");
  }
  if (status.llm?.status && status.llm.status !== "ok") {
    messages.push(status.llm.message || "Referat og sammendrag er ikke tilgjengelig nå.");
  }
  if (status.diarization?.status === "degraded") {
    messages.push(status.diarization.message || "Talerskille kan være begrenset.");
  }
  if (!messages.length) return null;
  const error = status.transcription?.status === "unavailable" || status.llm?.status === "unavailable"
    || status.llm?.status === "unauthorized";
  return { text: messages.join(" "), error };
}

function footerSummary(status: SystemStatus | null, load: string): string {
  if (load === "unauthorized") return "Systemstatus · innlogging kreves";
  if (load === "error") return "Systemstatus · kunne ikke sjekkes";
  if (!status) return "Systemstatus · sjekker";
  return [status.api, status.transcription, status.llm, status.diarization].every(service => service?.status === "ok")
    ? "Systemstatus · tilgjengelig" : "Systemstatus · krever oppmerksomhet";
}

function Chip({ label, text, status }: { label: string; text: string; status: string }) {
  return <span className={`status-chip status-chip--${status}`}><b>{label}</b> {text}</span>;
}

function StatusChips({ status, load }: { status: SystemStatus | null; load: string }) {
  if (load === "unauthorized") return <Chip label="Innlogging" text="kreves" status="feil" />;
  if (load === "error") return <><Chip label="API" text="ukjent" status="ukjent" /><Chip label="Transkripsjon" text="ukjent" status="ukjent" /><Chip label="LLM" text="ukjent" status="ukjent" /></>;
  if (!status) return <><Chip label="API" text="sjekker" status="ukjent" /><Chip label="Whisper" text="sjekker" status="ukjent" /><Chip label="Borealis" text="sjekker" status="ukjent" /></>;
  return (
    <>
      <Chip label="API" text={statusText(status.api?.status)} status={statusClass(status.api?.status)} />
      <Chip label="Transkripsjon" text={`${statusText(status.transcription?.status)} · ${status.transcription?.model || "ukjent modell"}`} status={statusClass(status.transcription?.status)} />
      <Chip label="LLM" text={`${statusText(status.llm?.status)} · ${status.llm?.model || "ukjent modell"}`} status={statusClass(status.llm?.status)} />
      <Chip label="Talerskille" text={statusText(status.diarization?.status)} status={statusClass(status.diarization?.status)} />
    </>
  );
}

type Live = ReturnType<typeof useLiveRecording>;

function LiveControls({ live, startDisabled, title, restorable, onRestore }: {
  live: Live; startDisabled: boolean; title: string; restorable: boolean; onRestore: () => void;
}) {
  const last = live.gaps.at(-1);
  return (
    <div>
      <div className="modul-kort">
        <div className="modul-tittel">Opptak</div>
        <p>Lyd lagres midlertidig i denne nettleseren, i opptil 8 timer. Last ned eller slett etter motet.</p>
        <div className="opptaks-rad">
          <button className="knapp knapp-fare" data-usage-action="start_recording" disabled={startDisabled || live.active}
            title={title} onClick={() => live.start()}>Start opptak</button>
          <button className="knapp knapp-sekundær" data-usage-action="stop_recording" disabled={!live.active} onClick={live.stop}>Stopp</button>
          {live.active && (
            <span className="timer" style={{ display: "inline" }} title="Opptak pågår">
              <span className="puls" /><span>{recordingTime(live.seconds)}</span>
            </span>
          )}
          <div className="mikrofonniva" data-tilstand={live.level.state}>
            <span id="mikrofonniva-label">Mikrofon</span>
            <div className="mikrofonniva-spor" role="meter" aria-labelledby="mikrofonniva-label" aria-valuemin={0} aria-valuemax={100}
              aria-valuenow={Math.round(live.level.level)} aria-valuetext={live.level.text}>
              <span style={{ transform: `scaleX(${live.level.level / 100})` }} />
            </div>
            <span className="mikrofonniva-status">{live.level.text}</span>
          </div>
        </div>
        <div>
          {restorable && <div><button onClick={onRestore}>Gjenopprett midlertidig opptak</button></div>}
          {live.archive && !live.active && (
            <div style={{ marginTop: ".75rem", padding: ".75rem 0", borderTop: "1px solid #ddd", fontSize: ".875rem", display: "flex", flexWrap: "wrap", alignItems: "center", gap: ".75rem" }}>
              <button type="button" className="knapp knapp-sekundær" onClick={live.download}>Last ned lyd</button>
              <button type="button" className="knapp knapp-sekundær" onClick={live.deleteAudio}>Slett lokal lyd</button>
              <button type="button" className="knapp knapp-sekundær" hidden={!live.archive.gaps?.length} onClick={live.downloadGapLog}>Last ned avbruddslogg</button>
              <span style={{ flexBasis: "100%" }}>Utløper etter 8 timer; opprydding ved neste besøk hvis siden er lukket. Nedlastede filer beholdes.</span>
            </div>
          )}
        </div>
        {live.started && live.status && (
          <div className="sanntid-status" style={{ display: live.status === "Tar opp …" ? "none" : "flex" }} role="status">
            <span>{live.status}</span>
          </div>
        )}
        <output>{live.coverage ? `${recordingTime(live.coverage.processed / 16000)} behandlet / ${recordingTime(live.coverage.captured / 16000)} tatt opp` : ""}</output>
        {live.health?.active && (
          <div className="opptak-helse" role="status" data-paused={String(live.health.paused)}>
            <span>{live.health.ended ? "Mikrofonen er frakoblet. Stopp og start et nytt opptak."
              : live.health.paused ? "Lydopptaket er avbrutt. Venter på lyd."
              : live.health.wake === "held" ? "Skjermen holdes våken under opptak."
              : "Skjermen kan gå i dvale. Hold siden synlig og enheten ulåst under opptak."}</span>
            {live.health.paused && !live.health.ended && (
              <button type="button" className="knapp knapp-sekundær" onClick={live.resume}>Fortsett opptak</button>
            )}
          </div>
        )}
        {last && (
          <p className="opptak-avbrudd" role="status">
            {live.gaps.length} mulige lydavbrudd. Siste ved {recordingTime(last.elapsed_start_s)} (ca. {Math.ceil(last.duration_s)} s).
            Lyd kan mangle. Tidsstempler og lydfil følger fanget lyd, ikke medgått møtetid.
          </p>
        )}
      </div>
    </div>
  );
}

function LiveTranscript({ live, names, speakers, setName, onCopy, onReset }: {
  live: Live; names: SpeakerNames; speakers: number[]; setName: (n: number, name: string) => void;
  onCopy: (button: HTMLButtonElement) => void; onReset: () => void;
}) {
  return (
    <div id="panel-sanntid">
      <h2 className="seksjon-tittel">Transkripsjon</h2>
      {!live.started && <div className="tomtilstand">Start opptaket for å transkribere møtet.</div>}
      {live.started && (
        <div className="modul-kort">
          <SpeakerRow source="sanntid" speakers={speakers} names={names} onChange={setName} />
          <div className="sanntid-dialog" aria-live="off"><Dialog lines={live.lines} names={names} source="sanntid" timeFirst /></div>
        </div>
      )}
      {live.started && !live.active && live.lines.length > 0 && (
        <div className="knapper-rad">
          <button className="knapp knapp-primær" data-usage-action="copy_transcript" onClick={event => onCopy(event.currentTarget)}>Kopier transkripsjon</button>
          <button className="knapp knapp-sekundær" data-usage-action="new_meeting" onClick={onReset}>Nullstill</button>
        </div>
      )}
      {live.started && (
        <p className="fotnote">Lyd og transkripsjon lagres midlertidig i denne nettleseren til du sletter opptaket eller oppbevaringstiden utløper.</p>
      )}
    </div>
  );
}

function BatchTranscript({ lines, result, names, speakers, setName, showSegments, setShowSegments, onCopy, onNew }: {
  lines: DialogLine[]; result: ReturnType<typeof useBatchTranscription>["result"]; names: SpeakerNames;
  speakers: number[]; setName: (n: number, name: string) => void; showSegments: boolean;
  setShowSegments: (show: boolean) => void; onCopy: (button: HTMLButtonElement) => void; onNew: () => void;
}) {
  const segments = result?.segmenter ?? [];
  const lastEnd = segments.reduce((max, segment) => Math.max(max, Number(segment.slutt) || 0), 0);
  const meta = result ? [
    `${countWords(result.tekst || "")} ord`, `${segments.length} segmenter`,
    ...(speakers.length ? [`${speakers.length} talere`] : []), ...(lastEnd ? [`ca. ${formatTime(lastEnd)}`] : []),
  ] : [];
  return (
    <div id="panel-batch" className={"seksjon aktiv" + (result ? "" : " resultat-tom")}>
      <h2 className="seksjon-tittel">Transkripsjon</h2>
      {!result && <div className="tomtilstand">Last opp en lydfil eller start et opptak. Transkripsjonen vises her.</div>}
      <div className="info-boks info-boks--advarsel">Gjennomgå transkripsjonen og fjern opplysninger som ikke skal brukes eller lagres videre.</div>
      {result?.advarsler?.length ? <div className="feil-boks" style={{ display: "block" }}>{result.advarsler.join("\n")}</div> : null}
      <div className="resultat-meta" aria-live="polite">{meta.map(part => <span key={part}>{part}</span>)}</div>
      {speakers.length > 0 && <SpeakerRow source="batch" speakers={speakers} names={names} onChange={setName} />}
      <div className="dialog-container">
        {segments.length ? <Dialog lines={lines} names={names} source="batch" /> : result?.tekst}
      </div>
      <button className="detaljer-toggle" onClick={() => setShowSegments(!showSegments)}>
        {showSegments ? "Skjul tidsstempler" : "Vis tidsstempler"}
      </button>
      {showSegments && (
        <div>
          <table className="segment-liste">
            <thead><tr><th>Start</th><th>Slutt</th><th>Taler</th><th>Tekst</th></tr></thead>
            <tbody>
              {segments.map((segment, i) => (
                <tr key={i}>
                  <td>{formatTime(segment.start)}</td>
                  <td>{formatTime(segment.slutt)}</td>
                  <td className={segment.taler ? speakerClass(segment.taler) : undefined} style={segment.taler ? { fontWeight: 600 } : undefined}>
                    {segment.taler ? speakerName(segment.taler, names, "batch") : ""}
                  </td>
                  <td>{segment.tekst}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <div className="knapper-rad">
        <button className="knapp knapp-primær" data-usage-action="copy_transcript" onClick={event => onCopy(event.currentTarget)}>Kopier transkripsjon</button>
        <button className="knapp knapp-sekundær" data-usage-action="new_meeting" onClick={onNew}>Nytt opptak</button>
      </div>
      <p className="fotnote">Transkripsjonen lagres ikke og forsvinner når du lukker eller laster siden på nytt.</p>
    </div>
  );
}
