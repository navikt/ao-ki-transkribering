"""Versioned prompts use their exact text and generation parameters."""

import json
from unittest.mock import AsyncMock

from fastapi import FastAPI
from fastapi.testclient import TestClient
import httpx
import pytest

from frontend.routes import referat as routes
from shared.services import llm_proxy_client
from worker.prompts.versions import CURRENT_PROMPTS


@pytest.mark.parametrize("profile", CURRENT_PROMPTS, ids=lambda p: p.id)
@pytest.mark.parametrize("endpoint", ["/api/referat", "/api/referat/stream", "/api/referat/rullerende/stream"])
def test_generation_uses_exact_prompt_settings_and_explicit_model(monkeypatch, profile, endpoint):
    call = AsyncMock(return_value="Avtaler\nIngen")
    monkeypatch.setattr(routes, "kall_llm", call)
    app = FastAPI()
    app.include_router(routes.router)
    client = TestClient(app)
    response = client.post(endpoint, json={"transkripsjon": "Kilde", "scenario": profile.id, "modell": "borealis-4b"})
    assert response.status_code == 200
    assert call.await_count == 1
    assert call.await_args.args == (profile.system_prompt, profile.user_prompt.format(transkripsjon="Kilde"), "borealis-4b")
    assert call.await_args.kwargs == {"raw": True, "max_tokens": profile.max_tokens, "generation": {
        "temperature": profile.temperature, "top_p": profile.top_p, "num_ctx": profile.num_ctx, "repeat_penalty": profile.repeat_penalty}}
    definition = client.get("/api/llm/prompt-definitions/" + profile.id).json()
    assert definition["repeat_penalty"] == profile.repeat_penalty
    assert definition["prompt"] == profile.metadata()


@pytest.mark.asyncio
@pytest.mark.parametrize("backend", ["openai", "ollama"])
async def test_repeat_penalty_reaches_provider_without_changing_old_payloads(monkeypatch, backend):
    requests = []

    def respond(request):
        requests.append(json.loads(request.content))
        if backend == "ollama":
            return httpx.Response(200, text=json.dumps({"response": "Svar", "done": True}) + "\n")
        return httpx.Response(200, json={"choices": [{"message": {"content": "Svar"}, "finish_reason": "stop"}]})

    original = httpx.AsyncClient
    monkeypatch.setattr(llm_proxy_client, "LLM_BACKEND", backend)
    monkeypatch.setattr(llm_proxy_client, "authenticated_headers", AsyncMock(return_value={}))
    monkeypatch.setattr(llm_proxy_client.httpx, "AsyncClient", lambda **kwargs: original(
        transport=httpx.MockTransport(respond), **kwargs))
    for generation in [{"temperature": 0.2, "repeat_penalty": 1.2}, {"temperature": 0.2}]:
        await llm_proxy_client.kall("System", "Source", "borealis-12b", generation=generation)
    if backend == "ollama":
        assert requests[0]["options"]["repeat_penalty"] == 1.2
        assert "repeat_penalty" not in requests[1]["options"]
    else:
        assert requests[0]["extra_body"] == {"repeat_penalty": 1.2}
        assert "extra_body" not in requests[1]
