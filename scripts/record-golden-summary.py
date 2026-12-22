#!/usr/bin/env python3
"""Regenerate tests/golden/*.json from tests/golden/meeting.txt.

Default: the deterministic scripted model from tests/summary_fakes.py (no network).
--live: record answers from the configured model API (AI_PROXY_URL etc.) instead.
Review the diff before committing; a changed fixture means changed engine behaviour.
"""
import argparse
import asyncio
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
os.environ.setdefault("AUTH_REQUIRED", "false")

from frontend import compact_summary, grounded_summary, long_transcript  # noqa: E402
from frontend.routes import referat  # noqa: E402
from tests.golden import text_cases  # noqa: E402
from tests.golden.replay import GOLDEN, ROUTE_CASES, Recorder, count_by_length, save  # noqa: E402
from tests.summary_fakes import structured_reply  # noqa: E402
from worker.prompts.handlinger import hent_handling  # noqa: E402
from shared.services import llm_proxy_client  # noqa: E402
from shared.services.llm_proxy_client import LlmForesporsel  # noqa: E402

LONG_BUDGET = 992  # Just under what the whole meeting needs, so it is processed in several parts.
# A context where the full draft prompt does not fit, so the compact engine extracts evidence first.
EXTRACT_CONTEXT, EXTRACT_MAX_TOKENS = 9200, 8000


async def scripted(system, user, model=None, **options):
    reply = structured_reply(system, user)
    if reply is not None:
        return reply
    if "NOTES" in system.upper() or system.startswith(long_transcript._NOTES_SYSTEM[:40]):
        return "Notater: " + user[-60:].replace("\n", " ")
    return "PVK er uavklart. Gro lager ledernotatet. Kostnadene er foreløpige."


async def collect(events):
    return [event async for event in events]


async def main(live):
    transcript = (GOLDEN / "meeting.txt").read_text()
    if live:
        from shared.services.llm_proxy_client import kall
        call = kall
    else:
        call = scripted

    handling = hent_handling("referat")
    request = LlmForesporsel(transkripsjon=transcript)
    build = lambda text: referat._bygg_handling_prompt(handling, request.model_copy(update={"transkripsjon": text}))[:2]

    recorder = Recorder(call)
    events = await collect(grounded_summary.generate(transcript, build, None, call=recorder, count=count_by_length,
                                                     max_tokens=None, comprehensive=True))
    save("grounded_referat", {"transcript": "meeting.txt", "exchanges": recorder.exchanges, "events": events})

    recorder = Recorder(call)
    events = await collect(long_transcript.generate(transcript, build, None, call=recorder, count=count_by_length,
                                                    max_tokens=100, context_tokens=LONG_BUDGET))
    save("long_transcript", {"transcript": "meeting.txt", "context_tokens": LONG_BUDGET, "max_tokens": 100,
                             "exchanges": recorder.exchanges, "events": events})

    custom = LlmForesporsel(transkripsjon=transcript, scenario="egendefinert", instruksjoner="Skriv kort.")
    custom_build = lambda text: referat._bygg_handling_prompt(handling, custom.model_copy(update={"transkripsjon": text}))[:2]
    recorder = Recorder(call)
    saved = dict(llm_proxy_client._OPTIONS)
    llm_proxy_client._OPTIONS["num_ctx"] = EXTRACT_CONTEXT
    try:
        events = await collect(compact_summary.generate(transcript, custom_build, None, call=recorder,
                                                        count=count_by_length, max_tokens=EXTRACT_MAX_TOKENS))
    finally:
        llm_proxy_client._OPTIONS.update(saved)
    save("compact_extract", {"transcript": "meeting.txt", "request": custom.model_dump(exclude={"transkripsjon"}),
                             "num_ctx": EXTRACT_CONTEXT, "max_tokens": EXTRACT_MAX_TOKENS,
                             "exchanges": recorder.exchanges, "events": events})

    # Whole route-level runs: scenario routing, prompt building and generation options.
    for name, (action, body) in ROUTE_CASES.items():
        recorder = Recorder(call)
        request = LlmForesporsel(transkripsjon=transcript, **body)
        original = referat.kall_llm, referat.count_llm_tokens
        referat.kall_llm, referat.count_llm_tokens = recorder, count_by_length
        try:
            events = await collect(referat._handling_events(hent_handling(action), request))
        finally:
            referat.kall_llm, referat.count_llm_tokens = original
        save(name, {"transcript": "meeting.txt", "action": action, "request": body,
                    "exchanges": recorder.exchanges, "events": events})

    save("text_vectors", text_cases.vectors())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true")
    asyncio.run(main(parser.parse_args().live))
