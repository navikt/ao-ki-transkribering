"""Inputs for the text helpers the Kotlin port must reproduce exactly; outputs are recorded from Python."""

SENTENCES = [
    "",
    "Hei. Dette er en test.",
    "Møtet starter kl. 10. Vi tar en pause etter 2 t. Deretter fortsetter vi.",
    "Dr. Hansen kommer. Han sa f.eks. at NAV.no er nede. Ok?",
    "Hva skjer nå? Ingen vet! «Kanskje i morgen.» Sa hun.",
    "Det koster ca. 300 kr. Prisen er inkl. mva. Neste punkt.",
    "Vi ses ... Kanskje. Eller... Nei.",
    "Han sa (som vanlig.) Neste sak er budsjett.",
    "Se pkt. 3. Se også nr. 4 og s. 12. Slutt.",
    "U.S.A. er stort. EU-landene også.",
    "  Mellomrom   rundt   ord.  Og flere.  ",
    "Linje en.\nLinje to. Ny setning.",
    "Tall 3.5 og 4. Mai kommer.",
    "«Hei.» \"Hallo.\" 'Ja.' Ferdig.",
    "Ærlig talt. Østlandet. Åpent møte.",
    "Emoji 😀 i teksten. Neste setning.",
    "jf. avtalen. Vi følger opp.",
]

NORMALISE = [
    "Ikkje gjer det. Me kjem frå Bergen og veit kva ho seier.",
    "<think>tenker</think> Svar: IKKJE noko.",
    "Før <think>skjult\nlinje</think>etter <think>åpen uten slutt",
    "Brukaren og rettleiaren snakka om tilskot. Tida er ute. NÅR?",
    "Eit dei deira nokon nokre inga hjå",
    "  plain bokmål tekst  ",
]

GUARD = [
    ("Gro: Jeg lager utkastet til ledernotatet.\nRoman: Kostnadene er foreløpige.",
     "PVK er uavklart. Gro lager ledernotatet. Kostnadene er foreløpige."),
    ("Kari: Ola skal lage en oversikt over budsjettet.\nOla: Ja, jeg tar ansvar for det.\nKari: Vi skal møtes igjen.",
     "## Status\n\nBudsjettet ble diskutert.\n\n## Oppgaver\n\n- Ola lager oversikt.\n- Kari avklarer.\n\n## Neste møte\n\nVi møtes igjen."),
    ("Per (prosjektleder): Vi må avklare juss.\nAnne: Jeg skal undersøke dette nærmere.",
     "**Kort oppsummering**\nPer er prosjektleder. Juss er uavklart.\n\n1. Bakgrunn\nNoe skjedde.\n2. Konklusjon\nIngenting."),
    ("A: Hva skal vi gjøre?\nB: Vi skal se på det.", "Ansvarlig er B. Alt ble ellers diskutert."),
    ("Lise: Jeg følger opp med [lenke] og `kode` *viktig*.", "Kun ansvarsfordeling her."),
    ("Tom: Han skal.\nEva: Eva og Mons skal også lage rapport til fredag.",
     "## 1. Tema\nTekst om tema.\n## 3. Annet\nMer tekst.\n- punkt en\n  fortsetter her\n- punkt to"),
]

REMOVE_UNSUPPORTED = [
    ("PVK er uavklart. Gro lager notatet.\n\nKostnader er usikre. Ingen frist.",
     [{"claim": "Gro lager notatet."}, {"claim": "Ingen frist."}]),
    ("En. To.", [{"claim": "En."}, {"claim": "To."}]),
]

SPLIT_TEXT = [
    ("kort", 900),
    ("ord " * 400, 900),
    ("æøå" * 200 + "\n" + "x" * 50, 100),
    ("linje1\nlinje2\nlinje3\n" * 30, 64),
    ("😀" * 40, 10),
]


def vectors():
    from frontend.grounded_summary import _SENTENCES, _remove_unsupported
    from frontend.long_transcript import split_text
    from frontend.summary_assignments import guard_assignments
    from worker.prompts import normaliser_til_bokmal

    return {
        "sentences": [{"input": text, "output": _SENTENCES.split(text)} for text in SENTENCES],
        "normalise": [{"input": text, "output": normaliser_til_bokmal(text)} for text in NORMALISE],
        "guard": [{"source": source, "draft": draft, "comprehensive": comprehensive,
                   "output": guard_assignments(source, draft, comprehensive=comprehensive)}
                  for source, draft in GUARD for comprehensive in (True, False)],
        "remove_unsupported": [{"draft": draft, "issues": issues, "output": _remove_unsupported(draft, issues)}
                               for draft, issues in REMOVE_UNSUPPORTED],
        "split_text": [{"text": text, "limit": limit, "output": split_text(text, limit)}
                       for text, limit in SPLIT_TEXT],
    }
