import os
import subprocess
import sys


def test_llm_backend_defaults_to_openai_proxy():
    env = os.environ.copy()
    env.pop("LLM_BACKEND", None)
    env.pop("LLM_MODELL", None)
    env.pop("OLLAMA_MODELL", None)
    result = subprocess.run(
        [
            sys.executable,
            "-c",
            "from shared.core.settings import LLM_BACKEND, LLM_MODELL; "
            "assert LLM_BACKEND == 'openai'; assert LLM_MODELL == 'borealis-4b'",
        ],
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )
    assert result.returncode == 0


def test_llm_backend_ollama_gets_local_default_model():
    env = os.environ.copy()
    env["LLM_BACKEND"] = "ollama"
    env.pop("LLM_MODELL", None)
    env.pop("OLLAMA_MODELL", None)
    result = subprocess.run(
        [
            sys.executable,
            "-c",
            "from shared.core.settings import LLM_BACKEND, LLM_MODELL, OLLAMA_URL; "
            "assert LLM_BACKEND == 'ollama'; assert LLM_MODELL == 'borealis-4b:latest'; "
            "assert OLLAMA_URL == 'http://localhost:11434'",
        ],
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )
    assert result.returncode == 0


def test_nemotron_selection_does_not_change_the_remote_transcription_default():
    env = os.environ.copy()
    env.update(LOKAL_ASR_BACKEND="nemotron", NEMOTRON_MODELL="nvidia/test-nemotron")
    env.pop("TRANSKRIPSJON_MODELL", None)
    code = "from shared.core.settings import MODELL_ID, TRANSKRIPSJON_MODELL; "
    subprocess.run([sys.executable, "-c", code + "assert MODELL_ID == 'nvidia/test-nemotron'; "
                    "assert TRANSKRIPSJON_MODELL == 'nb-whisper-large'"],
                   env=env, capture_output=True, check=True)
