#!/usr/bin/env python3
"""Write the API's OpenAPI document to contract/openapi.json (use --check to verify it is current)."""
import argparse
import json
import os
import sys
from pathlib import Path

os.environ.setdefault("AUTH_REQUIRED", "false")
ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
TARGET = ROOT / "contract" / "openapi.json"


def render() -> str:
    from frontend.app import create_app

    return json.dumps(create_app().openapi(), indent=2, sort_keys=True, ensure_ascii=False) + "\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    text = render()
    if args.check:
        sys.exit(0 if TARGET.read_text() == text else "contract/openapi.json is out of date; run scripts/export-openapi.py")
    TARGET.write_text(text)
