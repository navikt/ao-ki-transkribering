"""Compatibility exports; prompt wording lives in the versioned TOML files."""

from worker.prompts.versions import load_definition, load_texts

SYSTEM_GENERELT_MOTE = load_texts("meeting_fragments_0_1")["EGENDEFINERT_SYSTEM"]

SYSTEM_SAMMENDRAG = load_definition("sammendrag_0_1")["system_prompt"]

BRUKER_SAMMENDRAG = load_definition("sammendrag_0_1")["user_prompt"]

SYSTEM_RULLERENDE = load_definition("rullerende_referat_0_1")["system_prompt"]

BRUKER_RULLERENDE = load_definition("rullerende_referat_0_1")["user_prompt"]
