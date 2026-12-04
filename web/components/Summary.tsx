"use client";

import { useMemo, useState } from "react";
import { summaryDiff } from "@/lib/diff";
import { summaryToHtml } from "@/lib/editor-text";
import { useApp } from "./AppProvider";
import type { LiveSummaryState, SummaryState } from "@/hooks/useSummary";

export function DiffDetails({ previous, current, summary, id, legend = true }: {
  previous: string | null; current: string; summary: string; id?: string; legend?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const parts = useMemo(() => open && previous !== null ? summaryDiff(previous, current) : null, [open, previous, current]);
  if (previous === null) return null;
  return (
    <details id={id} className="summary-comparison" onToggle={event => setOpen(event.currentTarget.open)}>
      <summary>{summary}</summary>
      {legend && <div className="summary-diff-legend"><ins>Lagt til</ins> <del>Fjernet</del></div>}
      <div className="summary-diff-body">
        {open && (parts === null ? "Ingen endringer." : parts.map((part, i) =>
          part.added ? <ins key={i}>{part.value}</ins> : part.removed ? <del key={i}>{part.value}</del> : part.value))}
      </div>
    </details>
  );
}

export function LiveSummary({ live, llmAvailable, llmMessage, onToggle, onAuto, onUpdate }: {
  live: LiveSummaryState; llmAvailable: boolean; llmMessage?: string;
  onToggle: () => void; onAuto: (auto: boolean) => void; onUpdate: () => void;
}) {
  const { copy } = useApp();
  if (!live.visible) return null;
  const disabledTitle = llmAvailable ? undefined : llmMessage || "AI-modellen er ikke tilgjengelig nå";
  return (
    <div className="live-referat-wrap">
      <div className="live-referat-header" onClick={onToggle}>
        {live.updating && <span className="live-referat-puls" style={{ display: "block" }} />}
        <span>{live.title}</span>
        <span className="live-referat-status">{llmAvailable ? live.status : "AI utilgjengelig"}</span>
        <span style={{ marginLeft: "auto" }}>{live.open ? "▲" : "▼"}</span>
      </div>
      {live.open && (
        <div>
          <div className="live-referat-body" aria-busy={live.updating}>
            {live.text ? live.text : <span className="live-referat-tom">Utkast vises her etter ca. 2–3 minutters tale …</span>}
          </div>
          {live.warnings.length > 0 && <p className="summary-warning" role="status">{live.warnings.join("\n")}</p>}
          <div className="live-referat-footer">
            <button className={"knapp knapp-sekundær knapp-xs" + (llmAvailable ? "" : " knapp-utilgjengelig")}
              disabled={!llmAvailable} title={disabledTitle} onClick={onUpdate}>Oppdater nå</button>
            <button className="knapp knapp-sekundær knapp-xs" onClick={() => onAuto(!live.auto)}>
              {live.auto ? "⏸ Pause auto" : "▶ Start auto"}
            </button>
            <button className="knapp knapp-sekundær knapp-xs" onClick={event => copy(live.text, { button: event.currentTarget })}>Kopier</button>
            <span className="fotnote" style={{ marginLeft: "auto" }}>{live.info}</span>
          </div>
          <DiffDetails previous={live.previous} current={live.text} summary="Endringer fra forrige utkast" />
        </div>
      )}
    </div>
  );
}

export function SummaryPanel({ summary }: { summary: SummaryState }) {
  const { copy } = useApp();
  if (!summary.visible) return null;
  const hasText = Boolean(summary.text);
  return (
    <div className="referat-panel" aria-busy={summary.generating}>
      <div className="referat-panel-header"><span>{summary.title}</span></div>
      <div>
        {summary.error && hasText && <p className="referat-feil" role="alert">{summary.error}</p>}
        {summary.warnings.length > 0 && <p className="summary-warning" role="status">{summary.warnings.join("\n")}</p>}
        {summary.generating && (
          <div className="referat-laster" style={{ display: "flex" }}>
            <div className="spinner" />
            <span>{summary.progress || "Genererer referat …"}</span>
          </div>
        )}
        {hasText
          ? <div className="referat-panel-body" style={{ display: "block" }} dangerouslySetInnerHTML={{ __html: summaryToHtml(summary.text) }} />
          : summary.error && <div className="referat-panel-body" style={{ display: "block", color: "#ba3a26" }}>{summary.error}</div>}
      </div>
      {hasText && (
        <div className="referat-footer" style={{ display: "flex" }}>
          <button className="knapp knapp-sekundær knapp-xs" data-usage-action="copy_summary"
            onClick={event => copy(summary.text.replace(/\*\*(.+?)\*\*/g, "$1").replace(/^#{1,3} /gm, ""), { button: event.currentTarget })}>Kopier</button>
          <span>Modell: {summary.model}{summary.promptTitle ? ` · ${summary.promptTitle}` : ""}</span>
          <span style={{ marginLeft: "auto" }} className="fotnote">
            Gjennomgå innhold og mottaker før du deler eller lagrer referatet
          </span>
        </div>
      )}
      <DiffDetails previous={summary.previous} current={summary.text} summary="Endringer fra forrige versjon" />
    </div>
  );
}
