"use client";

import { DEFAULT_SPEAKER_NAMES, ROLE_CHIPS, SPEAKER_COLORS, formatTime, speakerClass, speakerName, type DialogLine, type SpeakerNames } from "@/lib/transcript";
import type { TranscriptSource } from "@/lib/types";

export function SpeakerRow({ source, speakers, names, onChange }: {
  source: TranscriptSource; speakers: number[]; names: SpeakerNames; onChange: (n: number, name: string) => void;
}) {
  return (
    <div className="taler-navn-rad">
      {speakers.map(n => {
        const value = names[source][n] ?? (DEFAULT_SPEAKER_NAMES[n] || `Taler ${n + 1}`);
        const id = `${source}-taler-${n}-navn`;
        return (
          <div className="taler-navn-felt" key={n}>
            <span className="taler-navn-farge" style={{ background: SPEAKER_COLORS[n] || "#999" }} />
            <label htmlFor={id}>Taler {n + 1}:</label>
            <input type="text" id={id} value={value} placeholder="Veileder, Bruker …"
              onChange={event => onChange(n, event.target.value)} />
            <div className="rolle-chips">
              {ROLE_CHIPS.map(role => (
                <button key={role} type="button" className={"rolle-chip" + (role === value ? " aktiv" : "")}
                  onClick={() => onChange(n, role)}>{role}</button>
              ))}
            </div>
          </div>
        );
      })}
    </div>
  );
}

export function Dialog({ lines, names, source, timeFirst = false }: {
  lines: DialogLine[]; names: SpeakerNames; source: TranscriptSource; timeFirst?: boolean;
}) {
  return (
    <>
      {lines.map((line, i) => (
        <div className="dialog-linje" key={i} data-taler={line.speaker}>
          <div className={`dialog-taler-brikke ${speakerClass(line.speaker)}`}>{speakerName(line.speaker, names, source)}</div>
          <div>
            {timeFirst && <time style={{ display: "block", fontSize: ".75rem", color: "#555" }}>{formatTime(line.start)}</time>}
            <div className="dialog-tekst">{line.text}</div>
            {!timeFirst && <div className="dialog-tid">{formatTime(line.start)}</div>}
          </div>
        </div>
      ))}
    </>
  );
}
