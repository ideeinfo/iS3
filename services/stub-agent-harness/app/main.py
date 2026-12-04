"""Internal readiness for the draft-only MCP host."""

from fastapi import FastAPI, HTTPException

from .client import DraftHarness, HarnessUnavailable

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)


@app.get("/health/ready")
async def ready():
    try:
        harness = DraftHarness.from_environment()
        await harness.check_ready()
    except HarnessUnavailable:
        raise HTTPException(status_code=503, detail="MCP 草稿宿主尚不可用") from None
    return {"status": "ready", "guardrail": "draft_and_dry_run_only_for_config_assistant"}
