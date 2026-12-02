from fastapi import APIRouter

from shared.core.settings import LLM_BACKEND, LLM_MODELL, TRANSKRIPSJON_BACKEND, TRANSKRIPSJON_MODELL
from shared.services.model_selection import summary_models, transcription_models

router = APIRouter(prefix="/api")

MODEL_LABELS = {
    "nordlyd-qwen06b-preview": "Nordlyd Qwen 0.6B (preview)",
    "nb-whisper-large": "NB-Whisper Large",
    "nb-whisper-small": "NB-Whisper Small",
    "borealis-12b": "Borealis 12B",
    "borealis-4b": "Borealis 4B",
}


def _choices(models: list[str]) -> dict:
    return {
        "models": [{"id": model, "label": MODEL_LABELS.get(model, model)} for model in models],
        "default": models[0] if models else None,
        "locked": len(models) < 2,
    }


@router.get("/config")
def hent_konfigurasjon():
    return {
        "transcription": _choices(transcription_models(TRANSKRIPSJON_BACKEND, TRANSKRIPSJON_MODELL)),
        "summary": _choices(summary_models(LLM_BACKEND, LLM_MODELL)),
    }
