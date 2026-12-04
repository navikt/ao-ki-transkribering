"use client";

import { useState } from "react";
import { EditorContent, useEditor, useEditorState } from "@tiptap/react";
import StarterKit from "@tiptap/starter-kit";
import { useApp } from "./AppProvider";
import { textToHtml, toPlainText } from "@/lib/editor-text";

const COMMANDS = [
  { cmd: "bold", label: "Fet", content: <b>B</b> },
  { cmd: "italic", label: "Kursiv", content: <i>I</i> },
  { cmd: "h2", label: "Overskrift", content: "Overskrift" },
  { cmd: "h3", label: "Underoverskrift", content: "Underoverskrift" },
  { cmd: "bulletList", label: "Punktliste", content: "Punktliste" },
  { cmd: "orderedList", label: "Nummerert liste", content: "Nummerert liste" },
  { cmd: "undo", label: "Angre", content: "Angre" },
  { cmd: "redo", label: "Gjør om", content: "Gjør om" },
] as const;

export function ReferatEditor({ generatedText }: { generatedText: string }) {
  const { copy } = useApp();
  const [status, setStatus] = useState("");

  const editor = useEditor({
    immediatelyRender: false,
    extensions: [StarterKit.configure({
      link: false, underline: false, code: false, codeBlock: false, blockquote: false,
      horizontalRule: false, strike: false, heading: { levels: [2, 3] },
    })],
    editorProps: {
      attributes: {
        role: "textbox", "aria-multiline": "true", spellcheck: "true", lang: "nb",
        "aria-labelledby": "referat-editor-tittel",
      },
    },
    onUpdate: () => setStatus(""),
  });

  const state = useEditorState({
    editor,
    selector: ({ editor }) => ({
      empty: editor?.isEmpty ?? true,
      active: {
        bold: editor?.isActive("bold") ?? false,
        italic: editor?.isActive("italic") ?? false,
        h2: editor?.isActive("heading", { level: 2 }) ?? false,
        h3: editor?.isActive("heading", { level: 3 }) ?? false,
        bulletList: editor?.isActive("bulletList") ?? false,
        orderedList: editor?.isActive("orderedList") ?? false,
      } as Record<string, boolean>,
      canUndo: editor?.can().undo() ?? false,
      canRedo: editor?.can().redo() ?? false,
    }),
  });

  const run = (cmd: string) => {
    if (!editor) return;
    const chain = editor.chain().focus();
    switch (cmd) {
      case "bold": chain.toggleBold(); break;
      case "italic": chain.toggleItalic(); break;
      case "h2": chain.toggleHeading({ level: 2 }); break;
      case "h3": chain.toggleHeading({ level: 3 }); break;
      case "bulletList": chain.toggleBulletList(); break;
      case "orderedList": chain.toggleOrderedList(); break;
      case "undo": chain.undo(); break;
      case "redo": chain.redo(); break;
    }
    chain.run();
  };

  const useDraft = () => {
    if (!generatedText || !editor) return;
    if (!editor.isEmpty && !confirm("Erstatte teksten i editoren med det genererte referatet?")) return;
    editor.commands.setContent(textToHtml(generatedText), { emitUpdate: true });
    editor.commands.focus();
  };

  const copyEdited = async (button: HTMLButtonElement) => {
    if (!editor) return;
    const text = toPlainText(editor.getJSON());
    if (!text.trim()) return;
    const copied = await copy(text, { html: editor.isEmpty ? "" : editor.getHTML(), button });
    setStatus(copied ? "Kopiert" : "Kunne ikke kopiere. Marker teksten og kopier manuelt.");
  };

  return (
    <details className="referat-editor">
      <summary>Rediger referat</summary>
      <h2 className="seksjon-tittel" id="referat-editor-tittel">Bearbeidet referat</h2>
      <div className="referat-editor-verktoy" role="toolbar" aria-label="Formatering">
        {COMMANDS.map(({ cmd, label, content }) => (
          <button
            key={cmd} type="button" className="knapp knapp-sekundær knapp-xs"
            aria-label={label} title={label === "Fet" || label === "Kursiv" ? label : undefined}
            aria-pressed={cmd in (state?.active ?? {}) ? state?.active[cmd] : undefined}
            disabled={(cmd === "undo" && !state?.canUndo) || (cmd === "redo" && !state?.canRedo)}
            onClick={() => run(cmd)}
          >{content}</button>
        ))}
      </div>
      <div className="referat-editor-flate"><EditorContent editor={editor} /></div>
      <div className="referat-editor-handlinger">
        <button className="knapp knapp-sekundær knapp-xs" disabled={!generatedText.trim()} onClick={useDraft}>Bruk utkast</button>
        <button className="knapp knapp-sekundær knapp-xs" disabled={state?.empty ?? true}
          onClick={event => copyEdited(event.currentTarget)}>Kopier bearbeidet referat</button>
        <span className="fotnote" role="status">{status}</span>
      </div>
      <p className="fotnote">Teksten lagres ikke og forsvinner når du lukker eller laster siden på nytt.</p>
    </details>
  );
}
