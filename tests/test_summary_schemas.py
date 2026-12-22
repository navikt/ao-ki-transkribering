"""The Kotlin API embeds the response schemas as JSON; they must equal the Pydantic models, key order included."""

import json
from pathlib import Path

import pytest

from frontend.compact_summary import CompactReview
from frontend.grounded_summary import EvidenceBatch

RESOURCES = Path(__file__).resolve().parents[1] / "api" / "src" / "main" / "resources" / "summary"


@pytest.mark.parametrize("model", [EvidenceBatch, CompactReview])
def test_kotlin_schema_resource_matches_pydantic(model):
    stored = json.loads((RESOURCES / f"{model.__name__}.json").read_text())
    expected = model.model_json_schema()
    assert json.dumps(stored, ensure_ascii=False) == json.dumps(expected, ensure_ascii=False)
