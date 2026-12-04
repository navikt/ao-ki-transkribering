import type { Segment, TranscriptSource } from "./types";

export const SPEAKER_COLORS = ["#3b82f6", "#22c55e", "#f97316", "#a855f7"];
export const DEFAULT_SPEAKER_NAMES = ["Taler 1", "Taler 2", "Taler 3", "Taler 4"];
export const ROLE_CHIPS = ["Veileder", "Bruker", "Tolk"];

export interface DialogLine {
  speaker: string;
  text: string;
  start: number;
  end?: number;
}

export type SpeakerNames = Record<TranscriptSource, Record<number, string>>;

export function speakerIndex(id: string | null | undefined): number | null {
  const match = id?.match(/SPEAKER_(\d+)/);
  return match ? parseInt(match[1], 10) : null;
}

export function speakerName(id: string, names: SpeakerNames, active: TranscriptSource): string {
  if (id === "SPEAKER_UNKNOWN") return "Ukjent taler";
  const n = speakerIndex(id);
  if (n === null) return id;
  const other: TranscriptSource = active === "batch" ? "sanntid" : "batch";
  const custom = names[active][n] ?? names[other][n];
  return custom || DEFAULT_SPEAKER_NAMES[n] || `Taler ${n + 1}`;
}

export function speakerClass(id: string | null | undefined): string {
  const n = speakerIndex(id);
  return n !== null && n < 4 ? `taler-${n}` : "taler-ukjent";
}

export function formatTime(seconds: number): string {
  const m = Math.floor(seconds / 60);
  const s = Math.floor(seconds % 60);
  return `${m}:${String(s).padStart(2, "0")}`;
}

export function formatDuration(seconds: number): string {
  const s = Math.round(seconds);
  return s < 60 ? `${s}s` : `${Math.floor(s / 60)}m ${s % 60}s`;
}

export function isSentenceEnd(text: string): boolean {
  const end = text.trim().replace(/["'\u00bb\u201d\u2019)\]]+$/u, "");
  // Common abbreviations and trailing ellipses do not finish a sentence.
  if (/(?:\.{2,}|\u2026)$|\b(?:bl\.a|f\.eks|dvs|jf|ca|kl|dr|prof|nr|pkt|mfl)\.$/iu.test(end)) return false;
  return /[.!?]$/.test(end);
}

/** Keeps the first fragment's timestamp when a sentence spans model segments. */
export function buildDialog(segments: Segment[]): DialogLine[] {
  const lines: DialogLine[] = [];
  for (const seg of segments) {
    const text = (seg.tekst || "").trim();
    if (!text) continue;
    const speaker = seg.taler || "SPEAKER_00";
    const last = lines.at(-1);
    if (last && last.speaker === speaker && !isSentenceEnd(last.text)) {
      last.text += " " + text;
      last.end = seg.slutt;
    } else {
      lines.push({ speaker, text, start: seg.start, end: seg.slutt });
    }
  }
  return lines;
}

export interface Gap { sample_offset: number }

/** Audio chunk boundaries must not split an unfinished sentence; gaps always start a new line. */
export function appendLiveSegments(
  lines: DialogLine[],
  segments: Pick<Segment, "tekst" | "taler" | "start">[],
  gaps: Gap[],
  sampleRate = 16000,
): DialogLine[] {
  const next = lines.map(line => ({ ...line }));
  for (const seg of segments) {
    const text = (seg.tekst || "").trim();
    if (!text) continue;
    const speaker = seg.taler || "SPEAKER_00";
    const last = next.at(-1);
    const overGap = last !== undefined && gaps.some(gap =>
      gap.sample_offset / sampleRate > last.start && gap.sample_offset / sampleRate <= seg.start);
    if (last && !overGap && last.speaker === speaker && !isSentenceEnd(last.text)) {
      last.text += " " + text;
    } else {
      next.push({ speaker, text, start: seg.start });
    }
  }
  return next;
}

export function dialogToText(lines: DialogLine[], names: SpeakerNames, source: TranscriptSource, withTime = false): string {
  return lines
    .filter(line => line.text.trim())
    .map(line => {
      const name = speakerName(line.speaker, names, source);
      return withTime ? `[${formatTime(line.start)}] ${name}: ${line.text}` : `${name}: ${line.text}`;
    })
    .join("\n");
}

export function countWords(text: string): number {
  return text.trim().split(/\s+/).filter(Boolean).length;
}

export function uniqueSpeakers(speakerIds: (string | null | undefined)[]): number[] {
  const indices = new Set<number>();
  for (const id of speakerIds) {
    const n = speakerIndex(id);
    if (n !== null) indices.add(n);
  }
  return [...indices].sort((a, b) => a - b);
}
