import type { PromptDefinition, PromptValues } from "./types";

export const MAX_SYSTEM_PROMPT = 12000;
export const MAX_USER_PROMPT = 18000;

/** Draft values are edited as strings so partial input does not get coerced. */
export interface PromptDraft {
  system_prompt: string;
  user_prompt: string;
  temperature: string;
  top_p: string;
  max_tokens: string;
  repeat_penalty: string;
}

export function isVersioned(scenario: string): boolean {
  return /^(basis|utfyllende|generell)_\d+_\d+$/.test(scenario);
}

export function baselineDraft(definition: PromptDefinition): PromptDraft {
  return {
    system_prompt: definition.system_prompt,
    user_prompt: definition.user_prompt,
    temperature: String(definition.temperature),
    top_p: String(definition.top_p),
    max_tokens: String(definition.max_tokens),
    repeat_penalty: definition.repeat_penalty != null ? String(definition.repeat_penalty) : "",
  };
}

export function draftValues(draft: PromptDraft, definition: PromptDefinition): PromptValues {
  return {
    system_prompt: draft.system_prompt,
    user_prompt: draft.user_prompt,
    temperature: Number(draft.temperature),
    top_p: Number(draft.top_p),
    max_tokens: Number(draft.max_tokens),
    ...(definition.repeat_penalty != null ? { repeat_penalty: Number(draft.repeat_penalty) } : {}),
  };
}

export function baselineValues(definition: PromptDefinition): PromptValues {
  const { system_prompt, user_prompt, temperature, top_p, max_tokens, repeat_penalty } = definition;
  return { system_prompt, user_prompt, temperature, top_p, max_tokens, ...(repeat_penalty != null ? { repeat_penalty } : {}) };
}

/** Returns the values when they differ from the template, otherwise null. */
export function overrides(draft: PromptDraft, definition: PromptDefinition): PromptValues | null {
  const values = draftValues(draft, definition);
  const baseline = baselineValues(definition);
  const keys = Object.keys(values) as (keyof PromptValues)[];
  return keys.some(key => values[key] !== baseline[key]) ? values : null;
}

export function isValid(draft: PromptDraft, definition: PromptDefinition): boolean {
  const v = draftValues(draft, definition);
  const fields: (keyof PromptDraft)[] = ["temperature", "top_p", "max_tokens"];
  if (definition.repeat_penalty != null) fields.push("repeat_penalty");
  return Boolean(v.system_prompt.trim()) && v.system_prompt.length <= MAX_SYSTEM_PROMPT
    && v.user_prompt.length <= MAX_USER_PROMPT
    && v.user_prompt.split("{transkripsjon}").length === 2
    && fields.every(field => draft[field].trim() !== "")
    && Number.isFinite(v.temperature) && v.temperature >= 0 && v.temperature <= 2
    && Number.isFinite(v.top_p) && v.top_p > 0 && v.top_p <= 1
    && Number.isInteger(v.max_tokens) && v.max_tokens >= 128 && v.max_tokens <= 8192
    && (v.repeat_penalty == null || (Number.isFinite(v.repeat_penalty) && v.repeat_penalty >= 1 && v.repeat_penalty <= 2));
}

export function valuesAsText(values: PromptValues): string {
  return Object.entries(values).map(([key, value]) => `${key}\n${value}`).join("\n\n");
}
