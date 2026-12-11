import hashlib
import importlib.util
import json
import secrets
import sqlite3
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

SERVICE_DIR = Path(__file__).resolve().parents[1]
SAMPLES = SERVICE_DIR.parents[2] / "samples"
SPEC = importlib.util.spec_from_file_location("is3_professional_main", SERVICE_DIR / "app/main.py")
MODULE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MODULE
SPEC.loader.exec_module(MODULE)
PREFIX = "/mock/pro/v1"


def sample(name):
    return json.loads((SAMPLES / name).read_text(encoding="utf-8"))


@pytest.fixture
def setup(tmp_path):
    time = [datetime(2026, 11, 25, tzinfo=timezone.utc)]
    db = tmp_path / "professional.sqlite"
    token = secrets.token_urlsafe(24)
    header = {"Authorization": f"Bearer {token}", "X-IS3-Project": "PRJ-SHATIN"}

    def client():
        return TestClient(MODULE.create_app(SAMPLES, db, token, lambda: time[0]))

    return client, header, time


def test_unconfigured_and_invalid_sessions_never_expose_cases(tmp_path, setup, monkeypatch):
    monkeypatch.delenv("IS3_PRO_WORKER_TOKEN", raising=False)
    client, headers, _ = setup
    with client() as ready:
        assert ready.get(PREFIX + "/capabilities").status_code == 401
        assert ready.get(PREFIX + "/capabilities", headers={"Authorization": "Bearer invalid"}).status_code == 403
        assert len(ready.get(PREFIX + "/capabilities", headers=headers).json()) == 5
    with TestClient(MODULE.create_app(SAMPLES, tmp_path / "unconfigured.sqlite")) as unconfigured:
        assert unconfigured.get("/health/ready").status_code == 503


def test_submission_recovery_by_original_request_key_survives_app_restart(setup):
    client, headers, time = setup
    request = sample("requests/proSubmit.json")
    with client() as first:
        response = first.post(PREFIX + "/tasks", headers=headers, json=request)
        assert response.status_code == 202
        assert (response.json()["task_id"], response.json()["status"]) == ("W01", "accepted")
        time[0] += timedelta(milliseconds=500)
        assert first.get(PREFIX + "/tasks/W01", headers=headers).json()["status"] == "running"
    time[0] += timedelta(milliseconds=500)
    with client() as restarted:
        assert restarted.get(PREFIX + "/tasks/by-request/W01-v1", headers=headers).json()["status"] == "succeeded"
        assert restarted.get(PREFIX + "/tasks/W01/results", headers=headers).json() == MODULE.snake_case([sample("example-manifest.json")])
        assert restarted.post(PREFIX + "/tasks", headers=headers, json=request).json()["task_id"] == "W01"
        request["run"]["snapshot_id"] = "different"
        assert restarted.post(PREFIX + "/tasks", headers=headers, json=request).status_code == 409


def test_missing_secondary_inputs_are_named_and_never_submitted(setup):
    client, headers, _ = setup
    with client() as api:
        failure = api.post(PREFIX + "/tasks", headers=headers, json={"request_key": "S01-v1", "input_files": [],
                           "run": MODULE.snake_case(sample("requests/secondary-missing.json"))})
        assert failure.status_code == 422
        assert failure.json()["fields"] == ["BOUND", "ROOM"]
        assert api.get(PREFIX + "/tasks/by-request/S01-v1", headers=headers).status_code == 404


@pytest.mark.parametrize(("service", "version", "object_id", "request_name", "manifest_name"), [
    ("A04-S-01", "demo.1", "ENT-01", "secondary-complete", "manifest-interior.json"),
    ("STRUCT-DEMO", "demo.1", "SPAN-01", "bridge", "manifest-bridge.json"),
    ("ALGO-BRIDGE-CRACK", "mock.1", "BRG-01", None, "manifest-crack.json"),
    ("ALGO-BLDG-ENERGY", "mock.1", "AREA-SPL", None, "manifest-energy.json"),
])
def test_each_other_fixture_returns_authoritative_result_bytes(setup, service, version, object_id, request_name, manifest_name):
    client, headers, time = setup
    headers = {**headers, "X-IS3-Project": next(project for project, scope in sample("project-assets.json").items() if any(
        run["body"]["serviceId"] == service for row in scope["scopedAssets"] if row["assetId"] == "PROJECT-SETUP"
        for run in sample("files/"+row["file"])["runs"]))}
    run = sample(f"requests/{request_name}.json") if request_name else {**sample("requests/createRun.json"),
          "runId": "R-CRACK-01" if object_id == "BRG-01" else "R-ENERGY-01", "serviceId": service,
          "serviceVersion": version, "objectId": object_id, "inputs": []}
    source_files = approved_files(headers["X-IS3-Project"])
    inputs = [{key: value for key, value in source_files[(asset["assetId"], asset["version"])].items() if key != "file"}
              for asset in run["inputs"]]
    with client() as api:
        submitted = api.post(PREFIX + "/tasks", headers=headers, json=MODULE.snake_case(
            {"requestKey": "job", "run": run, "inputFiles": inputs}))
        assert submitted.status_code == 202, submitted.text
        time[0] += timedelta(seconds=1)
        current = api.get(PREFIX + f"/tasks/{submitted.json()['task_id']}/results", headers=headers)
        assert current.status_code == 200
        expected = sample(manifest_name)
        for frame in expected["files"]:
            meta = frame["file"]
            registered = source_files[(meta["assetId"], meta["version"])]
            frame["file"] = {key: registered[key] for key in meta}
        assert current.json() == MODULE.snake_case([expected])
        for frame in current.json()[0]["files"]:
            meta = frame["file"]
            source = source_files[(meta["asset_id"], meta["version"])]
            payload = (SAMPLES / "files" / source["file"]).read_bytes()
            assert len(payload) == meta["byte_size"]
            assert hashlib.sha256(payload).hexdigest() == meta["sha256"]


def approved_files(project):
    scope = sample("project-assets.json")[project]
    files = [asset for asset in sample("assets.json") if asset["assetId"] in scope["sampleAssetIds"]]
    return {(asset["assetId"], asset["version"]): asset for asset in files + scope["scopedAssets"]}


def test_register_invoke_and_weighted_plan_states(setup):
    client, headers, _ = setup
    bridge_headers = {**headers, "X-IS3-Project": "PRJ-BRIDGE"}
    with client() as api:
        descriptor = sample("requests/proRegisterAlgorithm.json")
        assert api.post(PREFIX + "/algorithms/register", headers=bridge_headers, json=descriptor).status_code == 201
        assert api.post(PREFIX + "/algorithms/register", headers=bridge_headers, json={**descriptor, "supported_cases": []}).status_code == 409
        path = PREFIX + "/algorithms/ALGO-BRIDGE-CRACK/invoke-mock"
        request = sample("requests/proInvokeTabularMock.json")
        assert api.post(path, headers=headers, json=request).status_code == 422
        response = api.post(path, headers=bridge_headers, json=request)
        assert response.status_code == 200
        assert response.json()["alarm_count"] == 2
        assert response.json()["manifest"] == MODULE.snake_case(sample("manifest-crack.json"))
        changed = {**request, "request_key": "other", "plugin_data_config": {"field": "crack_width", "max_value": 0.12}}
        assert api.post(path, headers=bridge_headers, json=changed).json()["alarm_count"] == 1

        query = sample("requests/proPlans.json")
        assert api.post(PREFIX + "/knowledge/matches", headers=bridge_headers, json=query).json()["status"] == "noMatch"
        assert api.post(PREFIX + "/knowledge/matches", headers=headers, json=query).json()["items"][0]["plan_id"] == "PLAN-TRAIN-01"
        assert api.post(PREFIX + "/knowledge/matches", headers=headers,
                        json={**query, "as_of": "2026-11-16T10:00:00+08:00"}).json()["status"] == "expired"
        assert api.post(PREFIX + "/knowledge/matches", headers=headers,
                        json={**query, "hazard": "结构位移"}).json()["status"] == "noMatch"


def test_tabular_registration_isolates_projects_versions_and_objects(setup):
    client, headers, _ = setup
    source = {**headers, "X-IS3-Project": "DAM-SET-2"}
    other = {**headers, "X-IS3-Project": "RIVER-TEST"}
    spec = {**sample("requests/proRegisterAlgorithm.json"),
            "service_id": "CHECK-GAPS", "service_version": "rev.9", "implementation": "crack_width_threshold",
            "object_ids": ["WALL-E", "WALL-F"], "param_mapping": {"objectId": "meter", "maxValue": "limit", "crackWidth": "width"},
            "result_metadata": {"model_version": "survey-6", "grid_version": "wall-points.3", "spatial_ref": "LOCAL-WEST",
                                "vertical_datum": "WEST-Z", "unit": "µm"}}
    request = {"request_key": "k", "object_scope": "WALL-E", "service_version": "rev.9",
               "plugin_data_config": {"field": "width", "limit": 19},
               "pre_data": [{"meter": "W-3", "device_code": "meter-09", "time": "2028-08-11T23:58:00+02:00", "width": 21}]}
    register = PREFIX + "/algorithms/register"
    invoke = PREFIX + "/algorithms/CHECK-GAPS/invoke-mock"
    with client() as api:
        assert api.post(register, headers=source, json={**spec, "input_mode": "file_manifest"}).status_code == 422
        assert api.post(register, headers=source, json=spec).status_code == 201
        assert api.post(invoke, headers=other, json=request).status_code == 422
        assert api.post(register, headers=other, json=spec).status_code == 201
        first = api.post(invoke, headers=source, json=request)
        assert first.status_code == 200
        assert first.json()["alarm_count"] == 1
        manifest = first.json()["manifest"]
        assert (manifest["object_id"], manifest["model_version"], manifest["vertical_datum"], manifest["unit"]) == (
            "WALL-E", "survey-6", "WEST-Z", "µm")
        assert api.post(invoke, headers=source, json=request).json() == first.json()
        assert api.post(invoke, headers=other, json=request).json()["task_id"] != first.json()["task_id"]
        assert api.post(invoke, headers=source, json={**request, "object_scope": "WALL-F"}).json()["code"] == "IDEMPOTENCY_CONFLICT"
        assert api.post(invoke, headers=source, json={**request, "request_key": "second", "object_scope": "WALL-F"}).json()[
            "manifest"]["object_id"] == "WALL-F"
        assert api.post(invoke, headers=source, json={**request, "object_scope": "WALL-UNKNOWN"}).json()["fields"] == ["object_scope"]
        assert api.post(register, headers=source, json={**spec, "service_version": "rev.10"}).status_code == 201
        assert api.post(invoke, headers=source, json={k: v for k, v in request.items() if k != "service_version"}).json()[
            "fields"] == ["service_version"]
        assert api.post(invoke, headers=source, json={**request, "service_version": "rev.10"}).json()["task_id"] != first.json()["task_id"]


def test_preserves_scoped_tabular_retry_after_upgrade(tmp_path):
    db = tmp_path / "previous.sqlite"
    old = sample("requests/proRegisterAlgorithm.json")
    request = sample("requests/proInvokeTabularMock.json")
    answer = {"task_id": "imported", "alarm_count": 2, "manifest": sample("manifest-crack.json")}
    with sqlite3.connect(db) as table:
        table.execute("CREATE TABLE algorithm (service_id TEXT, version TEXT, descriptor TEXT)")
        table.execute("INSERT INTO algorithm VALUES (?,?,?)", (old["service_id"], old["service_version"], MODULE.compact(old)))
        table.execute("CREATE TABLE tabular (service_id TEXT, request_key TEXT, fingerprint TEXT, response TEXT, artifact BLOB)")
        table.execute("INSERT INTO tabular VALUES (?,?,?,?,?)", (old["service_id"], request["request_key"],
                      MODULE.fingerprint(request), MODULE.compact(answer), b"historical bytes"))
    token = secrets.token_urlsafe(24)
    with TestClient(MODULE.create_app(SAMPLES, db, token)) as api:
        headers = {"Authorization": f"Bearer {token}", "X-IS3-Project": "PRJ-BRIDGE"}
        path = PREFIX + "/algorithms/" + old["service_id"] + "/invoke-mock"
        assert api.post(path, headers=headers, json=request).json()["task_id"] == "imported"
        assert api.post(path, headers={**headers, "X-IS3-Project": "PRJ-SHATIN"}, json=request).status_code == 422


def test_plans_match_the_configured_object_and_term_per_project(tmp_path):
    files = tmp_path / "files"
    files.mkdir()
    plan = {"planId": "PLAN-QUAY-7", "version": "r3", "clause": "Gate response",
            "source": "Operating manual", "condition": "High pressure", "hazard": "surge", "objectId": "PORT-GATE-A",
            "validFrom": "2029-01-02T08:00:00+01:00", "validUntil": "2029-01-02T09:00:00+01:00"}
    setup = {"workflows": {"duty": {"referencePlans": [plan, {**plan, "objectId": "PORT-GATE-B", "planId": "PLAN-QUAY-8"}]}}}
    (files / "duty.json").write_text(json.dumps(setup))
    (tmp_path / "project-assets.json").write_text(json.dumps({"QUAY": {"scopedAssets": [
        {"assetId": "PROJECT-SETUP", "version": "shift.7", "file": "duty.json"}
    ]}}))
    token = secrets.token_urlsafe(24)
    headers = {"Authorization": f"Bearer {token}", "X-IS3-Project": "QUAY"}
    query = {"event_id": "E-A", "object_id": "PORT-GATE-A", "hazard": "SURGE", "as_of": "2029-01-02T08:40:00+01:00"}
    with TestClient(MODULE.create_app(tmp_path, tmp_path / "plans.sqlite", token)) as api:
        path = PREFIX + "/knowledge/matches"
        assert api.post(path, headers=headers, json=query).json()["items"][0]["plan_id"] == "PLAN-QUAY-7"
        assert api.post(path, headers=headers, json={**query, "object_id": "PORT-GATE-B"}).json()["items"][0]["plan_id"] == "PLAN-QUAY-8"
        assert api.post(path, headers=headers, json={**query, "as_of": "2029-01-02T08:00:00Z"}).json()["status"] == "expired"
        assert api.post(path, headers={**headers, "X-IS3-Project": "RIVER"}, json=query).json()["status"] == "noMatch"


def test_enforces_snake_case_and_isolates_project_task_keys(setup):
    client, headers, _ = setup
    request = sample("requests/proSubmit.json")
    bridge_headers = {**headers, "X-IS3-Project": "PRJ-BRIDGE"}
    legacy_headers = {**headers, "X-IS3-Project": "TJ-DEMO"}
    with client() as api:
        assert api.post(PREFIX + "/tasks", headers=headers, json=MODULE.camel_case(request)).status_code == 422
        assert api.post(PREFIX + "/tasks", headers=bridge_headers, json=request).status_code == 403
        assert api.post(PREFIX + "/tasks", headers=headers, json=request).status_code == 202
        assert api.get(PREFIX + "/tasks/W01", headers=bridge_headers).status_code == 404
        assert api.get(PREFIX + "/tasks/by-request/W01-v1", headers=bridge_headers).status_code == 404
        for scoped in (headers, legacy_headers):
            assert api.post(PREFIX + "/tasks", headers=scoped, json=request).json()["task_id"] == "W01"


def test_bridge_accepts_its_own_display_geometry_only(setup):
    client, headers, _ = setup
    headers = {**headers, "X-IS3-Project": "PRJ-BRIDGE"}
    files = approved_files("PRJ-BRIDGE")
    run = sample("requests/bridge.json")
    inputs = [{key: value for key, value in files[(asset["assetId"], asset["version"])].items() if key != "file"}
              for asset in run["inputs"]]
    request = MODULE.snake_case({"requestKey": "bridge-only", "run": run, "inputFiles": inputs})
    legacy = next(item for item in sample("assets.json") if item["assetId"] == "DISPLAY")
    shatin = approved_files("PRJ-SHATIN")[("DISPLAY", "1")]
    with client() as api:
        for other in (legacy, shatin):
            replaced = {**request, "input_files": [request["input_files"][0],
                {key: value for key, value in MODULE.snake_case(other).items() if key != "file"}]}
            response = api.post(PREFIX + "/tasks", headers=headers, json=replaced)
            assert response.status_code == 422
            assert response.json()["fields"] == ["DISPLAY"]
        assert api.post(PREFIX + "/tasks", headers=headers, json=request).status_code == 202


def test_preserves_pre_upgrade_sidecar_task_lookup(tmp_path):
    db = tmp_path / "legacy.sqlite"
    manifest = sample("example-manifest.json")
    now = datetime(2026, 11, 25, tzinfo=timezone.utc)
    with sqlite3.connect(db) as table:
        table.execute("""CREATE TABLE task (request_key TEXT PRIMARY KEY, fingerprint TEXT NOT NULL,
            task_id TEXT UNIQUE NOT NULL, service_version TEXT NOT NULL, submitted_at REAL NOT NULL, manifest_json TEXT NOT NULL)""")
        table.execute("INSERT INTO task VALUES (?,?,?,?,?,?)",
                      ("old-request", "old-hash", "W01", "demo.1", now.timestamp() - 2, json.dumps(manifest)))
    token = secrets.token_urlsafe(24)
    url = PREFIX + "/tasks/W01/results"
    with TestClient(MODULE.create_app(SAMPLES, db, token, lambda: now)) as api:
        headers = {"Authorization": f"Bearer {token}", "X-IS3-Project": "TJ-DEMO"}
        assert api.get(url, headers=headers).json() == MODULE.snake_case([manifest])
        assert api.get(url, headers={**headers, "X-IS3-Project": "PRJ-SHATIN"}).status_code == 404


def test_published_context_replays_a_renamed_project_with_versioned_role_bindings(setup):
    client, headers, clock = setup
    project = "DELTA-NEW"
    header = {**headers, "X-IS3-Project": project}
    run = MODULE.snake_case(sample("requests/bridge.json"))
    run.update(run_id="run-delta", object_id="concourse", event_id="shift-4")
    originals = approved_files("PRJ-BRIDGE")

    def rename(source, name):
        return {**{k: v for k, v in MODULE.snake_case(source).items() if k != "file"},
                "asset_id": name, "version": "seven"}

    inputs = []
    input_roles = []
    for i, ref in enumerate(run["inputs"]):
        file = rename(originals[(ref["asset_id"], ref["version"])], f"survey-{i}")
        inputs.append(file)
        input_roles.append({"role": ref["asset_id"], "asset_id": file["asset_id"], "version": "seven"})
    run["inputs"] = [{"asset_id": f["asset_id"], "version": f["version"]} for f in inputs]
    output = []
    output_roles = []
    times = ["2028-01-10T23:57:00+08:00", "2028-01-11T00:09:00+08:00"]
    for i, frame in enumerate(sample("manifest-bridge.json")["files"]):
        ref = frame["file"]
        file = rename(originals[(ref["assetId"], ref["version"])], f"shift-file-{i}")
        output.append(file)
        output_roles.append({"role": f"{ref['assetId']}@{ref['version']}#{i + 1}", "asset_id": file["asset_id"], "version": "seven",
                             "simulation_time": times[i]})
    context = {"project_id": project, "configuration_version": "rev-3", "service_id": run["service_id"],
               "service_version": run["service_version"], "object_id": run["object_id"], "result_id": "reading-set",
               "source_schema": 2, "input_roles": input_roles, "output_files": output, "output_roles": output_roles}
    request = {"request_key": "local-1", "run": run, "input_files": inputs, "execution_context": context}
    with client() as api:
        url = PREFIX + "/tasks"
        assert api.post(url, headers=headers, json=request).status_code == 403
        assert api.post(url, headers=header, json={**request, "execution_context": {**context, "input_roles": []}}).status_code == 422
        first = api.post(url, headers=header, json=request)
        assert first.status_code == 202, first.text
        task = first.json()["task_id"]
        assert api.post(url, headers=header, json=request).json()["task_id"] == task
        clock[0] += timedelta(seconds=1)
        manifest = api.get(f"{url}/{task}/results", headers=header).json()[0]
        assert (manifest["object_id"], manifest["result_id"]) == ("concourse", "reading-set")
        assert [r["file"]["asset_id"] for r in manifest["files"]] == ["shift-file-0", "shift-file-1"]
        assert [r["simulation_time"] for r in manifest["files"]] == times
        assert api.get(f"{url}/{task}/results", headers=headers).status_code == 404


def test_signed_threshold_registration_controls_input_result_and_colours(setup):
    client, headers, _ = setup
    project = {**headers, "X-IS3-Project": "SLOPE-TEST"}
    spec = {**sample("requests/proRegisterAlgorithm.json"), "service_id": "settlement", "service_version": "2028a",
            "implementation": "numeric_threshold", "object_ids": ["surface"],
            "param_mapping": {"objectId": "meterId", "value": "settlement", "threshold": "limit", "time": "observed"},
            "result_metadata": {"model_version": "survey-6", "grid_version": "grid-3", "spatial_ref": "LOCAL",
                                "vertical_datum": "WEST", "unit": "mm"},
            "threshold_output": {"quantity": "verticalSettlement", "comparison": "lte",
                                 "alert_color": "#A31144", "normal_color": "#167D5A"}}
    request = {"request_key": "k", "object_scope": "surface", "service_version": "2028a",
               "plugin_data_config": {"limit": -2},
               "pre_data": [{"meterId": ident, "settlement": value, "observed": "2028-01-01T10:00:00Z"}
                            for ident, value in (("east", -2), ("west", 0))]}
    with client() as api:
        register = PREFIX + "/algorithms/register"
        assert api.post(register, headers=project, json={k: v for k, v in spec.items() if k != "threshold_output"}).status_code == 422
        assert api.post(register, headers=project, json=spec).status_code == 201
        reply = api.post(PREFIX + "/algorithms/settlement/invoke-mock", headers=project, json=request)
        assert reply.status_code == 200, reply.text
        manifest = reply.json()["manifest"]
        assert (manifest["quantity"], manifest["unit"], manifest["index"]["value_key"]) == ("verticalSettlement", "mm", "value")
        assert reply.json()["alarm_count"] == 1
    descriptor = MODULE.AlgorithmRegistration.model_validate(spec)
    _, data = MODULE.threshold_table(None, descriptor, MODULE.TabularRequest.model_validate(request), None, "test")
    rows = json.loads(data)["items"]
    assert [(row["value"], row["color"]) for row in rows] == [(-2, "#A31144"), (0, "#167D5A")]


def test_project_hazard_terms_override_fixture_aliases():
    terms = {"hazards": [{"code": "slope", "labelZh": "滑坡", "labelEn": "Landslide", "aliases": ["slope slip"]}]}
    assert MODULE.normalize_hazard(" LANDSLIDE ", terms) == MODULE.normalize_hazard("滑坡", terms) == "slope"
    assert MODULE.normalize_hazard("暴雨内涝", {"hazards": []}) == "暴雨内涝"
