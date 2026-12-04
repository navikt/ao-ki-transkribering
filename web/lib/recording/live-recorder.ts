import type { CaptureGap, Segment } from "../types";
import type { Request } from "../session-access";
import { RecordingLifecycle, type LifecycleState } from "./lifecycle";
import { RecordingTransport, SAMPLE_RATE, type ChunkRow, type TransportMessage } from "./transport";

const PCM_SEND_SAMPLES = 2560;

export type LevelState = "av" | "venter" | "stille" | "svak" | "lyd" | "hoy";

export interface MicLevel {
  level: number;
  state: LevelState;
  text: string;
}

export const MIC_OFF: MicLevel = { level: 0, state: "av", text: "Av" };
export const MIC_WAITING: MicLevel = { level: 0, state: "venter", text: "Venter på lyd" };

const LEVEL_TEXT: Record<string, string> = {
  hoy: "For høyt nivå", stille: "Ingen lyd", svak: "Svakt signal", lyd: "Lyd inn",
};

/** Maps -60..0 dBFS to a bar and decays gently so speech remains readable. */
export class MicLevelMeter {
  private energy = 0;
  private count = 0;
  private peak = 0;
  private shown = 0;

  reset() {
    this.energy = this.count = this.peak = this.shown = 0;
  }

  update(samples: Float32Array): MicLevel | null {
    for (const sample of samples) {
      this.energy += sample * sample;
      this.peak = Math.max(this.peak, Math.abs(sample));
    }
    this.count += samples.length;
    if (this.count < 1600) return null;
    const rms = Math.sqrt(this.energy / this.count);
    const level = Math.max(0, Math.min(100, (20 * Math.log10(Math.max(rms, 0.000001)) + 60) / 60 * 100));
    this.shown = level === 0 ? 0 : Math.max(level, this.shown * 0.7);
    const state = this.peak >= 0.98 ? "hoy" : rms < 0.001 ? "stille" : rms < 0.01 ? "svak" : "lyd";
    this.energy = this.count = this.peak = 0;
    return { level: this.shown, state, text: LEVEL_TEXT[state] };
  }
}

export interface RecorderEvents {
  status: (text: string) => void;
  segments: (segments: Pick<Segment, "tekst" | "taler" | "start">[], gaps: CaptureGap[]) => void;
  seconds: (seconds: number) => void;
  level: (level: MicLevel) => void;
  coverage: (processed: number, captured: number) => void;
  health: (state: LifecycleState) => void;
  gaps: (gaps: CaptureGap[]) => void;
  diagnostics: (lines: string[] | null) => void;
  active: (active: boolean) => void;
  archive: (archive: RecordingTransport | null) => void;
  error: (message: string) => void;
  closed: () => void;
}

interface Deps {
  request: Request;
  events: RecorderEvents;
  getMeetingId: () => string;
  getModel: () => string | null;
  getSpeakers: () => number;
  onModelResolved: (model: string) => void;
}

/** Microphone capture, AudioWorklet streaming and the retryable upload transport. */
export class LiveRecorder {
  active = false;
  archive: RecordingTransport | null = null;
  stopReason = "";
  private stream: MediaStream | null = null;
  private audioCtx: AudioContext | null = null;
  private worklet: AudioWorkletNode | null = null;
  private pcm: number[] = [];
  private timer: ReturnType<typeof setInterval> | null = null;
  private startedAt = 0;
  private lifecycle: RecordingLifecycle | null = null;
  private meter = new MicLevelMeter();
  private diagnosticSampleRate: number | null = null;

  constructor(private deps: Deps) {}

  private get ev() { return this.deps.events; }

  private post(path: string, body: unknown) {
    this.deps.request(path, {
      method: "POST", headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body), keepalive: true,
    }).catch(() => {});
  }

  private updateDiagnostics() {
    const track = this.stream?.getAudioTracks?.()[0];
    if (!track) return;
    const settings = track.getSettings?.() || {};
    if (Number.isFinite(this.audioCtx?.sampleRate)) this.diagnosticSampleRate = this.audioCtx!.sampleRate;
    const flag = (value: unknown) => value === true ? "På" : value === false ? "Av"
      : typeof value === "string" && ["all", "remote-only"].includes(value) ? value : "Ikke rapportert";
    const number = (value: unknown) => Number.isFinite(value) ? String(value) : "Ikke rapportert";
    // Explicit allowlist: deviceId/groupId and browser fingerprints never leave the track.
    const echo = settings.echoCancellation as unknown;
    this.ev.diagnostics([
      `Mikrofon: ${track.label || "Navn ikke tilgjengelig"}`,
      `Lydspor: ${track.readyState === "ended" ? "Avsluttet" : "Aktivt"}`,
      `Midlertidig dempet: ${flag(track.muted)}`,
      `Aktivert: ${flag(track.enabled)}`,
      `Samplingsfrekvens, inngang (Hz): ${number(settings.sampleRate)}`,
      `Samplingsfrekvens, behandling (Hz): ${number(this.diagnosticSampleRate)}`,
      `Kanaler: ${number(settings.channelCount)}`,
      `Ekkokansellering: ${flag(echo)}`,
      `Støydemping: ${flag(settings.noiseSuppression)}`,
      `Automatisk nivåjustering: ${flag(settings.autoGainControl)}`,
    ]);
  }

  async start(restored: ChunkRow[] = []) {
    try {
      if (!restored.length) {
        this.stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      }
    } catch (err) {
      this.ev.error("Mikrofontilgang nektet: " + (err as Error).message);
      return;
    }

    this.active = true;
    this.diagnosticSampleRate = null;
    this.ev.diagnostics(null);
    this.updateDiagnostics();
    this.stopReason = "";
    this.meter.reset();
    this.ev.level(MIC_WAITING);
    this.pcm = [];
    this.startedAt = Date.now();
    this.ev.active(true);
    this.ev.seconds(0);
    this.ev.gaps([]);
    this.ev.status("Kobler til …");

    this.timer = setInterval(() => {
      this.updateDiagnostics();
      this.lifecycle?.check();
      this.ev.seconds(Math.floor((Date.now() - this.startedAt) / 1000));
    }, 1000);

    const transport = new RecordingTransport({
      restored, request: this.deps.request,
      model: this.deps.getModel(), speakers: this.deps.getSpeakers(),
    });
    if (transport.model) this.deps.onModelResolved(transport.model);
    this.archive = transport;
    this.ev.archive(transport);
    this.ev.gaps(transport.gaps || []);
    transport.onstate = message => this.ev.status(message);
    transport.oncoverage = (processed, captured) => this.ev.coverage(processed, captured);
    transport.onfatal = message => {
      if (this.active) this.stop(message);
      else this.ev.status(message);
    };
    transport.onexpired = () => {
      if (this.archive === transport) {
        this.archive = null;
        this.ev.archive(null);
      }
    };

    const connectedAt = Date.now();
    transport.onopen = async () => {
      if (this.archive !== transport || !this.active) return;
      this.ev.status("Tar opp …");
      try {
        await this.startWorklet(transport);
      } catch {
        if (this.archive === transport && this.active) this.stop("Lydopptaket kunne ikke startes. Lagret lyd beholdes.");
      }
    };

    transport.onmessage = (message: TransportMessage) => {
      if (this.archive !== transport) return;
      if (message.type === "session") return;
      if (message.type === "segment" && message.tekst) {
        const segments = message.segmenter?.length ? message.segmenter : [{ tekst: message.tekst, taler: "SPEAKER_00", start: 0 }];
        this.ev.segments(segments, transport.gaps || []);
        this.ev.status("Tar opp …");
      }
    };

    transport.onclose = event => {
      if (this.archive !== transport) return;
      const interrupted = this.active;
      if (interrupted) {
        const report = {
          recording_id: transport.recordingId, code: event.code,
          elapsed_s: (Date.now() - connectedAt) / 1000, buffered_bytes: 0,
          online: navigator.onLine !== false, visibility: document.visibilityState || "unknown",
          audio_state: this.audioCtx?.state || "unknown", was_clean: event.wasClean === true,
          last_message_age_s: null, last_heartbeat_age_s: null, heartbeat_count: 0,
        };
        this.post("/api/diagnostics/recording-close", report);
      }
      this.ev.closed();
      this.ev.status(interrupted ? "Prover igjen – lyden er lagret lokalt" : (this.stopReason || "All lyd er behandlet"));
    };

    if (restored.length) {
      this.active = false;
      this.meter.reset();
      this.ev.level(MIC_OFF);
      if (this.timer) clearInterval(this.timer);
      this.ev.active(false);
    }
  }

  private async startWorklet(transport: RecordingTransport) {
    // The browser converts the input track to this context's sample rate.
    const context = new AudioContext({ sampleRate: SAMPLE_RATE });
    this.audioCtx = context;
    const stream = this.stream!;
    let lastGapKey = "";
    const meetingId = this.deps.getMeetingId();
    this.lifecycle = new RecordingLifecycle({
      onstate: state => this.ev.health(state),
      ongaps: gaps => {
        const key = JSON.stringify(gaps.map(gap => ({ ...gap, duration_s: Math.floor(gap.duration_s) })));
        if (key === lastGapKey) return;
        lastGapKey = key;
        transport.setGaps(gaps);
        this.ev.gaps(gaps);
      },
      report: report => this.post("/api/diagnostics/recording-capture",
        { recording_id: transport.recordingId, meeting_id: meetingId, ...report }),
    });
    this.lifecycle.start(context, stream.getAudioTracks());
    // Resume before waiting for module loading, while the user gesture may still be available.
    this.lifecycle.resume();
    this.updateDiagnostics();

    await context.audioWorklet.addModule("/audio-processor.js");
    if (!this.active || this.audioCtx !== context || this.archive !== transport) return;

    const source = context.createMediaStreamSource(stream);
    const node = new AudioWorkletNode(context, "audio-processor");
    this.worklet = node;
    node.port.onmessage = evt => {
      if (!this.active) return;
      const samples = evt.data as Float32Array;
      this.lifecycle?.samples(samples.length);
      const level = this.meter.update(samples);
      if (level) this.ev.level(level);
      for (let i = 0; i < samples.length; i++) this.pcm.push(samples[i]);
      while (this.pcm.length >= PCM_SEND_SAMPLES) {
        const chunk = new Float32Array(this.pcm.splice(0, PCM_SEND_SAMPLES));
        this.archive?.sendPcm(chunk.buffer);
      }
    };
    source.connect(node);
    node.connect(context.destination);
  }

  resume() {
    if (this.active) this.lifecycle?.resume(true);
  }

  stop(reason = "") {
    if (reason) this.stopReason = reason;
    this.active = false;
    this.lifecycle?.stop();
    this.lifecycle = null;
    this.meter.reset();
    this.ev.level(MIC_OFF);
    if (this.timer) clearInterval(this.timer);

    if (this.pcm.length > 0 && this.archive) {
      this.archive.sendPcm(new Float32Array(this.pcm.splice(0)).buffer);
    }
    if (this.worklet) { this.worklet.disconnect(); this.worklet = null; }
    if (this.audioCtx) { this.audioCtx.close(); this.audioCtx = null; }
    if (this.stream) {
      this.stream.getTracks().forEach(t => t.stop());
      this.updateDiagnostics();
      this.stream = null;
    }
    // Flush the final buffer; the transport closes itself once every chunk is processed.
    this.archive?.stop();
    this.ev.active(false);
    this.ev.status(this.stopReason || "Avslutter …");
  }

  async dispose() {
    await this.archive?.dispose();
    this.archive = null;
    this.ev.archive(null);
  }
}
