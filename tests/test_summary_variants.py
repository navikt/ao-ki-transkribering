import json
from unittest.mock import AsyncMock

from fastapi import FastAPI
from fastapi.testclient import TestClient
import pytest

from frontend.routes import referat as routes
from worker.prompts.handlinger import REFERAT_SCENARIER, STANDARD_REFERAT_SCENARIO, list_referat_scenarier
from worker.prompts.versions import BASIS_0_4, GENERELL_0_4, UTFYLLENDE_0_4

CURRENT = [BASIS_0_4, UTFYLLENDE_0_4, GENERELL_0_4]


def test_only_current_templates_and_custom_are_listed():
    choices = list_referat_scenarier()
    assert [item["id"] for item in choices] == ["basis_0_4", "utfyllende_0_4", "generell_0_4", "egendefinert"]
    assert [item["id"] for item in choices if item["standard"]] == [STANDARD_REFERAT_SCENARIO] == ["basis_0_4"]
    assert [item["id"] for item in choices if item["current"]] == [profile.id for profile in CURRENT]
    assert REFERAT_SCENARIER["generell_0_4"].tittel == "Generell 0.4"
    assert GENERELL_0_4.based_on == "utfyllende_0_4"
    assert (GENERELL_0_4.max_tokens, GENERELL_0_4.model, GENERELL_0_4.temperature, GENERELL_0_4.top_p,
            GENERELL_0_4.repeat_penalty, GENERELL_0_4.num_ctx) == (
        3072, UTFYLLENDE_0_4.model, UTFYLLENDE_0_4.temperature, UTFYLLENDE_0_4.top_p,
        UTFYLLENDE_0_4.repeat_penalty, UTFYLLENDE_0_4.num_ctx)


def test_generell_prompts_carry_no_nav_context():
    import re

    text = GENERELL_0_4.system_prompt + GENERELL_0_4.user_prompt
    assert not re.search(r"\b(veileder\w*|nav|bruker\w*|sosialhjelp\w*)\b", text, re.IGNORECASE)
    for heading in ("Formålet med møtet", "Hovedpunkter", "Avtaler og neste steg", "Åpne spørsmål"):
        assert heading in GENERELL_0_4.user_prompt


@pytest.mark.parametrize("scenario", ["veiledermote", "generelt_mote", "samarbeidsmote", "basis_0_3", "minimalt_sammendrag"])
def test_removed_templates_are_rejected(monkeypatch, scenario):
    call = AsyncMock()
    monkeypatch.setattr(routes, "kall_llm", call)
    app = FastAPI()
    app.include_router(routes.router)
    response = TestClient(app).post("/api/referat", json={"transkripsjon": "Test", "scenario": scenario})
    assert response.status_code == 400
    assert call.await_count == 0


@pytest.mark.parametrize("profile", CURRENT, ids=lambda item: item.id)
@pytest.mark.parametrize("endpoint", ["/api/referat", "/api/referat/stream", "/api/referat/rullerende/stream"])
def test_templates_report_metadata_and_use_one_generation(monkeypatch, profile, endpoint):
    text = "Deltaker A: Vi har ikke avtalt noe tiltak."
    call = AsyncMock(return_value="Avtaler\nIngen")
    monkeypatch.setattr(routes, "kall_llm", call)
    monkeypatch.setattr(routes, "count_llm_tokens", AsyncMock(return_value=100))
    app = FastAPI()
    app.include_router(routes.router)
    response = TestClient(app).post(endpoint, json={"transkripsjon": text, "scenario": profile.id})
    assert response.status_code == 200
    if endpoint.endswith("stream"):
        data = next(json.loads(line[6:]) for line in response.text.splitlines()
                    if line.startswith("data: ") and json.loads(line[6:])["type"] == "ferdig")
    else:
        data = response.json()
    assert data["prompt"] == profile.metadata()
    assert call.await_count == 1
    assert call.await_args.args[:2] == (profile.system_prompt, profile.user_prompt.format(transkripsjon=text))


@pytest.mark.parametrize("profile", CURRENT, ids=lambda item: item.id)
def test_versioned_templates_reject_custom_instructions(monkeypatch, profile):
    call = AsyncMock()
    monkeypatch.setattr(routes, "kall_llm", call)
    app = FastAPI()
    app.include_router(routes.router)
    result = TestClient(app).post("/api/referat", json={"transkripsjon": "Test", "scenario": profile.id,
                                                    "instruksjoner": "Endre prompten"})
    assert result.status_code == 400
    assert call.await_count == 0
