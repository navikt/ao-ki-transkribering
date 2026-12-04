export interface Segment {
  start: number;
  slutt: number;
  tekst: string;
  taler?: string | null;
}

export interface TranscriptionResult {
  tekst: string;
  segmenter?: Segment[];
  advarsler?: string[];
}

export interface JobStatus {
  status: "ferdig" | "feil" | string;
  fase?: string;
  fremdrift?: number | null;
  estimert_total_s?: number | null;
  feilmelding?: string;
}

export interface ModelChoices {
  models: { id: string; label: string }[];
  default: string | null;
  locked: boolean;
}

export interface AppConfig {
  transcription?: ModelChoices;
  summary?: ModelChoices;
}

export interface ServiceState {
  status?: string;
  message?: string;
  model?: string;
  backend?: string;
  selectable_models?: string[];
  available_models?: string[];
}

export interface SystemStatus {
  api?: ServiceState;
  transcription?: ServiceState;
  llm?: ServiceState;
  diarization?: ServiceState;
}

export interface PromptRef {
  id: string;
  title: string;
}

export interface PromptDefinition {
  prompt: PromptRef;
  system_prompt: string;
  user_prompt: string;
  temperature: number;
  top_p: number;
  max_tokens: number;
  repeat_penalty?: number | null;
  context_tokens: number;
}

export interface PromptValues {
  system_prompt: string;
  user_prompt: string;
  temperature: number;
  top_p: number;
  max_tokens: number;
  repeat_penalty?: number;
}

export interface ScenarioInfo {
  id: string;
  tittel?: string;
  beskrivelse?: string;
  standard?: boolean;
}

export interface LlmResult {
  status: "ferdig";
  tekst: string;
  modell?: string;
  advarsler?: string[];
  prompt?: PromptRef;
}

export interface SummaryChoice {
  scenario: string;
  instruksjoner?: string;
  overrides?: PromptValues;
}

export interface CaptureGap {
  sample_offset: number;
  elapsed_start_s: number;
  duration_s: number;
  reason: string;
}

export interface FeedbackConfig {
  enabled: boolean;
  attachments: boolean;
  audio: boolean;
  max_audio_bytes?: number;
}

export interface AudioSource {
  label: string;
  read: () => Promise<Blob>;
}

export type TranscriptSource = "batch" | "sanntid";
