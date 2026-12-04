import type { ModelChoices, ServiceState } from "./types";

export interface ModelOption {
  id: string;
  label: string;
  disabled?: boolean;
}

export interface ModelSelectState {
  options: ModelOption[];
  value: string;
  multiple: boolean;
  locked: boolean;
}

const MODEL_LABELS: Record<string, string> = {
  "nordlyd-qwen06b-preview": "Nordlyd Qwen 0.6B (preview)",
  "nb-whisper-large": "NB-Whisper Large",
  "nb-whisper-small": "NB-Whisper Small",
  "borealis-12b": "Borealis 12B",
  "borealis-4b": "Borealis 4B",
};

export function fromConfig(choices: ModelChoices | undefined): ModelSelectState | null {
  if (!choices?.models?.length) return null;
  return {
    options: choices.models.map(model => ({ id: model.id, label: model.label })),
    value: choices.default ?? choices.models[0].id,
    multiple: choices.models.length > 1,
    locked: choices.locked,
  };
}

/** Availability advertised by the gateway is not an inference health probe. */
export function fromStatus(
  state: ServiceState | undefined, selected: string, locked: boolean,
): { select: ModelSelectState; state: ServiceState } | null {
  const choices = state?.selectable_models;
  if (!state || !choices?.length) return null;
  const options = choices.map(model => ({
    id: model,
    label: MODEL_LABELS[model] || model,
    disabled: state.backend !== "local" && Array.isArray(state.available_models)
      && !state.available_models.includes(model),
  }));
  const value = choices.includes(selected) ? selected : state.model ?? choices[0];
  const adjusted = { ...state };
  if (value !== state.model && ["ok", "missing_model"].includes(state.status ?? "")) {
    adjusted.status = state.available_models?.includes(value) ? "ok" : "missing_model";
    adjusted.message = adjusted.status === "ok" ? "" : "Valgt modell er ikke tilgjengelig";
  }
  adjusted.model = value;
  return {
    select: { options, value, multiple: choices.length > 1, locked: locked || choices.length < 2 },
    state: adjusted,
  };
}

export function statusClass(status?: string): "ok" | "venter" | "feil" | "ukjent" {
  if (status === "ok") return "ok";
  if (status === "starting" || status === "degraded") return "venter";
  if (status === "missing_model" || status === "unauthorized" || status === "unavailable") return "feil";
  return "ukjent";
}

export function statusText(status?: string): string {
  return ({
    ok: "klar", starting: "starter", degraded: "begrenset", missing_model: "modell mangler",
    unauthorized: "auth-feil", unavailable: "nede", unknown: "ukjent",
  } as Record<string, string>)[status ?? ""] || "ukjent";
}
