"""Adapter for the pinned Nordlyd publisher helper in an isolated runtime."""

import importlib.util
import os
import tempfile
import threading
from pathlib import Path

SAMPLE_RATE = 16000
MAX_AUDIO_SECONDS = 180
MODEL_NAME = "nordlyd-qwen06b-preview"
# The model can loop until its token limit. The publisher default (4096) took 156 s for a
# 30 s section, longer than the API waits. Normal speech stays well below this rate.
MAX_TOKENS_PER_SECOND = 16
MIN_TOKENS = 64
MAX_LOOP_WORDS = 40


def trim_loop(text):
    """Keep one copy of a phrase repeated at least three times at the end of the text."""
    words = text.split()
    keys = [word.strip(".,!?:;").lower() for word in words]
    # The token limit can cut the last word in half, so it is not compared.
    end = len(words) - 1
    for size in range(1, min(MAX_LOOP_WORDS, end // 3) + 1):
        start = end - size
        while start > 0 and keys[start - 1] == keys[start - 1 + size]:
            start -= 1
        if end - start >= 3 * size:
            return " ".join(words[:start + size])
    return text


class NordlydTranskriberer:
    inference_concurrency = 1
    max_audio_seconds = MAX_AUDIO_SECONDS

    def __init__(self):
        model_path = Path(os.environ["NORDLYD_MODELL"]).resolve(strict=True)
        aligner_path = Path(os.environ["NORDLYD_ALIGNER_MODELL"]).resolve(strict=True)
        helper_path = model_path / "inference.py"
        spec = importlib.util.spec_from_file_location("nordlyd_publisher_inference", helper_path)
        helper = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(helper)
        self.enhet = "cuda:0"
        self._model = helper.NordlydASR(model=str(model_path), device=self.enhet)
        self._model.load_aligner(model=str(aligner_path), device=self.enhet, revision=None)
        self._lock = threading.Lock()

    def transkriber(self, pcm):
        import soundfile

        duration = len(pcm) / SAMPLE_RATE
        if duration > MAX_AUDIO_SECONDS:
            raise ValueError("Nordlyd word alignment supports at most 180 seconds")
        if not pcm.any():
            return {"text": "", "chunks": []}
        with tempfile.TemporaryDirectory(prefix="nordlyd-") as directory:
            path = Path(directory) / "audio.wav"
            soundfile.write(path, pcm, SAMPLE_RATE, subtype="FLOAT")
            with self._lock:
                self._model.max_new_tokens = MIN_TOKENS + int(duration * MAX_TOKENS_PER_SECOND)
                result = self._model.transcribe(str(path), target_lang="nob", style="verbatim", timestamps=True)
                transcript, words = result["text"].strip(), result["timestamps"]
                trimmed = trim_loop(transcript) if result["truncated"] else transcript
                if trimmed != transcript:
                    # Timestamps aligned against the repeated text are unreliable.
                    transcript = trimmed
                    spans = self._model.aligner.align(audio=(pcm, SAMPLE_RATE), text=transcript, language="Norwegian")[0]
                    words = [{"text": s.text, "start": s.start_time, "end": s.end_time} for s in spans]

        chunks = []
        for word in words:
            start, end = float(word["start"]), min(float(word["end"]), duration)
            if 0 <= start <= end:
                chunks.append({"text": word["text"], "timestamp": (start, end)})
        warnings = []
        if result["truncated"]:
            warnings.append("Nordlyd nådde grensen for lengden på transkripsjonen. Noe av teksten kan mangle.")
        if transcript and not chunks:
            warnings.append("Nordlyd returnerte tekst uten tidsstempler for ordene.")
        return {"text": transcript, "chunks": chunks, "warnings": warnings}
