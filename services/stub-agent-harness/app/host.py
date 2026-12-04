"""Run one local blueprint preflight from a prepared configuration file."""

from __future__ import annotations

import argparse
import asyncio
import json
from pathlib import Path

from .client import DraftHarness, HarnessUnavailable


def main() -> int:
    parser = argparse.ArgumentParser(description="Request one blueprint preflight over MCP")
    parser.add_argument("blueprint", type=Path)
    args = parser.parse_args()
    try:
        blueprint = json.loads(args.blueprint.read_text(encoding="utf-8"))
        result = asyncio.run(DraftHarness.from_environment().preflight(blueprint))
    except (OSError, json.JSONDecodeError, HarnessUnavailable):
        parser.exit(1, "The draft could not be checked. Verify the input and the configured MCP connection.\n")
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["state"] == "dryRunPassed" else 2


if __name__ == "__main__":
    raise SystemExit(main())
