from importlib import import_module

from fastapi.testclient import TestClient
import pytest

frontend_app = import_module("frontend.app")
config = import_module("frontend.routes.config")


def _client(monkeypatch, local, model="nb-whisper-large"):
    monkeypatch.delenv("NAIS_CLUSTER_NAME", raising=False)
    monkeypatch.setenv("AUTH_REQUIRED", "false")
    monkeypatch.setattr(config, "TRANSKRIPSJON_BACKEND", "local" if local else "remote")
    monkeypatch.setattr(config, "TRANSKRIPSJON_MODELL", model)
    monkeypatch.setattr(config, "LLM_BACKEND", "ollama" if local else "openai")
    monkeypatch.setattr(config, "LLM_MODELL", "borealis-12b")
    return TestClient(frontend_app.create_app())


@pytest.mark.parametrize("local", [False, True])
def test_config_lists_selectable_models(monkeypatch, local):
    body = _client(monkeypatch, local).get("/api/config").json()
    for name, count in (("transcription", 3), ("summary", 2)):
        choices = body[name]
        assert len(choices["models"]) == (1 if local else count)
        assert choices["locked"] == local
        assert choices["default"] == choices["models"][0]["id"]
        assert all(model["label"] for model in choices["models"])


def test_index_is_static_and_assets_revalidate(monkeypatch):
    client = _client(monkeypatch, local=False)
    response = client.get("/")
    assert response.status_code == 200
    assert "$" not in response.text.replace("${", "").replace("$(", "")
    assert response.headers["cache-control"] == "no-cache"
    asset = client.get("/static/app.js")
    assert asset.status_code == 200
    assert asset.headers["cache-control"] == "no-cache"
    assert asset.headers["etag"]
