"""Replay recorded model conversations so a port can be checked against the same prompts and answers.

A fixture holds the ordered requests the engine sent and the replies it got. `Replay` fails
on the first request that differs, so changes to prompt wording, ordering or options show up.
"""

import json
from pathlib import Path

GOLDEN = Path(__file__).parent

# Route-level fixtures: (action, request body without the transcript).
ROUTE_CASES = {
    "route_referat_basis": ("referat", {"scenario": "basis_0_4", "overrides": {
        "temperature": 0.4, "repeat_penalty": 1.1, "max_tokens": 300}}),
    "route_rullerende_egendefinert": ("rullerende_referat", {
        "scenario": "egendefinert", "instruksjoner": "Skriv kort og bruk overskrifter."}),
    "route_avtaler": ("avtaler", {}),
}


class Recorder:
    """Wraps a model call and keeps every exchange, for use when recording fixtures."""

    def __init__(self, call):
        self.call, self.exchanges = call, []

    async def __call__(self, system, user, model=None, **options):
        reply = await self.call(system, user, model, **options)
        self.exchanges.append({"system": system, "user": user, "model": model, "options": options, "reply": reply})
        return reply


class Replay:
    def __init__(self, exchanges):
        self.exchanges, self.position = exchanges, 0

    async def __call__(self, system, user, model=None, **options):
        assert self.position < len(self.exchanges), "The engine made more model calls than were recorded"
        expected = self.exchanges[self.position]
        actual = {"system": system, "user": user, "model": model, "options": options}
        assert actual == {key: expected[key] for key in actual}, f"Model call {self.position} differs from the recording"
        self.position += 1
        return expected["reply"]

    def finished(self):
        assert self.position == len(self.exchanges), "The engine made fewer model calls than were recorded"


async def count_by_length(system, user, model):
    """Deterministic token counter so chunking does not depend on a running model."""
    return (len(system) + len(user)) // 4


def load(name):
    return json.loads((GOLDEN / f"{name}.json").read_text())


def save(name, data):
    (GOLDEN / f"{name}.json").write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n")
