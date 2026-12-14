from functools import partial
from uuid import UUID

import httpx
from fastapi import APIRouter, Header, HTTPException, Request, Response
from fastapi.responses import StreamingResponse
from shared.diagnostics import event, failure, meeting_id

from frontend.identity import authentication_required, owner_id
from frontend.long_transcript import TranscriptProcessingError, generate, with_heartbeats
from frontend.compact_summary import generate as generate_grounded
from frontend.summary_jobs import SummaryJobs
from shared.core.runtime import job_store
from shared.core.settings import LLM_MODELL
from shared.services.jobs import JobStore
from shared.services.llm_proxy_client import (
    LlmForesporsel,
    LlmStatus,
    ModelResponseError,
    hent_status as hent_llm_status,
    kall as kall_llm,
    count_tokens as count_llm_tokens,
    stream_tokens as stream_llm_tokens,
)
from worker.prompts import (
    beregn_llm_estimat as beregn_llm_estimat_base,
    hent_handling,
    hent_referat_scenario,
    list_handlinger,
    list_referat_scenarier,
    normaliser_til_bokmal,
)
from worker.prompts.handlinger import LlmHandling

from frontend.summary_logic import (  # noqa: E402
    sse,
    _bygg_prompt,
    _bygg_referat_prompt,
    _er_modell_utilgjengelig,
    _er_tekst_for_lang,
    _TEKST_FOR_LANG,
    _http_error_for_llm,
    _sse_melding_for_llm,
    _bygg_handling_prompt,
    _svargrense,
    _prompt_metadata,
    _job_error,
    request_fingerprint,
)

router = APIRouter(prefix="/api")
summary_jobs = SummaryJobs(JobStore(job_store.work_dir / "summaries"))


def beregn_llm_estimat(modell: str | None, transkripsjon: str) -> int:
    return beregn_llm_estimat_base(modell, transkripsjon, fallback=LLM_MODELL)


def _hent_eller_404(handling_id: str) -> LlmHandling:
    handling = hent_handling(handling_id)
    if handling is None:
        raise HTTPException(status_code=404, detail=f"Ukjent LLM-handling: {handling_id}")
    return handling


async def _kjor_handling(handling_id: str, foresporsel: LlmForesporsel):
    if not foresporsel.transkripsjon.strip():
        raise HTTPException(status_code=400, detail="Transkripsjon mangler")
    handling = _hent_eller_404(handling_id)
    scenario_id = None
    warnings = []
    try:
        _system, _bruker, scenario_id = _bygg_handling_prompt(handling, foresporsel)
        async for event in _handling_events(handling, foresporsel):
            if event["type"] == "ferdig":
                tekst = event["tekst"]
                warnings = event.get("advarsler", [])
        if handling.normaliser_output and not _prompt_metadata(handling, foresporsel):
            tekst = normaliser_til_bokmal(tekst)
    except httpx.ConnectError:
        raise HTTPException(status_code=503, detail="Kan ikke nå AI-proxyen")
    except httpx.HTTPStatusError as e:
        raise _http_error_for_llm(e)
    except (TranscriptProcessingError, ModelResponseError) as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    except HTTPException:
        raise
    except Exception as exc:
        failure("llm.action_failed", exc)
        raise HTTPException(status_code=500, detail=f"Feil ved generering av {handling.tittel}") from exc
    svar = {"tekst": tekst, "modell": foresporsel.modell or LLM_MODELL, "handling": handling.id}
    svar.update(_prompt_metadata(handling, foresporsel))
    if warnings:
        svar["advarsler"] = warnings
    if scenario_id:
        svar["scenario"] = scenario_id
    return svar


def _handling_events(handling, foresporsel, *, stream=None):
    scenario = hent_referat_scenario(foresporsel.scenario) if handling.id in {"referat", "rullerende_referat"} else None
    if scenario and scenario.profile:
        profile = scenario.profile
        options = foresporsel.overrides
        generation = {"temperature": profile.temperature, "top_p": profile.top_p, "num_ctx": profile.num_ctx}
        if profile.repeat_penalty is not None:
            generation["repeat_penalty"] = profile.repeat_penalty
        if options:
            generation.update(options.model_dump(include={"temperature", "top_p", "repeat_penalty"}, exclude_none=True))
        return generate(
            foresporsel.transkripsjon,
            lambda text: _bygg_handling_prompt(handling, foresporsel.model_copy(update={"transkripsjon": text}))[:2],
            foresporsel.modell, call=partial(kall_llm, raw=True, generation=generation),
            max_tokens=options.max_tokens if options and options.max_tokens is not None else profile.max_tokens,
            context_tokens=profile.num_ctx, count=count_llm_tokens,
        )
    grounded = handling.id in {"referat", "rullerende_referat", "sammendrag"}
    engine = generate_grounded if grounded else generate
    options = {"comprehensive": handling.id != "sammendrag"} if grounded else {"stream": stream}
    return engine(
        foresporsel.transkripsjon,
        lambda text: _bygg_handling_prompt(handling, foresporsel.model_copy(update={"transkripsjon": text}))[:2],
        foresporsel.modell, call=kall_llm, count=count_llm_tokens,
        max_tokens=_svargrense(handling, foresporsel), **options,
    )


def _job_owner(request: Request) -> str:
    owner = owner_id(getattr(request.state, "user", None), auth_required=authentication_required())
    if owner is None:
        raise HTTPException(401, "Innlogging kreves")
    return owner


@router.post("/llm/handlinger/{handling_id}/jobber/{jobb_id}", status_code=202)
async def start_llm_job(handling_id: str, jobb_id: UUID, foresporsel: LlmForesporsel, request: Request, response: Response,
                        x_meeting_id: UUID | None = Header(default=None)):
    response.headers["Cache-Control"] = "no-store"
    if not foresporsel.transkripsjon.strip():
        raise HTTPException(400, "Transkripsjon mangler")
    handling = _hent_eller_404(handling_id)
    _system, _user, scenario = _bygg_handling_prompt(handling, foresporsel)
    fingerprint = request_fingerprint(handling, foresporsel)

    async def run():
        event("llm.summary_context", job_id=str(jobb_id), model=foresporsel.modell or LLM_MODELL,
              scenario=scenario)
        async for result in _handling_events(handling, foresporsel):
            if result["type"] == "ferdig" and handling.normaliser_output and not _prompt_metadata(handling, foresporsel):
                result["tekst"] = normaliser_til_bokmal(result["tekst"])
            yield result

    # The queued task inherits the meeting ID without changing request fingerprints.
    token = meeting_id.set(str(x_meeting_id) if x_meeting_id else None)
    try:
        return summary_jobs.submit(str(jobb_id), _job_owner(request), fingerprint, {
            "modell": foresporsel.modell or LLM_MODELL, "handling": handling.id, "scenario": scenario,
            **_prompt_metadata(handling, foresporsel),
        }, run, _job_error)
    finally:
        meeting_id.reset(token)


@router.get("/llm/jobber/{jobb_id}")
async def llm_job_status(jobb_id: UUID, request: Request, response: Response):
    response.headers["Cache-Control"] = "no-store"
    return summary_jobs.status(str(jobb_id), _job_owner(request))


def _stream_handling(handling_id: str, foresporsel: LlmForesporsel):
    if not foresporsel.transkripsjon.strip():
        raise HTTPException(status_code=400, detail="Transkripsjon mangler")

    handling = _hent_eller_404(handling_id)
    scenario_id = None
    estimat = beregn_llm_estimat(foresporsel.modell, foresporsel.transkripsjon)
    valgt_modell = foresporsel.modell or LLM_MODELL
    _system, _bruker, scenario_id = _bygg_handling_prompt(handling, foresporsel)

    async def generator():
        yield sse({
            "type": "start",
            "estimert_sek": estimat,
            "modell": valgt_modell,
            "handling": handling.id,
            "scenario": scenario_id,
            **_prompt_metadata(handling, foresporsel),
        })
        try:
            events = _handling_events(handling, foresporsel, stream=stream_llm_tokens)
            async for event in with_heartbeats(events):
                if event is None:
                    yield ": keepalive\n\n"
                else:
                    if event["type"] == "ferdig":
                        if handling.normaliser_output and not _prompt_metadata(handling, foresporsel):
                            event["tekst"] = normaliser_til_bokmal(event["tekst"])
                        event.update(modell=valgt_modell, handling=handling.id, scenario=scenario_id)
                        event.update(_prompt_metadata(handling, foresporsel))
                    yield sse(event)
        except httpx.ConnectError:
            yield sse({"type": "feil", "melding": "Kan ikke nå AI-proxyen"})
        except httpx.HTTPStatusError as e:
            yield sse({"type": "feil", "melding": _sse_melding_for_llm(e)})
        except (TranscriptProcessingError, ModelResponseError) as exc:
            yield sse({"type": "feil", "melding": str(exc)})
        except Exception as exc:
            failure("llm.stream_failed", exc)
            yield sse({"type": "feil", "melding": f"Feil ved generering av {handling.tittel}"})

    return StreamingResponse(
        generator(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


@router.get("/llm/handlinger")
async def hent_llm_handlinger():
    """Lister faste LLM-handlinger som kan kjøres fra frontend/API."""
    return {"handlinger": list_handlinger()}


@router.get("/llm/referat-scenarier")
async def hent_referat_scenarier():
    """Lister faste referat-scenarier som velger serverdefinerte prompts."""
    return {"scenarier": list_referat_scenarier()}


@router.get("/llm/prompt-definitions/{scenario_id}")
async def prompt_definition(scenario_id: str, response: Response):
    response.headers["Cache-Control"] = "no-store"
    scenario = hent_referat_scenario(scenario_id)
    if not scenario or not scenario.profile:
        raise HTTPException(404, "Denne malen har ikke et avansert redigeringsoppsett")
    profile = scenario.profile
    return {"prompt": profile.metadata(), "system_prompt": profile.system_prompt,
            "user_prompt": profile.user_prompt, "temperature": profile.temperature, "top_p": profile.top_p,
            "max_tokens": profile.max_tokens, "context_tokens": profile.num_ctx,
            **({"repeat_penalty": profile.repeat_penalty} if profile.repeat_penalty is not None else {})}


@router.get("/llm/status", response_model=LlmStatus)
async def llm_status():
    """Sjekker om modell-API-et kan nås og hvilke modeller gatewayen eksponerer."""
    try:
        return await hent_llm_status()
    except httpx.ConnectError as exc:
        raise HTTPException(status_code=503, detail="Kan ikke nå AI-proxyen") from exc
    except httpx.HTTPStatusError as exc:
        raise _http_error_for_llm(exc)


@router.post("/llm/handlinger/{handling_id}")
async def kjor_llm_handling(handling_id: str, foresporsel: LlmForesporsel):
    """Kjører en fast, serverdefinert LLM-handling."""
    return await _kjor_handling(handling_id, foresporsel)


@router.post("/llm/handlinger/{handling_id}/stream")
async def stream_llm_handling(handling_id: str, foresporsel: LlmForesporsel):
    """Streaming SSE-versjon av en fast, serverdefinert LLM-handling."""
    return _stream_handling(handling_id, foresporsel)


@router.post("/sammendrag")
async def lag_sammendrag(foresporsel: LlmForesporsel):
    """Genererer et løpende sammendrag av transkripsjon hittil."""
    return await _kjor_handling("sammendrag", foresporsel)


@router.post("/referat")
async def lag_referat(foresporsel: LlmForesporsel):
    """Genererer et fullt møtereferat fra transkripsjon."""
    return await _kjor_handling("referat", foresporsel)


@router.post("/referat/stream")
async def lag_referat_stream(foresporsel: LlmForesporsel):
    """Streaming SSE-versjon av /referat."""
    return _stream_handling("referat", foresporsel)


@router.post("/sammendrag/stream")
async def lag_sammendrag_stream(foresporsel: LlmForesporsel):
    """Streaming SSE-versjon av /sammendrag."""
    return _stream_handling("sammendrag", foresporsel)


@router.post("/referat/rullerende/stream")
async def lag_rullerende_referat_stream(foresporsel: LlmForesporsel):
    """Rullerende utkast-referat for pågående møte (sanntid-modus)."""
    return _stream_handling("rullerende_referat", foresporsel)
