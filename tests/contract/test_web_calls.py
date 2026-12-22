import io
import time
import wave
from uuid import uuid4

import numpy as np

from tests.contract.conftest import SEGMENT


def silent_wav(seconds=2):
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as audio:
        audio.setnchannels(1)
        audio.setsampwidth(2)
        audio.setframerate(16000)
        audio.writeframes(bytes(seconds * 16000 * 2))
    return buffer.getvalue()


def poll(fetch, done, timeout=10):
    deadline = time.monotonic() + timeout
    while True:
        response = fetch()
        if done(response) or time.monotonic() > deadline:
            return response
        time.sleep(0.05)


def test_health_probes_are_public(api):
    assert api.client.get("/isAlive").json() == {"status": "ok"}
    assert api.client.get("/isReady").status_code == 200


def test_config_lists_models_the_ui_can_choose(api):
    body = api.client.get("/api/config").json()
    for name in ("transcription", "summary"):
        choices = body[name]
        assert choices["default"] == choices["models"][0]["id"]
        assert {"id", "label"} <= set(choices["models"][0])
        assert isinstance(choices["locked"], bool)


def test_system_status_has_the_sections_the_ui_reads(api):
    body = api.client.get("/api/system/status").json()
    assert {"api", "transcription", "llm", "diarization"} <= set(body)
    assert all("status" in body[name] for name in ("api", "transcription", "llm"))
    assert body["transcription"]["selectable_models"]


def test_prompt_catalogue_for_the_advanced_view(api):
    scenarios = api.client.get("/api/llm/referat-scenarier").json()["scenarier"]
    assert [item["id"] for item in scenarios if item["standard"]] == ["basis_0_4"]
    definition = api.client.get("/api/llm/prompt-definitions/basis_0_4")
    assert definition.headers["cache-control"] == "no-store"
    assert {"prompt", "system_prompt", "user_prompt", "temperature", "top_p", "max_tokens",
            "context_tokens"} <= set(definition.json())
    assert api.client.get("/api/llm/prompt-definitions/egendefinert").status_code == 404


def test_batch_transcription_upload_poll_and_fetch(api):
    upload = api.client.post("/api/transkriber", files={"lydfil": ("opptak.wav", silent_wav(), "audio/wav")},
                             data={"n_talere": "0"})
    assert upload.status_code == 200
    job = upload.json()["jobb_id"]
    status = poll(lambda: api.client.get(f"/api/status/{job}"), lambda r: r.json()["status"] in {"ferdig", "feil"})
    assert status.json()["status"] == "ferdig"
    result = api.client.get(f"/api/resultat/{job}").json()
    assert result["jobb_id"] == job
    assert result["tekst"] == "Hei verden."
    assert result["segmenter"][0]["taler"] == "SPEAKER_00"


def test_unknown_batch_job_is_404(api):
    assert api.client.get(f"/api/status/{uuid4().hex}").status_code == 404
    assert api.client.get(f"/api/resultat/{uuid4().hex}").status_code == 404


def test_batch_rejects_unavailable_model(api):
    response = api.client.post("/api/transkriber", files={"lydfil": ("a.webm", b"x", "audio/webm")},
                               data={"modell": "no-such-model"})
    assert response.status_code == 422


def test_llm_job_is_polled_idempotent_and_conflicts_on_changed_body(api):
    job = str(uuid4())
    url = f"/api/llm/handlinger/avtaler/jobber/{job}"
    body = {"transkripsjon": "Vi møtes tirsdag."}
    first = api.client.post(url, json=body)
    assert first.status_code == 202
    assert api.client.post(url, json=body).status_code == 202
    assert api.client.post(url, json={"transkripsjon": "Noe annet."}).status_code == 409
    final = poll(lambda: api.client.get(f"/api/llm/jobber/{job}"), lambda r: r.json()["status"] in {"ferdig", "feil"})
    assert final.headers["cache-control"] == "no-store"
    assert final.json()["status"] == "ferdig"
    assert final.json()["tekst"] == "Referat."
    assert final.json()["handling"] == "avtaler"


def test_llm_job_requires_transcript_and_known_action(api):
    assert api.client.post(f"/api/llm/handlinger/avtaler/jobber/{uuid4()}", json={"transkripsjon": " "}).status_code == 400
    assert api.client.post(f"/api/llm/handlinger/finnes-ikke/jobber/{uuid4()}",
                           json={"transkripsjon": "Hei"}).status_code == 404
    assert api.client.get(f"/api/llm/jobber/{uuid4()}").status_code == 404


def test_recording_chunks_are_contiguous_and_retry_safe(api):
    key = str(uuid4())
    audio = np.zeros(32000, dtype="<f4").tobytes()
    url = f"/api/recordings/{key}/chunks/0?start_sample=0"
    first = api.client.post(url, content=audio)
    assert first.status_code == 200
    body = first.json()
    assert (body["type"], body["sequence"], body["start_sample"], body["end_sample"], body["state"]) == (
        "segment", 0, 0, 32000, "processed")
    assert body["tekst"] == SEGMENT["tekst"]
    assert api.client.post(url, content=audio).json() == body
    assert api.client.post(f"/api/recordings/{key}/chunks/1?start_sample=99999999", content=audio).status_code in {409, 422}
    assert api.client.post(url, content=np.ones(32000, dtype="<f4").tobytes()).status_code == 409
    assert api.client.post(f"/api/recordings/{uuid4()}/chunks/0?start_sample=0", content=b"123").status_code == 422


def test_recording_close_report_is_accepted_without_a_body_in_response(api):
    report = dict(recording_id=str(uuid4()), code=1006, elapsed_s=12, buffered_bytes=0,
                  online=True, visibility="visible", audio_state="running")
    closed = api.client.post("/api/diagnostics/recording-close", json=report)
    assert closed.status_code == 204
    assert closed.content == b""


def test_feedback_is_off_without_a_bucket(api):
    assert api.client.get("/api/feedback/config").json() == {"enabled": False}
