import importlib.util
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def _exporter():
    spec = importlib.util.spec_from_file_location("export_openapi", ROOT / "scripts" / "export-openapi.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_checked_in_openapi_matches_the_app():
    exporter = _exporter()
    assert (ROOT / "contract" / "openapi.json").read_text() == exporter.render()


def test_every_route_outside_openapi_is_in_the_protocol_document():
    doc = (ROOT / "contract" / "PROTOCOLS.md").read_text()
    paths = json.loads((ROOT / "contract" / "openapi.json").read_text())["paths"]
    streams = [path for path in paths if path.endswith("/stream")]
    assert streams
    for path in [*streams, "/api/ws/sanntid", "/isAlive", "/isReady", "/api/recordings/{key}/chunks/{sequence}"]:
        assert path.removeprefix("/api") in doc or path in doc
