"use client";

import { useMemo, useState } from "react";
import { summaryDiff } from "@/lib/diff";
import { baselineValues, draftValues, isValid, valuesAsText, MAX_SYSTEM_PROMPT, MAX_USER_PROMPT, type PromptDraft } from "@/lib/prompts";
import { downloadBlob } from "@/lib/util";
import type { LastRequest } from "@/hooks/useSummary";
import type { ModelSelectState } from "@/lib/models";
import type { PromptDefinition } from "@/lib/types";

export function ModelSelect({ label, state, value, onChange, disabled, id }: {
  label: string; state: ModelSelectState; value: string; onChange: (value: string) => void; disabled?: boolean; id: string;
}) {
  return (
    <label className="scenario-velger">
      <span>{label}</span>
      <select id={id} value={value || state.value} disabled={disabled || state.locked || !state.multiple}
        onChange={event => onChange(event.target.value)}>
        {state.options.map(option => (
          <option key={option.id} value={option.id} disabled={option.disabled}>{option.label}</option>
        ))}
      </select>
    </label>
  );
}

interface PromptProps {
  models: React.ReactNode;
  scenario: string;
  definition: PromptDefinition | null;
  draft: PromptDraft | null;
  status: string;
  retry: boolean;
  busy: boolean;
  custom: boolean;
  instructions: React.ReactNode;
  onField: (field: keyof PromptDraft, value: string) => void;
  onReset: () => void;
  onRetry: () => void;
  model: string;
}

export function PromptPanel(props: PromptProps) {
  const { definition, draft, status, retry, busy, custom, onField, model } = props;
  const [exported, setExported] = useState(false);
  const [diffOpen, setDiffOpen] = useState(false);
  const disabled = busy || !definition || !draft;

  const diff = useMemo(() => {
    if (!diffOpen || !definition || !draft) return null;
    const parts = summaryDiff(valuesAsText(baselineValues(definition)), valuesAsText(draftValues(draft, definition)));
    return parts;
  }, [diffOpen, definition, draft]);

  const exportVariant = () => {
    if (!definition || !draft) return;
    if (!isValid(draft, definition)) return;
    const variant = {
      based_on: definition.prompt, model: model || null,
      ...draftValues(draft, definition), context_tokens: definition.context_tokens,
    };
    downloadBlob(new Blob([JSON.stringify(variant, null, 2)], { type: "application/json" }), definition.prompt.id + "-variant.json");
    setExported(true);
    setTimeout(() => setExported(false), 1800);
  };

  const field = (name: keyof PromptDraft, label: string, extra: React.InputHTMLAttributes<HTMLInputElement>) => (
    <label>{label}
      <input type="number" value={draft?.[name] ?? ""} onChange={event => onField(name, event.target.value)} {...extra} />
    </label>
  );

  return (
    <div>
      <div className="workspace-fields">{props.models}</div>
      <p id="workspace-prompt-status" role="status">{custom ? "Ulagret variant · gjelder også i enkel visning" : status}</p>
      {retry && <button type="button" className="knapp knapp-sekundær" onClick={props.onRetry}>Hent tekstmal på nytt</button>}
      <fieldset id="workspace-prompt-fields" disabled={disabled}>
        <legend>{definition ? definition.prompt.title + (custom ? " · Ulagret variant" : "") : "Tekstmal"}</legend>
        <label htmlFor="workspace-system">Systemprompt</label>
        <textarea id="workspace-system" rows={7} maxLength={MAX_SYSTEM_PROMPT} spellCheck={false}
          value={draft?.system_prompt ?? ""} onChange={event => onField("system_prompt", event.target.value)} />
        <label htmlFor="workspace-user">Brukerprompt</label>
        <textarea id="workspace-user" rows={9} maxLength={MAX_USER_PROMPT} spellCheck={false}
          value={draft?.user_prompt ?? ""} onChange={event => onField("user_prompt", event.target.value)} />
        <div className="workspace-fields">
          {field("temperature", "Temperature", { min: 0, max: 2, step: 0.05 })}
          {field("top_p", "Top-p", { min: 0.01, max: 1, step: 0.01 })}
          {definition?.repeat_penalty != null && field("repeat_penalty", "Repetisjonsstraff", { min: 1, max: 2, step: 0.05 })}
          {field("max_tokens", "Maks svartokens", { min: 128, max: 8192, step: 1 })}
          <label>Kontekstgrense<output>{definition?.context_tokens.toLocaleString("nb-NO") ?? ""}</output></label>
        </div>
        <div className="knapper-rad">
          <button type="button" className="knapp knapp-sekundær" onClick={props.onReset}>Tilbakestill</button>
          <button type="button" className="knapp knapp-sekundær" onClick={exportVariant}>
            {exported ? "Eksportert" : "Eksporter variant"}
          </button>
        </div>
        <details className="summary-comparison" onToggle={event => setDiffOpen(event.currentTarget.open)}>
          <summary>Endringer fra tekstmal</summary>
          <div className="summary-diff-body">
            {diffOpen && (diff === null ? "Ingen endringer." : diff.map((part, i) =>
              part.added ? <ins key={i}>{part.value}</ins> : part.removed ? <del key={i}>{part.value}</del> : part.value))}
          </div>
        </details>
      </fieldset>
      {props.instructions}
    </div>
  );
}

export function DiagnosticsPanel({ audio, request }: { audio: string[] | null; request: LastRequest | null }) {
  const prompt = request?.overrides ?? request?.definition ?? null;
  const info = request ? JSON.stringify({
    model: request.model || "Standardmodell", template: request.scenario,
    custom: Boolean(request.overrides), source_characters: request.transcript.length,
    parameters: prompt ? {
      temperature: prompt.temperature, top_p: prompt.top_p, max_tokens: prompt.max_tokens,
      ...(prompt.repeat_penalty != null ? { repeat_penalty: prompt.repeat_penalty } : {}),
    } : null,
  }, null, 2) : "Ingen generering startet.";
  return (
    <div>
      <div>
        {audio && (
          <details className="utviklermodus">
            <summary>Utviklermodus</summary>
            <h3>Lyddiagnostikk</h3>
            <pre>{audio.join("\n")}</pre>
          </details>
        )}
      </div>
      <h2 className="seksjon-tittel">Siste generering</h2>
      <pre>{info}</pre>
      <details>
        <summary>Transkripsjon sendt til modellen</summary>
        <textarea rows={10} readOnly aria-label="Transkripsjon sendt til modellen" value={request?.transcript ?? ""} />
      </details>
      <details>
        <summary>Prompt for siste generering</summary>
        <label htmlFor="workspace-request-system">Systemprompt</label>
        <textarea id="workspace-request-system" rows={6} readOnly
          value={request ? prompt?.system_prompt || "Serverdefinert mal · promptdetaljer er ikke tilgjengelige" : ""} />
        <label htmlFor="workspace-request-user">Brukerprompt med transkripsjon</label>
        <textarea id="workspace-request-user" rows={10} readOnly
          value={request ? prompt?.user_prompt?.replace("{transkripsjon}", () => request.transcript) || "" : ""} />
      </details>
    </div>
  );
}
