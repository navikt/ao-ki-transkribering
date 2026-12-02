import { Editor } from "@tiptap/core";
import StarterKit from "@tiptap/starter-kit";

function inlineText(node) {
  return (node.content || []).map(child => {
    if (child.type === "hardBreak") return "\n";
    return child.text ?? inlineText(child);
  }).join("");
}

function blockLines(node) {
  switch (node.type) {
    case "bulletList":
      return (node.content || []).flatMap(item => listItemLines(item, "- "));
    case "orderedList": {
      const start = node.attrs?.start ?? 1;
      return (node.content || []).flatMap((item, i) => listItemLines(item, `${start + i}. `));
    }
    default:
      return inlineText(node).split("\n");
  }
}

function listItemLines(item, marker) {
  const lines = (item.content || []).flatMap(child => blockLines(child));
  const indent = " ".repeat(marker.length);
  return lines.map((line, i) => (i === 0 ? marker : indent) + line);
}

function toPlainText(doc) {
  const blocks = [];
  let previousList = false;
  for (const node of doc.content || []) {
    const isList = node.type === "bulletList" || node.type === "orderedList";
    if (blocks.length && !(isList && previousList)) blocks.push("");
    blocks.push(...blockLines(node));
    previousList = isList;
  }
  return blocks.join("\n").trim();
}

function textToHtml(text) {
  const escape = value => value.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
  const inline = value => escape(value).replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>");
  const html = [];
  let list = null;
  let paragraph = [];
  const closeList = () => { if (list) html.push(`</${list}>`); list = null; };
  const flushParagraph = () => {
    if (paragraph.length) html.push(`<p>${paragraph.map(inline).join("<br>")}</p>`);
    paragraph = [];
  };
  for (const line of text.split("\n")) {
    const heading = line.match(/^(#{1,3}) +(.+)$/);
    const bullet = line.match(/^\s*[-*] +(.+)$/);
    const numbered = line.match(/^\s*\d+[.)] +(.+)$/);
    if (heading) {
      flushParagraph(); closeList();
      const level = Math.max(2, heading[1].length);
      html.push(`<h${level}>${inline(heading[2])}</h${level}>`);
    } else if (bullet || numbered) {
      flushParagraph();
      const tag = bullet ? "ul" : "ol";
      if (list !== tag) { closeList(); html.push(`<${tag}>`); list = tag; }
      html.push(`<li><p>${inline((bullet || numbered)[1])}</p></li>`);
    } else if (!line.trim()) {
      flushParagraph(); closeList();
    } else {
      closeList(); paragraph.push(line);
    }
  }
  flushParagraph(); closeList();
  return html.join("");
}

const COMMANDS = {
  bold: chain => chain.toggleBold(),
  italic: chain => chain.toggleItalic(),
  h2: chain => chain.toggleHeading({ level: 2 }),
  h3: chain => chain.toggleHeading({ level: 3 }),
  bulletList: chain => chain.toggleBulletList(),
  orderedList: chain => chain.toggleOrderedList(),
  undo: chain => chain.undo(),
  redo: chain => chain.redo(),
};

const ACTIVE = {
  bold: editor => editor.isActive("bold"),
  italic: editor => editor.isActive("italic"),
  h2: editor => editor.isActive("heading", { level: 2 }),
  h3: editor => editor.isActive("heading", { level: 3 }),
  bulletList: editor => editor.isActive("bulletList"),
  orderedList: editor => editor.isActive("orderedList"),
};

function create({ element, toolbar, labelledby, onChange }) {
  const editor = new Editor({
    element,
    extensions: [StarterKit.configure({
      link: false, underline: false, code: false, codeBlock: false, blockquote: false,
      horizontalRule: false, strike: false, heading: { levels: [2, 3] },
    })],
    editorProps: {
      attributes: {
        role: "textbox",
        "aria-multiline": "true",
        spellcheck: "true",
        lang: "nb",
        ...(labelledby ? { "aria-labelledby": labelledby } : {}),
      },
    },
    onUpdate: () => onChange?.(),
    onTransaction: () => syncToolbar(),
  });

  function syncToolbar() {
    if (!toolbar) return;
    toolbar.querySelectorAll("[data-cmd]").forEach(button => {
      const cmd = button.dataset.cmd;
      if (ACTIVE[cmd]) button.setAttribute("aria-pressed", String(ACTIVE[cmd](editor)));
      if (cmd === "undo") button.disabled = !editor.can().undo();
      if (cmd === "redo") button.disabled = !editor.can().redo();
    });
  }

  toolbar?.addEventListener("click", event => {
    const button = event.target.closest("[data-cmd]");
    const run = button && COMMANDS[button.dataset.cmd];
    if (run) run(editor.chain().focus()).run();
  });
  syncToolbar();

  return {
    getText: () => toPlainText(editor.getJSON()),
    getHTML: () => (editor.isEmpty ? "" : editor.getHTML()),
    setText(text) {
      editor.commands.setContent(text ? textToHtml(text) : "", { emitUpdate: true });
    },
    focus: () => editor.commands.focus(),
    destroy: () => editor.destroy(),
  };
}

window.ReferatEditor = { create };
