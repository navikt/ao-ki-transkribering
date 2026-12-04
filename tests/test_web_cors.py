from fastapi.testclient import TestClient

from frontend.app import create_app

ORIGIN = "https://web.example.test"


def preflight(client, origin):
    return client.options(
        "/api/config",
        headers={"Origin": origin, "Access-Control-Request-Method": "GET"},
    )


def test_preflight_allowed_for_configured_origin(monkeypatch):
    monkeypatch.setenv("WEB_ALLOWED_ORIGINS", f"{ORIGIN}/, https://other.example.test")
    response = preflight(TestClient(create_app()), ORIGIN)
    assert response.status_code == 200
    assert response.headers["access-control-allow-origin"] == ORIGIN
    assert response.headers["access-control-allow-credentials"] == "true"


def test_preflight_rejected_for_unlisted_origin(monkeypatch):
    monkeypatch.setenv("WEB_ALLOWED_ORIGINS", ORIGIN)
    response = preflight(TestClient(create_app()), "https://evil.example.test")
    assert "access-control-allow-origin" not in response.headers


def test_no_cors_without_configuration(monkeypatch):
    monkeypatch.delenv("WEB_ALLOWED_ORIGINS", raising=False)
    response = preflight(TestClient(create_app()), ORIGIN)
    assert "access-control-allow-origin" not in response.headers
