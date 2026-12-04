#!/usr/bin/env bash
set -euo pipefail

workspace="$(cd "$(dirname -- "$0")/.." && pwd)"
exec python3 - "$workspace" "$@" <<'PY'
import argparse
import base64
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import time
from urllib.parse import urlsplit


parser = argparse.ArgumentParser(
    prog="e2e-verify-trial.sh",
    description="Run approved Step 13A browser cases from the development host through loopback tunnels.",
    epilog=(
        "Set IS3_WEB_URL, IS3_E2E_API_URL and IS3_TEST_VEHICLE_URL to distinct loopback origins. "
        "Provide absolute paths for IS3_E2E_TRIAL_DRIVER (fixed evidence operations) and "
        "IS3_E2E_VEHICLE_DRIVER (vehicle-start/vehicle-stop), and the protected "
        "project-scoped session files listed in the trial runbook and IS3_AUTH_SEED_PASSWORD through the environment. "
        "IS3_E2E_OFFICIAL_CASE_ROOT can override the official data directory."
    ),
)
parser.add_argument("--approval-ref", required=True)
parser.add_argument("--trial-id", required=True, help="Active trial basename, such as trial.A1b2C3d4.")
parser.add_argument("--report-dir", type=Path, help="New directory for browser evidence and verified trial-report.json.")
options = parser.parse_args(sys.argv[2:])
workspace = Path(sys.argv[1])


def required(name):
    value = os.environ.get(name)
    if not value:
        parser.error(f"Set {name}.")
    return value


def loopback_origin(name):
    value = required(name)
    if not re.fullmatch(r"https?://(?:127\.0\.0\.1|\[::1\])(?::[1-9][0-9]{0,4})?", value):
        parser.error(f"{name} must be a plain HTTP(S) loopback origin.")
    parts = urlsplit(value)
    try:
        port = parts.port
    except ValueError:
        parser.error(f"Invalid port in {name}.")
    default = 443 if parts.scheme == "https" else 80
    return value.rsplit(":", 1)[0] if port == default else value


def driver(name):
    path = Path(required(name))
    if not path.is_absolute() or not path.is_file() or not os.access(path, os.X_OK):
        parser.error(f"{name} must be an absolute path to an executable.")
    return str(path)


def credential(name, project):
    path = Path(required(name))
    if not path.is_absolute() or not path.is_file() or path.stat().st_mode & 0o077:
        parser.error(f"{name} must point to a credential file with owner-only permissions.")
    try:
        token = path.read_text(encoding="ascii").strip()
        if not re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", token):
            raise ValueError
        encoded = token.split(".")[1]
        claims = json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
        iat, exp, principal = claims["iat"], claims["exp"], claims["sub"]
        now = int(time.time())
        if type(iat) is not int or type(exp) is not int or not isinstance(principal, str) or not principal:
            raise ValueError
        if iat > now + 30 or exp <= now or not 0 < exp - iat <= 900 or claims["projectId"] != project:
            raise ValueError
    except (OSError, ValueError, TypeError, KeyError):
        parser.error(f"{name} must hold a current, short-lived {project} sandbox credential.")
    return token, principal


if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,79}", options.approval_ref):
    parser.error("Provide the recorded Step 13A approval reference.")
if not re.fullmatch(r"trial\.[A-Za-z0-9]{8}", options.trial_id):
    parser.error("Provide the active Step 13A trial basename.")
fixed_url = loopback_origin("IS3_WEB_URL")
fixed_api = loopback_origin("IS3_E2E_API_URL")
vehicle_url = loopback_origin("IS3_TEST_VEHICLE_URL")
if len({fixed_url, fixed_api, vehicle_url}) != 3:
    parser.error("Fixed site, fixed API readiness and vehicle origins must be distinct.")
fixed_driver = driver("IS3_E2E_TRIAL_DRIVER")
vehicle_driver = driver("IS3_E2E_VEHICLE_DRIVER")
project_credentials = {
    "IS3_TEST_SESSION_FILE": "PRJ-SHATIN",
    "IS3_TEST_DRAFTER_FILE": "PRJ-SHATIN",
    "IS3_TEST_APPROVER_FILE": "PRJ-SHATIN",
    "IS3_TEST_BRIDGE_SESSION_FILE": "PRJ-BRIDGE",
    "IS3_TEST_ENERGY_SESSION_FILE": "PRJ-SIPING",
    "IS3_TEST_VEHICLE_FILE": "PRJ-BRIDGE",
}
credentials = {name: credential(name, project) for name, project in project_credentials.items()}
tokens = [token for token, _ in credentials.values()]
if len(set(tokens)) != len(tokens) or credentials["IS3_TEST_DRAFTER_FILE"][1] == credentials["IS3_TEST_APPROVER_FILE"][1]:
    parser.error("Use distinct credentials for each entry and separate drafter and approver identities.")
password = required("IS3_AUTH_SEED_PASSWORD")
official = Path(os.environ.get(
    "IS3_E2E_OFFICIAL_CASE_ROOT", workspace.parent / "同济两新项目/深化设计/测试数据集-三大验证案例"
)).resolve()
simulator = official / "04_模拟时序数据流生成器/stream_simulator.py"
if not (official / "DATASET_MANIFEST.json").is_file() or not simulator.is_file():
    parser.error("Provide the official case manifest and stream simulator.")

os.umask(0o077)
if options.report_dir is None:
    evidence = Path(tempfile.mkdtemp(prefix=f"is3-step13a.{options.trial_id}."))
else:
    evidence = options.report_dir.resolve()
    try:
        evidence.mkdir(mode=0o700)
    except OSError:
        parser.error("--report-dir must be a new directory under an existing parent.")
print(f"Step 13A evidence directory: {evidence}", flush=True)
stream = evidence / "official-stream.ndjson"
with stream.open("x", encoding="utf-8") as output:
    subprocess.run(
        [sys.executable, str(simulator), "--case", "all", "--sink", "stdout",
         "--steps", "4", "--interval-sec", "0", "--inject-anomalies"],
        check=True, stdout=output,
    )

browser_env = {key: value for key, value in os.environ.items() if key.lower() not in {
    "http_proxy", "https_proxy", "all_proxy", "no_proxy", "playwright_json_output_name", "playwright_json_output_file",
}}
browser_env.update({
    "IS3_E2E_OFFICIAL_CASE_ROOT": str(official), "IS3_E2E_STREAM_FILE": str(stream),
    "FORCE_COLOR": "0", "NO_PROXY": "127.0.0.1,::1",
})


def redact(value):
    for credential_value in [*tokens, password]:
        value = value.replace(credential_value, "[redacted]")
    return value


def run_driver(path, operation):
    try:
        result = subprocess.run([path, operation], text=True, capture_output=True, timeout=150)
    except (OSError, subprocess.TimeoutExpired):
        raise RuntimeError(f"Driver could not complete {operation}.") from None
    if result.returncode:
        print(redact(result.stderr), file=sys.stderr)
        raise RuntimeError(f"Driver failed {operation} with exit {result.returncode}.")


def specs(suites):
    for suite in suites:
        yield from suite.get("specs", [])
        yield from specs(suite.get("suites", []))


def run_group(name, args, expected):
    result = subprocess.run(
        ["pnpm", "exec", "playwright", "test", *args, "--workers=1", "--retries=0",
         "--trace=off", "--reporter=json", "--output", str(evidence / name)],
        cwd=workspace / "services/is3-web", env=browser_env, text=True, capture_output=True,
    )
    # Keep browser diagnostics useful without persisting authentication headers.
    (evidence / f"{name}.json").write_text(redact(result.stdout), encoding="utf-8")
    if result.stderr:
        (evidence / f"{name}.stderr.log").write_text(redact(result.stderr), encoding="utf-8")
    if result.returncode:
        raise RuntimeError(f"{name} failed with Playwright exit {result.returncode}.")
    try:
        report = json.loads(result.stdout)
        test_specs = list(specs(report["suites"]))
        if report.get("errors") or len(test_specs) != len(expected):
            raise ValueError
        recorded = {spec["title"]: spec["tests"] for spec in test_specs}
        evidence_items = []
        for title in expected:
            test, = recorded[title]
            attempt, = test["results"]
            duration = attempt["duration"]
            if test["status"] != "expected" or test["expectedStatus"] != "passed" or attempt["status"] != "passed":
                raise ValueError
            if type(duration) is not int or duration < 0:
                raise ValueError
            evidence_items.append({"title": title, "status": "passed", "durationMs": duration})
    except (KeyError, TypeError, ValueError):
        raise RuntimeError(f"{name} did not report the expected successful tests.") from None
    print(f"{name}: {len(evidence_items)} passed.", flush=True)
    return evidence_items


north = "North entrance joins the registry, real telemetry, simulation and two-frame publication"
case1 = "Case 1 verifies official bridge inputs, crack observations, FEM, and offline vehicle sync"
case2 = "Case 2 verifies official energy workbooks, intake, computed intensity and source-model colors"
case3 = "Case 3 · Sha Tin gauges, regional and secondary simulation, evacuation evidence and dual-control publication"
case_file = "e2e/three-cases-e2e.spec.ts"


def interrupted(_signum, _frame):
    raise KeyboardInterrupt


signal.signal(signal.SIGTERM, interrupted)
try:
    tests = run_group("north-entrance", ["e2e/slice-north-entrance.spec.ts"], [north])
    try:
        tests += run_group("bridge", [case_file, "--grep", r"\bCase 1\b"], [case1])
    except (Exception, KeyboardInterrupt):
        run_driver(fixed_driver, "fixed-api-start")
        raise
    finally:
        run_driver(vehicle_driver, "vehicle-stop")
    tests += run_group("energy-and-water", [case_file, "--grep", r"\bCase [23]\b"], [case2, case3])
except (OSError, RuntimeError) as error:
    sys.exit(str(error))
except KeyboardInterrupt:
    sys.exit("Step 13A browser verification was interrupted.")

with (evidence / "trial-report.json").open("x", encoding="utf-8") as output:
    json.dump({
        "phase": "13A", "trialId": options.trial_id, "approvalRef": options.approval_ref,
        "origin": fixed_url, "testResults": tests,
    }, output, ensure_ascii=False, indent=2)
    output.write("\n")
print(f"Trial report: {evidence / 'trial-report.json'}")
PY
