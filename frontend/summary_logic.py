"""Request-to-prompt rules, error mapping and wire formats for the summary API, without any I/O.

Kept free of model calls and job storage so the same rules can be ported and checked in isolation.
"""

import hashlib
import json

import httpx
from fastapi import HTTPException

from frontend.long_transcript import TranscriptProcessingError
from shared.services.llm_proxy_client import LlmForesporsel, ModelResponseError, er_kontekstfeil
from worker.prompts import hent_referat_scenario, normaliser_til_bokmal
from worker.prompts.handlinger import LlmHandling
from worker.prompts.versions import load_texts

_PROMPTS = load_texts("meeting_fragments_0_1")


def request_fingerprint(handling: LlmHandling, foresporsel: LlmForesporsel) -> str:
    """Identifies a job request; overrides are left out when absent so older fingerprints stay valid."""
    fingerprint_input = foresporsel.model_dump()
    if foresporsel.overrides is None:
        fingerprint_input.pop("overrides")
    return hashlib.sha256(json.dumps(
        [handling.id, fingerprint_input], sort_keys=True, ensure_ascii=False,
    ).encode()).hexdigest()


def sse(data: dict) -> str:
    return f"data: {json.dumps(data, ensure_ascii=False)}\n\n"


def _bygg_prompt(handling: LlmHandling, transkripsjon: str) -> str:
    tekst = normaliser_til_bokmal(transkripsjon) if handling.normaliser_input else transkripsjon
    return handling.bygg_bruker_prompt(tekst)


def _bygg_referat_prompt(foresporsel: LlmForesporsel, *, rullerende: bool = False) -> tuple[str, str, str]:
    scenario = hent_referat_scenario(foresporsel.scenario)
    if scenario is None:
        raise HTTPException(status_code=400, detail=f"Ukjent referat-scenario: {foresporsel.scenario}")
    tekst = foresporsel.transkripsjon
    if scenario.profile:
        if foresporsel.instruksjoner:
            raise HTTPException(400, "Versjonerte prompter kan ikke endres med egne instruksjoner")
        if foresporsel.overrides and foresporsel.overrides.system_prompt is not None:
            return (foresporsel.overrides.system_prompt,
                    foresporsel.overrides.user_prompt.replace("{transkripsjon}", tekst), scenario.id)
        return scenario.system_prompt, scenario.bygg_bruker_prompt(tekst), scenario.id
    if scenario.id == "egendefinert":
        instruksjoner = (foresporsel.instruksjoner or "").strip()
        if not instruksjoner:
            raise HTTPException(status_code=400, detail="Egne referat-instruksjoner mangler")
        system_prompt = scenario.system_prompt + (
            _PROMPTS["CUSTOM_SYSTEM_SUFFIX"]
        )
        bruker_prompt = (
            _PROMPTS["CUSTOM_USER_TEMPLATE"].format(instruksjoner=instruksjoner, transkripsjon=tekst)
        )
        if rullerende:
            bruker_prompt += (
                _PROMPTS["LIVE_SUFFIX"]
            )
        return system_prompt, bruker_prompt, scenario.id
    if foresporsel.instruksjoner:
        raise HTTPException(status_code=400, detail="Egne instruksjoner krever egendefinert referat-mal")
    if rullerende:
        bruker_prompt = scenario.bygg_bruker_prompt(tekst) + (
            _PROMPTS["LIVE_SUFFIX"]
        )
        return scenario.system_prompt, bruker_prompt, scenario.id
    return scenario.system_prompt, scenario.bygg_bruker_prompt(tekst), scenario.id


def _er_modell_utilgjengelig(exc: httpx.HTTPStatusError) -> bool:
    status = exc.response.status_code
    if status in {404, 429, 503}:
        return True

    tekst = exc.response.text.lower()
    return "no deployments available" in tekst or "does not exist" in tekst


def _er_tekst_for_lang(exc: httpx.HTTPStatusError) -> bool:
    return er_kontekstfeil(exc)


_TEKST_FOR_LANG = (
    "Modellens tekstgrense avviker fra oppsettet. Automatisk oppdeling lyktes ikke."
)


def _http_error_for_llm(exc: httpx.HTTPStatusError) -> HTTPException:
    if _er_tekst_for_lang(exc):
        return HTTPException(status_code=502, detail=_TEKST_FOR_LANG)
    if _er_modell_utilgjengelig(exc):
        return HTTPException(status_code=503, detail="AI-modellen er ikke tilgjengelig nå")
    return HTTPException(status_code=502, detail=f"AI-proxy svarte med feil: {exc.response.status_code}")


def _sse_melding_for_llm(exc: httpx.HTTPStatusError) -> str:
    if _er_tekst_for_lang(exc):
        return _TEKST_FOR_LANG
    if _er_modell_utilgjengelig(exc):
        return "AI-modellen er ikke tilgjengelig nå"
    return f"AI-proxy svarte med feil: {exc.response.status_code}"


def _bygg_handling_prompt(handling: LlmHandling, foresporsel: LlmForesporsel) -> tuple[str, str, str | None]:
    if foresporsel.overrides:
        scenario = hent_referat_scenario(foresporsel.scenario)
        if handling.id not in {"referat", "rullerende_referat"} or not scenario or not scenario.profile:
            raise HTTPException(400, "Avanserte innstillinger krever en versjonert tekstmal")
    if handling.id in {"referat", "rullerende_referat"}:
        return _bygg_referat_prompt(foresporsel, rullerende=handling.id == "rullerende_referat")
    if handling.id == "sammendrag":
        return handling.system_prompt, handling.bygg_bruker_prompt(foresporsel.transkripsjon), None
    return handling.system_prompt, _bygg_prompt(handling, foresporsel.transkripsjon), None


def _svargrense(handling: LlmHandling, foresporsel: LlmForesporsel) -> int | None:
    if handling.id in {"referat", "rullerende_referat"}:
        scenario = hent_referat_scenario(foresporsel.scenario)
        return scenario.max_tokens if scenario else None
    return None


def _prompt_metadata(handling, foresporsel):
    if handling.id in {"referat", "rullerende_referat"}:
        scenario = hent_referat_scenario(foresporsel.scenario)
        if scenario and scenario.profile:
            metadata = scenario.profile.metadata()
            if foresporsel.overrides:
                options = foresporsel.overrides
                system, user, _ = _bygg_handling_prompt(handling, foresporsel.model_copy(update={"transkripsjon": ""}))
                metadata = {**metadata, "title": "Egendefinert · " + scenario.profile.title, "custom": True,
                            "definition_sha256": hashlib.sha256((system + "\0" + user).encode()).hexdigest()}
                metadata["parameters"] = {
                    "temperature": options.temperature if options.temperature is not None else scenario.profile.temperature,
                    "top_p": options.top_p if options.top_p is not None else scenario.profile.top_p,
                    "max_tokens": options.max_tokens if options.max_tokens is not None else scenario.profile.max_tokens,
                    "context_tokens": scenario.profile.num_ctx,
                }
                repeat = options.repeat_penalty if options.repeat_penalty is not None else scenario.profile.repeat_penalty
                if repeat is not None:
                    metadata["parameters"]["repeat_penalty"] = repeat
            return {"prompt": metadata}
    return {}


def _job_error(exc: Exception) -> str:
    if isinstance(exc, httpx.HTTPStatusError):
        return _sse_melding_for_llm(exc)
    if isinstance(exc, httpx.TimeoutException):
        return "Modellen brukte for lang tid. Prøv igjen."
    if isinstance(exc, httpx.RequestError):
        return "Kan ikke nå AI-proxyen. Prøv igjen."
    if isinstance(exc, (TranscriptProcessingError, ModelResponseError)):
        return str(exc)
    return "Genereringen feilet. Prøv igjen."
