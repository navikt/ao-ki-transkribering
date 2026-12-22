import os

os.environ["HF_HUB_OFFLINE"] = os.getenv("HF_HUB_OFFLINE", "1")

LOKAL_ASR_BACKEND = os.getenv("LOKAL_ASR_BACKEND", "whisper").lower()
if LOKAL_ASR_BACKEND not in {"whisper", "nemotron"}:
    raise ValueError("LOKAL_ASR_BACKEND must be whisper or nemotron")
NEMOTRON_MODELL = os.getenv("NEMOTRON_MODELL", "nvidia/nemotron-3.5-asr-streaming-0.6b")
MODELL_ID = NEMOTRON_MODELL if LOKAL_ASR_BACKEND == "nemotron" else os.getenv("WHISPER_MODELL", "NbAiLab/nb-whisper-medium")
AI_PROXY_URL = os.getenv("AI_PROXY_URL", os.getenv("TRANSKRIPSJON_SERVICE_URL", "http://127.0.0.1:9000"))
AI_PROXY_API_KEY = os.getenv("AI_PROXY_API_KEY", "")
MODEL_API_IAM_AUTH = os.getenv("MODEL_API_IAM_AUTH", "false").lower() == "true"
MODEL_API_AUDIENCE = os.getenv("MODEL_API_AUDIENCE", AI_PROXY_URL).rstrip("/")
