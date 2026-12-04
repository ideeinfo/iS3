"""The test host calls typed preflight tools through the official Python MCP SDK."""

from __future__ import annotations

import os
from contextlib import asynccontextmanager
from typing import Any, AsyncIterator
from urllib.parse import urlsplit, urlunsplit

import anyio
import httpx
from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client

GUARDRAIL = "draft_and_dry_run_only_for_config_assistant"
AUTHORIZED_TOOLS = {"listObjects", "dryRunBlueprint"}


class HarnessUnavailable(RuntimeError):
    """Readiness or draft preflight could not be confirmed."""


class DraftHarness:
    def __init__(self, manifest_url: str, bearer: str, *, transport: httpx.AsyncBaseTransport | None = None):
        parsed = urlsplit(manifest_url)
        if (
            parsed.scheme not in {"http", "https"}
            or not parsed.hostname
            or parsed.username is not None
            or parsed.password is not None
            or parsed.path != "/poc/v1/mcp/manifest"
            or parsed.query
            or parsed.fragment
            or not bearer.strip()
            or any(ch.isspace() for ch in bearer)
        ):
            raise HarnessUnavailable("The local MCP manifest or its draft session is not configured")
        self.manifest_url = manifest_url
        self.origin = urlunsplit((parsed.scheme, parsed.netloc, "", "", ""))
        self.authorization = {"Authorization": "Bearer " + bearer}
        self.transport = transport

    @classmethod
    def from_environment(cls) -> DraftHarness:
        return cls(
            os.environ.get("IS3_MCP_MANIFEST_URL", ""),
            os.environ.get("IS3_AGENT_BEARER_TOKEN", ""),
        )

    def _client(self, headers=None, timeout=None, auth=None) -> httpx.AsyncClient:
        return httpx.AsyncClient(
            headers=headers,
            timeout=timeout,
            auth=auth,
            transport=self.transport,
            trust_env=False,
            follow_redirects=False,
        )

    async def _configured_gateway(self) -> str:
        async with self._client(headers=self.authorization, timeout=5) as client:
            response = await client.get(self.manifest_url)
            response.raise_for_status()
            manifest = response.json()
        if manifest.get("writeGuardrail") != GUARDRAIL:
            raise HarnessUnavailable("The advertised draft guardrail does not match")
        matching = [
            server
            for server in manifest.get("servers", [])
            if server.get("serverId") == "is3-base-mcp"
            and server.get("ownerParty") == "ours"
            and server.get("transport") == "streamable-http"
            and server.get("endpoint") == "/mcp/is3-base"
            and set(server.get("capabilities", ())) == AUTHORIZED_TOOLS
        ]
        if len(matching) != 1:
            raise HarnessUnavailable("The local blueprint preflight server is not advertised")
        return self.origin + "/mcp/is3-base"

    @asynccontextmanager
    async def _session(self) -> AsyncIterator[ClientSession]:
        endpoint = await self._configured_gateway()
        async with self._client(headers=self.authorization, timeout=httpx.Timeout(6, read=12)) as client:
            async with streamable_http_client(endpoint, http_client=client) as (incoming, outgoing, _):
                async with ClientSession(incoming, outgoing) as session:
                    await session.initialize()
                    tools = await session.list_tools()
                    if {tool.name for tool in tools.tools} != AUTHORIZED_TOOLS or tools.nextCursor:
                        raise HarnessUnavailable("The gateway tool list does not match the draft allowlist")
                    yield session

    async def check_ready(self) -> None:
        try:
            with anyio.fail_after(15):
                async with self._session():
                    pass
        except Exception:
            raise HarnessUnavailable("The local MCP handshake did not complete") from None

    async def preflight(self, blueprint: dict[str, Any]) -> dict[str, Any]:
        if not isinstance(blueprint, dict) or not isinstance(blueprint.get("blueprintId"), str):
            raise HarnessUnavailable("A typed blueprint draft is required")
        try:
            with anyio.fail_after(25):
                async with self._session() as session:
                    result = await session.call_tool("dryRunBlueprint", blueprint)
        except Exception:
            raise HarnessUnavailable("The blueprint preflight transport failed") from None
        data = result.structuredContent
        if (
            result.isError
            or not isinstance(data, dict)
            or data.get("blueprintId") != blueprint["blueprintId"]
            or data.get("version") != blueprint.get("version")
            or data.get("state") not in {"dryRunPassed", "blocked"}
        ):
            raise HarnessUnavailable("The gateway did not return a matching preflight")
        return data
