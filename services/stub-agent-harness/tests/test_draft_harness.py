from __future__ import annotations

import asyncio
import json
import os
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.client import DraftHarness, GUARDRAIL, HarnessUnavailable
from app.main import app

URL = "http://is3-test/poc/v1/mcp/manifest"
AUTH = "fixture-test-session"


def mock_gateway(*, endpoint="/mcp/is3-base", tools=("listObjects", "dryRunBlueprint"), result_state="dryRunPassed"):
    observed = []

    async def respond(request):
        assert request.headers["Authorization"] == "Bearer " + AUTH
        assert request.url.host == "is3-test"
        if request.url.path == "/poc/v1/mcp/manifest":
            observed.append("manifest")
            return httpx.Response(
                200,
                json={
                    "writeGuardrail": GUARDRAIL,
                    "servers": [{
                        "serverId": "is3-base-mcp",
                        "ownerParty": "ours",
                        "transport": "streamable-http",
                        "endpoint": endpoint,
                        "capabilities": ["listObjects", "dryRunBlueprint"],
                    }],
                },
            )
        assert request.url.path == "/mcp/is3-base"
        assert request.method == "POST"
        rpc = json.loads(request.content)
        method = rpc["method"]
        observed.append(method)
        if "id" not in rpc:
            return httpx.Response(202)
        if method == "initialize":
            result = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}},
                      "serverInfo": {"name": "sdk-fixture", "version": "0.2"}}
        elif method == "tools/list":
            result = {"tools": [{"name": name, "inputSchema": {"type": "object"}} for name in tools]}
        elif method == "tools/call":
            assert rpc["params"]["name"] == "dryRunBlueprint"
            assert rpc["params"]["arguments"]["blueprintId"] == "BP-TEST"
            result = {
                "isError": False,
                "content": [],
                "structuredContent": {"blueprintId": "BP-TEST", "version": "1", "state": result_state},
            }
        else:
            raise AssertionError(f"Unexpected SDK call {method}")
        return httpx.Response(200, json={"jsonrpc": "2.0", "id": rpc["id"], "result": result})

    return httpx.MockTransport(respond), observed


def test_sdk_negotiates_and_invokes_only_preflight():
    transport, observed = mock_gateway()
    harness = DraftHarness(URL, AUTH, transport=transport)
    result = asyncio.run(harness.preflight({"blueprintId": "BP-TEST", "version": "1"}))
    assert result["state"] == "dryRunPassed"
    assert observed == ["manifest", "initialize", "notifications/initialized", "tools/list", "tools/call"]


def test_never_follows_untrusted_manifest_endpoint():
    transport, observed = mock_gateway(endpoint="https://outside.invalid/mcp")
    harness = DraftHarness(URL, AUTH, transport=transport)
    with pytest.raises(HarnessUnavailable):
        asyncio.run(harness.check_ready())
    assert observed == ["manifest"]


def test_refuses_gateway_advertising_a_commit_tool():
    transport, observed = mock_gateway(tools=("listObjects", "dryRunBlueprint", "commitBlueprint"))
    harness = DraftHarness(URL, AUTH, transport=transport)
    with pytest.raises(HarnessUnavailable):
        asyncio.run(harness.preflight({"blueprintId": "BP-TEST", "version": "1"}))
    assert "tools/call" not in observed


def test_readiness_is_unavailable_when_agent_session_is_unconfigured(monkeypatch):
    monkeypatch.setenv("IS3_MCP_MANIFEST_URL", URL)
    monkeypatch.delenv("IS3_AGENT_BEARER_TOKEN", raising=False)
    assert TestClient(app).get("/health/ready").status_code == 503


def test_live_java_gateway_roundtrip():
    manifest = os.environ.get("IS3_TEST_MCP_MANIFEST_URL")
    bearer = os.environ.get("IS3_TEST_MCP_BEARER_TOKEN")
    if not manifest or not bearer:
        pytest.skip("The real Java MCP endpoint and its scoped test bearer must be provided")
    sample = Path(__file__).resolve().parents[3] / "samples/requests/dryRunBlueprint.json"
    blueprint = json.loads(sample.read_text(encoding="utf-8"))
    blueprint["blueprintId"] = "BP-HARNESS-TEST"
    result = asyncio.run(DraftHarness(manifest, bearer).preflight(blueprint))
    assert result["state"] in {"dryRunPassed", "blocked"}
    assert result["blueprintId"] == blueprint["blueprintId"]
