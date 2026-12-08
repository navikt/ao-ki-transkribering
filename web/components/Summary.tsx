"use client";

import { useMemo, useState } from "react";
import { summaryDiff } from "@/lib/diff";
import { summaryToHtml } from "@/lib/editor-text";
import { useApp } from "./AppProvider";
import type { LiveSummaryState } from "@/hooks/useSummary";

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

export function LiveSummary({ live, llmAvailable, llmMessage, showAuto, onToggle, onAuto, onUpdate }: {
  live: LiveSummaryState; llmAvailable: boolean; llmMessage?: string; showAuto: boolean;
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
            {live.text
              ? <div dangerouslySetInnerHTML={{ __html: summaryToHtml(live.text) }} />
              : <span className="live-referat-tom">{showAuto ? "Utkast vises her etter ca. 2–3 minutters tale …" : "Utkastet vises her når det er klart."}</span>}
          </div>
          {live.warnings.length > 0 && <p className="summary-warning" role="status">{live.warnings.join("\n")}</p>}
          <div className="live-referat-footer">
            {showAuto && (
              <>
                <button className={"knapp knapp-sekundær knapp-xs" + (llmAvailable ? "" : " knapp-utilgjengelig")}
                  disabled={!llmAvailable} title={disabledTitle} onClick={onUpdate}>Oppdater nå</button>
                <button className="knapp knapp-sekundær knapp-xs" onClick={() => onAuto(!live.auto)}>
                  {live.auto ? "⏸ Pause auto" : "▶ Start auto"}
                </button>
              </>
            )}
            <button className="knapp knapp-sekundær knapp-xs" data-usage-action="copy_summary"
              onClick={event => copy(live.text.replace(/\*\*(.+?)\*\*/g, "$1").replace(/^#{1,3} /gm, ""), { button: event.currentTarget })}>Kopier</button>
            <span className="fotnote" style={{ marginLeft: "auto" }}>{live.info}</span>
          </div>
          <DiffDetails previous={live.previous} current={live.text} summary="Endringer fra forrige utkast" />
        </div>
      )}
    </div>
  );
}
