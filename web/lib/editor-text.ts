interface Node {
  type?: string;
  text?: string;
  attrs?: { start?: number };
  content?: Node[];
}

function inlineText(node: Node): string {
  return (node.content || []).map(child => {
    if (child.type === "hardBreak") return "\n";
    return child.text ?? inlineText(child);
  }).join("");
}

function blockLines(node: Node): string[] {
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

function listItemLines(item: Node, marker: string): string[] {
  const lines = (item.content || []).flatMap(child => blockLines(child));
  const indent = " ".repeat(marker.length);
  return lines.map((line, i) => (i === 0 ? marker : indent) + line);
}

export function toPlainText(doc: Node): string {
  const blocks: string[] = [];
  let previousList = false;
  for (const node of doc.content || []) {
    const isList = node.type === "bulletList" || node.type === "orderedList";
    if (blocks.length && !(isList && previousList)) blocks.push("");
    blocks.push(...blockLines(node));
    previousList = isList;
  }
  return blocks.join("\n").trim();
}

export function escapeHtml(value: string): string {
  return value.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

export function textToHtml(text: string): string {
  const inline = (value: string) => escapeHtml(value).replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>");
  const html: string[] = [];
  let list: "ul" | "ol" | null = null;
  let paragraph: string[] = [];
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
      html.push(`<li><p>${inline((bullet || numbered)![1])}</p></li>`);
    } else if (!line.trim()) {
      flushParagraph(); closeList();
    } else {
      closeList(); paragraph.push(line);
    }
  }
  flushParagraph(); closeList();
  return html.join("");
}

/** Summaries are shown as escaped text with **bold** and # headings as <strong>. */
export function summaryToHtml(text: string): string {
  return escapeHtml(text)
    .replace(/\*\*(.+?)\*\*/g, "<strong>$1</strong>")
    .replace(/^(#{1,3}) (.+)$/gm, (_, _h, t) => `<strong>${t}</strong>`)
    .replace(/\n/g, "<br>");
}
