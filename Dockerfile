ARG BASE=europe-north1-docker.pkg.dev/cgr-nav/pull-through/nav.no/python:3.12-dev

# ── Stage 1: Build ───────────────────────────────────────────────────────────
# Installs Python packages into an isolated venv using --copies so the
# venv is fully self-contained when copied to the worker stage.
FROM ${BASE} AS builder

ENV PIP_NO_CACHE_DIR=1
WORKDIR /build

USER root
RUN apk add --no-cache ffmpeg libsndfile

# Select dependency profile at build time:
#   CPU (default): docker build .
#   GPU:           docker build --build-arg REQUIREMENTS=requirements/worker-gpu.txt .
ARG REQUIREMENTS=requirements/worker-cpu.txt
COPY requirements/ requirements/

RUN python -m venv --copies /app/.venv \
    && /app/.venv/bin/pip install --upgrade pip \
    && /app/.venv/bin/pip install -r ${REQUIREMENTS}

# ── Stage 2: Model worker ────────────────────────────────────────────────────
# Build: docker build --target model-worker -t ao-ki-transkribering-worker .
FROM ${BASE} AS model-worker

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    HF_HUB_OFFLINE=1 \
    HF_HOME=/app/.cache/huggingface \
    PATH="/app/.venv/bin:$PATH"

WORKDIR /app

USER root
RUN apk add --no-cache ffmpeg libsndfile \
    && mkdir -p /app/.cache/huggingface /app/.cache/speechbrain \
    && chown -R nonroot:nonroot /app

COPY --from=builder /app/.venv /app/.venv
COPY --chown=nonroot:nonroot . .

# NAIS OTel namespace-level webhook overrides ENTRYPOINT with /usr/bin/python.
# Setting PYTHONPATH to the venv makes all packages importable by /usr/bin/python too.
# CMD starts with -m (no 'python' prefix) so it works as args for both
# the venv python (normal run) and the system python (OTel-injected run).
ENV PYTHONPATH="/app/.venv/lib/python3.12/site-packages"

USER nonroot
EXPOSE 9000
ENTRYPOINT ["/app/.venv/bin/python"]
CMD ["-m", "uvicorn", "worker.app:app", "--host", "0.0.0.0", "--port", "9000"]
