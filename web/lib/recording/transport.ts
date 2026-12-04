/* Sample-addressed audio archive and retryable uploads. No transcript in logs. */
import type { CaptureGap, Segment } from "../types";
import { defaultRequest, type Request } from "../session-access";

export const SAMPLE_RATE = 16000;
export const MAX_RECORDING_SAMPLES = 3 * 60 * 60 * SAMPLE_RATE;
const CHUNK_SAMPLES = 240000;
const CHUNK_STEP = 224000;

export interface ChunkResult {
  type: "segment";
  state: string;
  sequence: number;
  start_sample: number;
  end_sample: number;
  tekst: string;
  segmenter?: Segment[];
}

export interface ChunkRow {
  key: string;
  session: string;
  kind?: string;
  sequence?: number;
  start?: number;
  end?: number;
  state?: string;
  model?: string | null;
  expires: number;
  pcm?: Float32Array;
  gaps?: CaptureGap[];
  result?: ChunkResult;
}

export class RecordingArchive {
  db: IDBDatabase | null = null;

  async open() {
    this.db = await new Promise<IDBDatabase>((resolve, reject) => {
      const request = indexedDB.open("transkriberit-audio", 1);
      request.onupgradeneeded = () => request.result.createObjectStore("chunks", { keyPath: "key" });
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    });
    await this.cleanup();
  }

  private transaction<T>(mode: IDBTransactionMode, action: (store: IDBObjectStore) => IDBRequest<T> | void): Promise<T | undefined> {
    return new Promise((resolve, reject) => {
      const tx = this.db!.transaction("chunks", mode);
      const request = action(tx.objectStore("chunks"));
      tx.oncomplete = () => resolve(request?.result);
      tx.onerror = tx.onabort = () => reject(tx.error || new Error("Storage failed"));
    });
  }

  put(row: ChunkRow) { return this.transaction("readwrite", store => store.put(row)); }
  get(key: string) { return this.transaction("readonly", store => store.get(key)) as Promise<ChunkRow | undefined>; }
  all() { return this.transaction("readonly", store => store.getAll()) as Promise<ChunkRow[] | undefined>; }

  async cleanup(session: string | null = null) {
    await this.transaction("readwrite", store => {
      const request = store.openCursor();
      request.onsuccess = () => {
        const cursor = request.result;
        if (!cursor) return;
        if (cursor.value.expires <= Date.now() || cursor.value.session === session) cursor.delete();
        cursor.continue();
      };
    });
  }
}

export type TransportMessage =
  | { type: "session"; recording_id: string }
  | ChunkResult;

interface TransportOptions {
  archive?: RecordingArchive;
  request?: Request;
  retryMs?: number;
  restored?: ChunkRow[];
  model?: string | null;
  speakers?: number;
}

/** Retryable HTTP chunks retain the audio independently of the connection. */
export class RecordingTransport {
  speakers: number;
  archive: RecordingArchive;
  request: Request;
  retryMs: number;
  recordingId: string;
  model: string | null;
  readyState = 1;
  gaps: CaptureGap[];
  rows: ChunkRow[];
  buffer = new Float32Array(0);
  start = 0;
  captured: number;
  next = 0;
  stopped: boolean;
  disposed = false;
  authenticationRequired = false;
  expires: number;

  onopen?: () => void | Promise<void>;
  onmessage?: (message: TransportMessage) => void;
  onstate?: (message: string) => void;
  oncoverage?: (processed: number, captured: number) => void;
  onfatal?: (message: string) => void;
  onexpired?: () => void;
  onclose?: (event: { code: number; wasClean: boolean }) => void;

  private writing: Promise<unknown> = Promise.resolve();
  private fallback = new Map<string, Float32Array>();
  private busy = false;
  private retryTimer: ReturnType<typeof setTimeout> | null = null;
  private expiryTimer: ReturnType<typeof setTimeout> | undefined;
  private controller: AbortController | null = null;
  initialized: Promise<unknown>;

  constructor({ archive = new RecordingArchive(), request = defaultRequest, retryMs = 3000, restored = [], model = null, speakers = 2 }: TransportOptions = {}) {
    this.speakers = speakers;
    this.archive = archive;
    this.request = request;
    this.retryMs = retryMs;
    this.recordingId = restored[0]?.session || crypto.randomUUID();
    this.model = restored.find(row => row.model)?.model || (restored.length ? null : model);
    this.gaps = restored.find(row => row.kind === "capture-health")?.gaps || [];
    this.rows = restored.filter(row => Number.isInteger(row.sequence))
      .map(({ pcm: _pcm, ...row }) => row as ChunkRow).sort((a, b) => a.sequence! - b.sequence!);
    this.captured = this.rows.at(-1)?.end || 0;
    this.stopped = restored.length > 0;
    this.expires = restored[0]?.expires || Date.now() + 8 * 3600 * 1000;
    // Handlers are assigned synchronously after construction, before open() settles.
    this.initialized = archive.open().then(() => {
      this.expiryTimer = setTimeout(() => this.expire(), Math.max(0, this.expires - Date.now()));
      this.onmessage?.({ type: "session", recording_id: this.recordingId });
      if (this.stopped) {
        while (this.rows[this.next]?.result) {
          this.onmessage?.(this.rows[this.next++].result!);
        }
        this.oncoverage?.(this.rows[this.next - 1]?.end || 0, this.captured);
        return this.pump();
      }
      return this.onopen?.();
    }).catch(() => this.onfatal?.("Lokal lydlagring er utilgjengelig. Opptaket er stoppet."));
  }

  sendPcm(buffer: ArrayBuffer) {
    if (this.disposed || this.stopped) return;
    const samples = new Float32Array(buffer).subarray(0, Math.max(0, MAX_RECORDING_SAMPLES - this.captured));
    this.captured += samples.length;
    this.oncoverage?.(this.rows[this.next - 1]?.end || 0, this.captured);
    const joined = new Float32Array(this.buffer.length + samples.length);
    joined.set(this.buffer);
    joined.set(samples, this.buffer.length);
    this.buffer = joined;
    while (this.buffer.length >= CHUNK_SAMPLES) {
      this.enqueue(this.buffer.slice(0, CHUNK_SAMPLES));
      this.buffer = this.buffer.slice(CHUNK_STEP);
      this.start += CHUNK_STEP;
    }
    if (this.captured >= MAX_RECORDING_SAMPLES) {
      this.stop();
      this.onfatal?.("Opptaket har nådd grensen på tre timer. Last ned opptaket.");
    }
  }

  setGaps(gaps: CaptureGap[]) {
    if (this.disposed) return;
    this.gaps = gaps.map(gap => ({ ...gap }));
    const row: ChunkRow = {
      key: `${this.recordingId}:health`, session: this.recordingId,
      kind: "capture-health", model: this.model, gaps: this.gaps, expires: this.expires,
    };
    this.writing = this.writing.then(() => this.archive.put(row)).catch(() => {
      this.onstate?.("Avbruddsloggen kunne ikke lagres lokalt. Last ned avbruddsloggen.");
    });
  }

  private enqueue(pcm: Float32Array) {
    const sequence = this.rows.length;
    const row: ChunkRow = {
      key: `${this.recordingId}:${sequence}`, session: this.recordingId,
      sequence, start: this.start, end: this.start + pcm.length,
      state: "captured", model: this.model, expires: this.expires,
    };
    this.rows.push(row);
    this.writing = this.writing.then(async () => {
      try {
        await this.archive.put({ ...row, pcm });
      } catch {
        this.fallback.set(row.key, pcm);
        this.onfatal?.("Lydlageret er fullt eller utilgjengelig. Last ned opptaket.");
      }
    });
    this.writing.then(() => this.pump());
  }

  private async pcmFor(row: ChunkRow): Promise<Float32Array> {
    return this.fallback.get(row.key) || (await this.archive.get(row.key))!.pcm!;
  }

  async pump(): Promise<void> {
    if (this.busy || this.disposed || this.retryTimer || this.authenticationRequired) return;
    this.busy = true;
    try {
      while (this.next < this.rows.length && !this.disposed) {
        await this.writing;
        const row = this.rows[this.next];
        const pcm = await this.pcmFor(row);
        this.controller = new AbortController();
        const timeout = setTimeout(() => this.controller?.abort(), 90000);
        row.state = "sending";
        let response: Response;
        try {
          const modelQuery = this.model ? `&modell=${encodeURIComponent(this.model)}` : "";
          const speakerQuery = `&talere=${this.speakers}`;
          response = await this.request(
            `/api/recordings/${this.recordingId}/chunks/${row.sequence}?start_sample=${row.start}${modelQuery}${speakerQuery}`,
            {
              method: "POST", headers: { "Content-Type": "application/octet-stream" },
              body: pcm.buffer as ArrayBuffer, signal: this.controller.signal,
            },
          );
        } finally {
          clearTimeout(timeout);
        }
        if (response.status === 401) {
          row.state = "captured";
          this.authenticationRequired = true;
          this.onstate?.("Innlogging kreves. Opptaket fortsetter lokalt; transkripsjonen venter.");
          return;
        }
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const result = await response.json() as ChunkResult;
        if (result.state !== "processed" || result.sequence !== row.sequence ||
            result.start_sample !== row.start || result.end_sample !== row.end) throw new Error("Timeline mismatch");
        if (this.disposed) return;
        row.state = "processed";
        row.result = result;
        try { await this.archive.put({ ...row, pcm }); } catch { this.fallback.set(row.key, pcm); }
        this.next++;
        this.oncoverage?.(row.end!, this.captured);
        this.onmessage?.(result);
        this.onstate?.(this.next === this.rows.length ? "Tar opp …" : "Behandler ventende lyd …");
      }
      if (this.stopped && this.next === this.rows.length && !this.disposed) {
        this.readyState = 3;
        this.onclose?.({ code: 1000, wasClean: true });
      }
    } catch {
      if (!this.disposed) {
        if (this.rows[this.next]) this.rows[this.next].state = "failed";
        this.onstate?.("Prover igjen – lyden er lagret lokalt");
        this.retryTimer = setTimeout(() => { this.retryTimer = null; this.pump(); }, this.retryMs);
      }
    } finally {
      this.busy = false;
    }
  }

  resumeAfterLogin() {
    if (this.disposed || !this.authenticationRequired) return;
    this.authenticationRequired = false;
    this.pump();
  }

  stop() {
    if (this.stopped) return;
    this.stopped = true;
    const previousEnd = this.rows.at(-1)?.end || 0;
    if (this.start + this.buffer.length > previousEnd) this.enqueue(this.buffer);
    this.buffer = new Float32Array(0);
    this.writing.then(() => this.pump());
  }

  async wav(): Promise<Blob> {
    await this.writing;
    const parts: ArrayBuffer[] = [];
    let end = 0;
    for (const row of this.rows) {
      const pcm = await this.pcmFor(row);
      const skip = Math.max(0, end - row.start!);
      const bytes = new ArrayBuffer((pcm.length - skip) * 2);
      const view = new DataView(bytes);
      for (let i = skip; i < pcm.length; i++) {
        view.setInt16((i - skip) * 2, Math.round(Math.max(-1, Math.min(1, pcm[i])) * 32767), true);
      }
      parts.push(bytes);
      end = row.end!;
    }
    const header = new ArrayBuffer(44);
    const v = new DataView(header);
    const text = (offset: number, value: string) => [...value].forEach((c, i) => v.setUint8(offset + i, c.charCodeAt(0)));
    text(0, "RIFF"); v.setUint32(4, 36 + end * 2, true); text(8, "WAVEfmt ");
    v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true);
    v.setUint32(24, SAMPLE_RATE, true); v.setUint32(28, SAMPLE_RATE * 2, true); v.setUint16(32, 2, true);
    v.setUint16(34, 16, true); text(36, "data"); v.setUint32(40, end * 2, true);
    return new Blob([header, ...parts], { type: "audio/wav" });
  }

  async expire() {
    this.onfatal?.("Lokal oppbevaringstid er utlopt. Opptaket slettes.");
    await this.dispose();
    this.onexpired?.();
  }

  async dispose() {
    this.disposed = true;
    if (this.retryTimer) clearTimeout(this.retryTimer);
    clearTimeout(this.expiryTimer);
    this.controller?.abort();
    await this.writing;
    await this.archive.cleanup(this.recordingId);
    this.archive.db?.close();
    this.fallback.clear();
    this.buffer = new Float32Array(0);
    this.rows = [];
  }
}
