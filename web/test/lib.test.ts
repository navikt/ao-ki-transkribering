import { describe, expect, it } from "vitest";
import { appendLiveSegments, buildDialog, isSentenceEnd, speakerName } from "@/lib/transcript";
import { summaryDiff } from "@/lib/diff";
import { baselineDraft, isValid, overrides } from "@/lib/prompts";
import { textToHtml, toPlainText } from "@/lib/editor-text";
import { SessionAccess } from "@/lib/session-access";
import type { PromptDefinition } from "@/lib/types";

describe("transcript", () => {
  it("keeps abbreviations and ellipses from ending a sentence", () => {
    expect(isSentenceEnd("Det er bl.a.")).toBe(false);
    expect(isSentenceEnd("Vel…")).toBe(false);
    expect(isSentenceEnd("Ferdig.")).toBe(true);
    expect(isSentenceEnd('Han sa "ja."')).toBe(true);
  });

  it("merges same-speaker fragments until a sentence ends", () => {
    const lines = buildDialog([
      { start: 0, slutt: 1, tekst: "Hei på", taler: "SPEAKER_00" },
      { start: 1, slutt: 2, tekst: "deg.", taler: "SPEAKER_00" },
      { start: 2, slutt: 3, tekst: "Hallo", taler: "SPEAKER_01" },
    ]);
    expect(lines).toEqual([
      { speaker: "SPEAKER_00", text: "Hei på deg.", start: 0, end: 2 },
      { speaker: "SPEAKER_01", text: "Hallo", start: 2, end: 3 },
    ]);
  });

  it("starts a new live line across a capture gap", () => {
    const first = appendLiveSegments([], [{ tekst: "Vi skal", taler: "SPEAKER_00", start: 0 }], []);
    const joined = appendLiveSegments(first, [{ tekst: "videre.", taler: "SPEAKER_00", start: 5 }], []);
    expect(joined).toHaveLength(1);
    const split = appendLiveSegments(first, [{ tekst: "videre.", taler: "SPEAKER_00", start: 5 }], [{ sample_offset: 3 * 16000 }]);
    expect(split).toHaveLength(2);
  });

  it("prefers the active source's speaker name", () => {
    const names = { batch: { 0: "Veileder" }, sanntid: { 0: "Bruker" } };
    expect(speakerName("SPEAKER_00", names, "batch")).toBe("Veileder");
    expect(speakerName("SPEAKER_00", { batch: {}, sanntid: { 0: "Bruker" } }, "batch")).toBe("Bruker");
    expect(speakerName("SPEAKER_UNKNOWN", names, "batch")).toBe("Ukjent taler");
  });
});

describe("summaryDiff", () => {
  it("returns null for identical text and marks changes otherwise", () => {
    expect(summaryDiff("a b", "a b")).toBeNull();
    const parts = summaryDiff("a b", "a c")!;
    expect(parts.some(part => part.added)).toBe(true);
    expect(parts.some(part => part.removed)).toBe(true);
  });
});

describe("prompts", () => {
  const definition: PromptDefinition = {
    prompt: { id: "basis_0_4", title: "Basis" }, system_prompt: "sys", user_prompt: "Tekst: {transkripsjon}",
    temperature: 0.2, top_p: 0.9, max_tokens: 1024, repeat_penalty: null, context_tokens: 8000,
  };

  it("has no overrides until a value changes", () => {
    const draft = baselineDraft(definition);
    expect(overrides(draft, definition)).toBeNull();
    expect(overrides({ ...draft, temperature: "0.5" }, definition)?.temperature).toBe(0.5);
  });

  it("requires {transkripsjon} exactly once and parameters in range", () => {
    const draft = baselineDraft(definition);
    expect(isValid(draft, definition)).toBe(true);
    expect(isValid({ ...draft, user_prompt: "ingen" }, definition)).toBe(false);
    expect(isValid({ ...draft, user_prompt: "{transkripsjon}{transkripsjon}" }, definition)).toBe(false);
    expect(isValid({ ...draft, max_tokens: "64" }, definition)).toBe(false);
    expect(isValid({ ...draft, top_p: "0" }, definition)).toBe(false);
  });
});

describe("editor text", () => {
  it("round-trips lists and headings", () => {
    const html = textToHtml("## Tittel\n\n- en\n- to\n\nTekst **fet**");
    expect(html).toContain("<h2>Tittel</h2>");
    expect(html).toContain("<ul>");
    expect(html).toContain("<strong>fet</strong>");
    const doc = {
      content: [
        { type: "heading", content: [{ type: "text", text: "Tittel" }] },
        { type: "bulletList", content: [{ type: "listItem", content: [{ type: "paragraph", content: [{ type: "text", text: "en" }] }] }] },
      ],
    };
    expect(toPlainText(doc)).toBe("Tittel\n\n- en");
  });

  it("escapes HTML", () => {
    expect(textToHtml("<b>x</b>")).toBe("<p>&lt;b&gt;x&lt;/b&gt;</p>");
  });
});

describe("SessionAccess", () => {
  it("flags a login requirement on 401 and chooses the password login when asked", async () => {
    const changes: [boolean, string][] = [];
    const response = new Response(null, { status: 401, headers: { "X-Access-Password-Required": "true" } });
    const session = new SessionAccess(async () => response, (required, url) => changes.push([required, url]));
    const res = await session.fetch("/api/x");
    expect(res.status).toBe(401);
    expect(session.required).toBe(true);
    expect(changes[0][1]).toContain("/login");
    expect(changes[0][1]).not.toContain("/oauth2");
  });

  it("short-circuits requests while a login is required", async () => {
    let calls = 0;
    const session = new SessionAccess(async () => { calls++; return new Response(null, { status: 401 }); });
    await session.fetch("/a");
    await session.fetch("/b");
    expect(calls).toBe(1);
  });
});
