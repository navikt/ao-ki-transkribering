"""The summary engine must send the recorded requests and produce the recorded events.

Regenerate with scripts/record-golden-summary.py when behaviour is changed on purpose.
"""

import pytest

from frontend import grounded_summary, long_transcript
from frontend.routes import referat
from shared.services.llm_proxy_client import LlmForesporsel
from tests.golden import text_cases
from tests.golden.replay import GOLDEN, ROUTE_CASES, Replay, count_by_length, load
from worker.prompts.handlinger import hent_handling


def _builder():
    handling, request = hent_handling("referat"), LlmForesporsel(transkripsjon="")
    return lambda text: referat._bygg_handling_prompt(handling, request.model_copy(update={"transkripsjon": text}))[:2]


async def _collect(events):
    return [event async for event in events]


async def test_grounded_referat_matches_recording():
    fixture = load("grounded_referat")
    replay = Replay(fixture["exchanges"])
    events = await _collect(grounded_summary.generate(
        (GOLDEN / fixture["transcript"]).read_text(), _builder(), None, call=replay,
        count=count_by_length, max_tokens=None, comprehensive=True))
    replay.finished()
    assert events == fixture["events"]


async def test_compact_extract_matches_recording(monkeypatch):
    from frontend import compact_summary
    from shared.services import llm_proxy_client

    fixture = load("compact_extract")
    monkeypatch.setitem(llm_proxy_client._OPTIONS, "num_ctx", fixture["num_ctx"])
    handling = hent_handling("referat")
    request = LlmForesporsel(transkripsjon="", **fixture["request"])
    build = lambda text: referat._bygg_handling_prompt(handling, request.model_copy(update={"transkripsjon": text}))[:2]
    replay = Replay(fixture["exchanges"])
    events = await _collect(compact_summary.generate(
        (GOLDEN / fixture["transcript"]).read_text(), build, None, call=replay,
        count=count_by_length, max_tokens=fixture["max_tokens"]))
    replay.finished()
    assert events == fixture["events"]


@pytest.mark.parametrize("name", ROUTE_CASES)
async def test_route_matches_recording(name, monkeypatch):
    fixture = load(name)
    replay = Replay(fixture["exchanges"])
    monkeypatch.setattr(referat, "kall_llm", replay)
    monkeypatch.setattr(referat, "count_llm_tokens", count_by_length)
    request = LlmForesporsel(transkripsjon=(GOLDEN / fixture["transcript"]).read_text(), **fixture["request"])
    events = await _collect(referat._handling_events(hent_handling(fixture["action"]), request))
    replay.finished()
    assert events == fixture["events"]


def test_text_vectors_match_recording():
    assert text_cases.vectors() == load("text_vectors")


async def test_long_transcript_chunking_matches_recording():
    fixture = load("long_transcript")
    replay = Replay(fixture["exchanges"])
    events = await _collect(long_transcript.generate(
        (GOLDEN / fixture["transcript"]).read_text(), _builder(), None, call=replay,
        count=count_by_length, max_tokens=fixture["max_tokens"], context_tokens=fixture["context_tokens"]))
    replay.finished()
    assert events == fixture["events"]
