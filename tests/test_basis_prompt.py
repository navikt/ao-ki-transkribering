import json
from uuid import uuid4
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from frontend.routes import referat as routes
from frontend.summary_jobs import SummaryJobs
from shared.services.jobs import JobStore
from shared.services import llm_proxy_client
from worker.prompts.versions import BASIS_0_4


def test_basis_release_has_the_requested_settings():
    assert BASIS_0_4.metadata() == {"id": "basis_0_4", "title": "Basis 0.4", "version": "0.4", "mode": "ett_steg",
                                    "based_on": "basis_0_3"}
    assert (BASIS_0_4.model, BASIS_0_4.cloud_model) == ("hf.co/NbAiLab/borealis-12b-gguf:Q4_K_M", "borealis-12b")
    assert (BASIS_0_4.temperature, BASIS_0_4.top_p, BASIS_0_4.num_ctx, BASIS_0_4.max_tokens) == (0.1, 0.9, 32768, 2048)


@pytest.mark.parametrize("endpoint", ["/api/referat", "/api/referat/stream", "/api/referat/rullerende/stream"])
@pytest.mark.parametrize("scenario", ["basis_0_4"])
def test_basis_uses_exact_prompt_and_one_generation_without_legacy_review(monkeypatch, endpoint, scenario):
    text = "Bruker: Jeg vil tenke på tiltaket. Veileder: Vi avtaler ingenting nå."
    result = "  Bakgrunn for møtet\nOppfølging.\nAvtaler\nIngen  "
    model = AsyncMock(return_value=result)
    monkeypatch.setattr(routes, "kall_llm", model)
    counter = AsyncMock(return_value=100)
    monkeypatch.setattr(routes, "count_llm_tokens", counter)
    app = FastAPI()
    app.include_router(routes.router)
    response = TestClient(app).post(endpoint, json={"transkripsjon": text, "scenario": scenario})
    assert response.status_code == 200
    if endpoint.endswith("stream"):
        events = [json.loads(line[6:]) for line in response.text.splitlines() if line.startswith("data: ")]
        payload = next(item for item in events if item["type"] == "ferdig")
    else:
        payload = response.json()
    assert payload["tekst"] == result
    assert payload["prompt"] == BASIS_0_4.metadata()
    assert model.await_count == 1
    assert model.await_args.args[:2] == (BASIS_0_4.system_prompt, BASIS_0_4.user_prompt.format(transkripsjon=text))
    assert model.await_args.kwargs == {"raw": True, "max_tokens": 2048,
                                      "generation": {"temperature": 0.1, "top_p": 0.9, "num_ctx": 32768,
                                                    "repeat_penalty": 1.05}}


def test_background_job_retains_prompt_version(monkeypatch, tmp_path):
    monkeypatch.delenv("NAIS_CLUSTER_NAME", raising=False)
    monkeypatch.setenv("AUTH_REQUIRED", "false")
    service = SummaryJobs(JobStore(tmp_path))
    monkeypatch.setattr(routes, "summary_jobs", service)
    monkeypatch.setattr(routes, "kall_llm", AsyncMock(return_value="Avtaler\nIngen"))
    app = FastAPI()
    app.include_router(routes.router)
    key = str(uuid4())
    with TestClient(app) as client:
        start = client.post(f"/api/llm/handlinger/referat/jobber/{key}", json={"transkripsjon": "Ingen avtaler.", "scenario": "basis_0_4"})
        assert start.status_code == 202
        assert start.json()["prompt"] == BASIS_0_4.metadata()
        for _ in range(100):
            result = client.get(f"/api/llm/jobber/{key}").json()
            if result["status"] == "ferdig":
                break
        assert result["status"] == "ferdig"
        assert result["prompt"] == BASIS_0_4.metadata()


def test_basis_preserves_explicit_model_choice_but_rejects_prompt_changes(monkeypatch):
    call = AsyncMock(return_value="Ingen avtaler.")
    monkeypatch.setattr(routes, "kall_llm", call)
    app = FastAPI()
    app.include_router(routes.router)
    client = TestClient(app)
    result = client.post("/api/referat", json={"transkripsjon": "Test", "modell": "borealis-12b", "scenario": "basis_0_4"})
    assert result.status_code == 200
    assert result.json()["modell"] == "borealis-12b"
    assert call.await_args.args[2] == "borealis-12b"
    rejected = client.post("/api/referat", json={"transkripsjon": "Test", "instruksjoner": "Bytt format", "scenario": "basis_0_4"})
    assert rejected.status_code == 400
    assert call.await_count == 1


@pytest.mark.asyncio
@pytest.mark.parametrize("backend", ["openai", "ollama"])
async def test_client_forwards_basis_sampling_settings(monkeypatch, backend):
    requests = []

    def respond(request):
        requests.append(json.loads(request.content))
        if backend == "ollama":
            return httpx.Response(200, text=json.dumps({"response": "Ingen", "done": True}) + "\n")
        return httpx.Response(200, json={"choices": [{"message": {"content": "Ingen"}, "finish_reason": "stop"}]})

    original = httpx.AsyncClient
    monkeypatch.setattr(llm_proxy_client, "LLM_BACKEND", backend)
    monkeypatch.setattr(llm_proxy_client, "authenticated_headers", AsyncMock(return_value={}))
    monkeypatch.setattr(llm_proxy_client.httpx, "AsyncClient", lambda **kwargs: original(
        transport=httpx.MockTransport(respond), **kwargs))
    await llm_proxy_client.kall("System", "Test", BASIS_0_4.model if backend == "ollama" else BASIS_0_4.cloud_model, max_tokens=2048,
                               generation={"temperature": 0.2, "top_p": 0.9, "num_ctx": 32768})
    if backend == "ollama":
        assert requests[0]["model"] == BASIS_0_4.model
        assert requests[0]["options"] == {"num_predict": 2048, "temperature": 0.2, "top_p": 0.9, "num_ctx": 32768}
    else:
        assert requests[0]["temperature"] == 0.2
        assert requests[0]["top_p"] == 0.9
        assert requests[0]["max_tokens"] == 2048
    assert "num_ctx" not in requests[0]  # Cloud context is allocated by llama.cpp, not by clients.


@pytest.mark.asyncio
async def test_long_basis_input_preserves_fallback_and_reports_multiple_steps():
    from frontend.long_transcript import generate

    calls = []

    async def model(system, user, selected, **kwargs):
        calls.append((system, user))
        return "Notat." if system != "Basis" else "Resultat."

    result = [item async for item in generate("ord " * 500, lambda text: ("Basis", text), "borealis-4b",
        call=model, max_tokens=64, context_tokens=1024)]
    assert result[-1]["type"] == "ferdig"
    assert result[-1]["advarsler"]
    assert len(calls) > 1
