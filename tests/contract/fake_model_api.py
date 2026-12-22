"""A fake OpenAI-compatible model API for running the contract tests against another implementation.

It gives the same answers as the in-process fakes in conftest.py. Routes are added as
the Kotlin API ports the endpoints that need them.

Usage: python tests/contract/fake_model_api.py PORT
"""

import json
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MODELS = {"object": "list", "data": [{"id": "borealis-4b", "object": "model"},
                                     {"id": "nb-whisper-large", "object": "model"}]}
ANSWER = "Referat."
TRANSCRIPT = {"text": "Hei verden.", "segments": [{"start": 0.0, "end": 1.5, "text": "Hei verden.", "speaker": "SPEAKER_00"}]}


def transcript(body):
    """Sections sent with a diarization session get distinct text, so overlap merging can be compared."""
    match = re.search(rb'name="chunk_start"\r\n(?:[^\r\n]+\r\n)*\r\n([0-9.]+)', body)
    if not match:
        return TRANSCRIPT
    extra = {"start": 1.5, "end": 3.0, "text": f"Del {match[1].decode()}.", "speaker": "SPEAKER_01"}
    return {"text": f"Hei verden. {extra['text']}", "segments": [*TRANSCRIPT["segments"], extra]}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _json(self, body, status=200):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/v1/models":
            return self._json(MODELS)
        self._json({"error": "not found"}, 404)

    def _body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers.get("Content-Length") or 0))
        body = b""
        while size := int(self.rfile.readline().split(b";")[0], 16):
            body += self.rfile.read(size)
            self.rfile.readline()
        self.rfile.readline()
        return body

    def do_POST(self):
        body = self._body()
        if self.path == "/v1/audio/transcriptions":
            return self._json(transcript(body))
        request = json.loads(body or b"{}")
        if self.path != "/v1/chat/completions":
            return self._json({"error": "not found"}, 404)
        if not request.get("stream"):
            return self._json({"choices": [{"index": 0, "message": {"role": "assistant", "content": ANSWER},
                                            "finish_reason": "stop"}]})
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        for delta, finish in (({"content": ANSWER}, None), ({}, "stop")):
            chunk = {"choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
            self.wfile.write(f"data: {json.dumps(chunk)}\n\n".encode())
        self.wfile.write(b"data: [DONE]\n\n")


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
