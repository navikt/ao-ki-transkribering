"""Black-box contract tests that replay the calls the web app makes.

They run against the API at CONTRACT_BASE_URL and are skipped without it.
scripts/contract-kotlin.sh starts the Kotlin API with fake_model_api.py as its model
backend: transcription answers "Hei verden." in one segment and the LLM answers "Referat."
"""

import os
from types import SimpleNamespace

import httpx
import pytest

BASE_URL = os.getenv("CONTRACT_BASE_URL")
SEGMENT = {"start": 0.0, "slutt": 1.5, "tekst": "Hei verden.", "taler": "SPEAKER_00"}


class Api(SimpleNamespace):
    client: httpx.Client


@pytest.fixture
def api():
    if not BASE_URL:
        pytest.skip("CONTRACT_BASE_URL is not set; run scripts/contract-kotlin.sh")
    with httpx.Client(base_url=BASE_URL, timeout=30) as client:
        yield Api(client=client)
