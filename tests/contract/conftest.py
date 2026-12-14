"""Black-box contract tests that replay the calls the web app makes.

By default they run in-process against the FastAPI app with model backends faked.
Set CONTRACT_BASE_URL to run the same tests against another implementation (for
example the Kotlin API). That implementation must be started with the same fakes:
transcription answers "Hei verden." in one segment and the LLM answers "Referat."
(for `avtaler`, streamed as the single token "Referat.").
"""

import os
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient

BASE_URL = os.getenv("CONTRACT_BASE_URL")
SEGMENT = {"start": 0.0, "slutt": 1.5, "tekst": "Hei verden.", "taler": "SPEAKER_00"}


class Api(SimpleNamespace):
    client: httpx.Client
    in_process: bool


@pytest.fixture
def api(monkeypatch, tmp_path):
    if BASE_URL:
        with httpx.Client(base_url=BASE_URL, timeout=30) as client:
            yield Api(client=client, in_process=False)
        return

    from importlib import import_module
    from frontend.routes import helse, recordings, referat, sanntid, transkripsjon
    from shared.contracts.transcription import TranskripsjonSvar
    from shared.services.jobs import JobStore
    from shared.services.llm_proxy_client import LlmModell, LlmStatus

    monkeypatch.setenv("AUTH_REQUIRED", "false")
    monkeypatch.delenv("ACCESS_PASSWORD", raising=False)
    monkeypatch.delenv("FEEDBACK_BUCKET", raising=False)
    store = JobStore(tmp_path)
    monkeypatch.setattr(transkripsjon, "job_store", store)
    monkeypatch.setattr(helse, "job_store", store)
    recordings.sessions.clear()

    async def transcribe_file(path, **kwargs):
        return TranskripsjonSvar(tekst="Hei verden.", segmenter=[SEGMENT])

    async def transcribe_pcm(pcm, **kwargs):
        return TranskripsjonSvar(tekst="Hei verden.", segmenter=[SEGMENT])

    async def complete(system, user, model, **kwargs):
        return "Referat."

    async def stream(system, user, model, **kwargs):
        yield "Referat.", False, "Referat."
        yield "", True, "Referat."

    async def status():
        return LlmStatus(tilgjengelig=True, standard_modell="borealis-4b", modeller=[LlmModell(id="borealis-4b"),
                                                                                    LlmModell(id="nb-whisper-large")])

    monkeypatch.setattr(transkripsjon, "transkriber_remote", transcribe_file)
    monkeypatch.setattr(recordings, "transkriber_remote_pcm", transcribe_pcm)
    monkeypatch.setattr(sanntid, "transkriber_remote_pcm", transcribe_pcm)
    monkeypatch.setattr(referat, "kall_llm", complete)
    monkeypatch.setattr(referat, "stream_llm_tokens", stream)
    monkeypatch.setattr(helse, "hent_llm_status", status)
    app = import_module("frontend.app").create_app()
    with TestClient(app) as client:
        yield Api(client=client, in_process=True, app=app)
    recordings.sessions.clear()
