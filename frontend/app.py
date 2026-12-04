import logging
import asyncio
import os
from contextlib import suppress
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from pathlib import Path
from fastapi.staticfiles import StaticFiles
from frontend.auth import EntraAuthMiddleware
from frontend.password_gate import PasswordGateConfig, PasswordGateMiddleware
from frontend.feedback import router as feedback_router

from frontend.routes.config import router as config_router
from frontend.routes.helse import router as helse_router
from frontend.routes.referat import router as referat_router, summary_jobs
from frontend.routes.sanntid import router as sanntid_router
from frontend.routes.recordings import router as recordings_router, cleanup_sessions
from frontend.routes.transkripsjon import router as transkripsjon_router
from shared.core.runtime import job_store, start_arbeider, stopp_arbeider
from shared.core.settings import JOB_RETENTION_SECONDS
from shared.diagnostics import configure_diagnostics
from frontend.monitoring import HttpMetricsMiddleware, start_metrics_server, stop_metrics_server
from shared.services import llm_observability

logging.getLogger("transformers").setLevel(logging.ERROR)
logging.getLogger("faster_whisper").setLevel(logging.ERROR)

log = logging.getLogger(__name__)


class RevalidatedStaticFiles(StaticFiles):
    """Serve static assets with ETag revalidation instead of versioned URLs."""

    def file_response(self, *args, **kwargs):
        response = super().file_response(*args, **kwargs)
        response.headers["Cache-Control"] = "no-cache"
        return response


@asynccontextmanager
async def lifespan(app: FastAPI):
    llm_observability.start()
    metrics_server = start_metrics_server()
    prosess = None
    cleanup = None
    async def expire_results():
        while True:
            await asyncio.to_thread(job_store.cleanup_completed, JOB_RETENTION_SECONDS)
            await asyncio.to_thread(summary_jobs.store.cleanup_completed, JOB_RETENTION_SECONDS)
            cleanup_sessions()
            await asyncio.sleep(300)

    try:
        prosess = start_arbeider()
        cleanup = asyncio.create_task(expire_results())
        yield
    finally:
        try:
            await summary_jobs.shutdown()
            if cleanup is not None:
                cleanup.cancel()
                with suppress(asyncio.CancelledError):
                    await cleanup
            stopp_arbeider(prosess)
        finally:
            await stop_metrics_server(metrics_server)
            await asyncio.to_thread(llm_observability.shutdown)


def create_app() -> FastAPI:
    configure_diagnostics()
    app = FastAPI(title="Transkribering", lifespan=lifespan)
    app.state.password_gate_config = PasswordGateConfig.from_env()
    app.add_middleware(PasswordGateMiddleware, config=app.state.password_gate_config)
    app.add_middleware(EntraAuthMiddleware)

    _STATIC = Path(__file__).parent.parent / "ui"
    app.mount("/static", RevalidatedStaticFiles(directory=str(_STATIC), html=True), name="static")

    @app.get("/", include_in_schema=False)
    def rot():
        return FileResponse(_STATIC / "index.html", headers={"Cache-Control": "no-cache"})

    routers = (config_router, helse_router, transkripsjon_router, referat_router, sanntid_router, recordings_router, feedback_router)
    for router in routers:
        app.include_router(router)

    paths = [route.path for router in (app, *routers) for route in router.routes if hasattr(route, "path")]
    app.add_middleware(HttpMetricsMiddleware, routes=paths)

    # Added last so it is outermost: preflights are answered before auth and the password gate.
    web_origins = [origin.strip().rstrip("/") for origin in os.getenv("WEB_ALLOWED_ORIGINS", "").split(",") if origin.strip()]
    if web_origins:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=web_origins,
            allow_credentials=True,
            allow_methods=["*"],
            allow_headers=["*"],
            expose_headers=["X-Access-Password-Required"],
        )

    return app


app = create_app()
