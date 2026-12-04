import io
import json
from datetime import datetime
from decimal import Decimal
from pathlib import Path
from uuid import uuid4

from fastapi.testclient import TestClient

from app import main


client = TestClient(main.app)
SAMPLES = Path(__file__).resolve().parents[3] / "samples"


def test_six_water_gauge_frames_and_reuse_the_same_template():
    frames = [json.loads(line) for line in (SAMPLES / "telemetry.ndjson").read_text(encoding="utf-8").splitlines()]
    seen = {}
    latest = {}
    statuses = []
    values = []
    for frame in frames:
        channel = frame["deviceId"], frame["channel"]
        time = datetime.fromisoformat(frame["sampledAt"])
        key = channel, frame["seq"], time
        classification = None
        if key in seen:
            classification = "duplicate" if seen[key] == frame["payload"] else "conflict"
        response = client.post("/internal/v1/telemetry/convert", json={
            "field": "depth_mm", "factor": "0.001", "offset": "0",
            "sampled_at": time.isoformat(), "raw_payload": frame["payload"],
            "latest_sampled_at": latest[channel].isoformat() if channel in latest else None,
            "same_key": classification,
        })
        if classification == "conflict":
            assert response.status_code == 409
            statuses.append("conflict")
            continue
        assert response.status_code == 200
        body = response.json()
        statuses.append(body["outcome"])
        if body["outcome"] != "duplicate":
            seen[key] = frame["payload"]
            latest[channel] = max(time, latest.get(channel, time))
            values.append(None if body["value_si"] is None else Decimal(body["value_si"]))

    assert statuses == ["stored", "duplicate", "conflict", "late", "missing", "stored"]
    assert values == [Decimal("0.120"), Decimal("0.090"), None, Decimal("0.080")]


def test_rejects_malformed_and_camel_case_control_payload():
    sample = {"field": "depth_mm", "factor": "0.001", "offset": "0",
              "sampled_at": "2026-11-16T08:15:00+08:00", "raw_payload": {"depth_mm": True}}
    assert client.post("/internal/v1/telemetry/convert", json=sample).status_code == 422
    sample["sampledAt"] = sample.pop("sampled_at")
    assert client.post("/internal/v1/telemetry/convert", json=sample).status_code == 422


def test_validates_twin_dispatch_without_pretending_to_reach_suitgp():
    dispatch = {"gateway_id": "GW-CPP-01", "device_id": "DEV-01", "channel_code": "h",
                "point_id": "PT-01", "site_mode": "fixed", "unit_factor": "0.001"}
    response = client.post("/internal/v1/twin-bindings/validate", json=dispatch)
    assert response.status_code == 200
    assert response.json() == dispatch
    dispatch["site_mode"] = "elsewhere"
    assert client.post("/internal/v1/twin-bindings/validate", json=dispatch).status_code == 422


def test_gateway_honors_site_and_project_before_forwarding(monkeypatch):
    synthetic = uuid4().hex
    monkeypatch.setenv("IS3_IOT_PROJECT_ID", "TJ-DEMO")
    monkeypatch.setenv("IS3_GATEWAY_ID", "GW-CPP-01")
    monkeypatch.setenv("IS3_SITE", "vehicle")
    monkeypatch.setenv("IS3_IOT_ADAPTER_TOKEN", synthetic)
    monkeypatch.delenv("IS3_IOT_ADAPTER_TOKEN_FILE", raising=False)
    monkeypatch.setenv("IS3_PLATFORM_BASE_URL", "http://localhost:28381")
    request_count = 0

    def forward(request, *, timeout):
        nonlocal request_count
        request_count += 1
        assert request.full_url == "http://localhost:28381/poc/v1/observations"
        assert request.get_header("Authorization") == f"Bearer {synthetic}"
        assert request.get_header("X-is3-gateway-received-at") == "2026-11-16T00:15:01+00:00"
        assert json.loads(request.data) == {
            "deviceId": "DEV-01", "channel": "h", "seq": 17, "sampledAt": "2026-11-16T08:15:00+08:00",
            "payload": {"depth_mm": 120},
        }
        return io.BytesIO(b'{"pointId":"PT-01","outcome":"stored"}')

    monkeypatch.setattr(main.direct_http, "open", forward)
    frame = {"project_id": "TJ-DEMO", "site_id": "fixed", "gateway_id": "GW-CPP-01", "device_code": "DEV-01",
             "channel_code": "h", "seq_no": 17, "sampled_at": "2026-11-16T08:15:00+08:00",
             "received_at": "2026-11-16T00:15:01Z", "raw_payload": {"depth_mm": 120}}
    assert client.post("/internal/v1/frames", json=frame).status_code == 403
    assert client.post("/internal/v1/frames", json={**frame, "site_id": "vehicle", "project_id": "unknown"}).status_code == 403
    response = client.post("/internal/v1/frames", json={**frame, "site_id": "vehicle"})
    assert response.status_code == 200
    assert response.json() == {"pointId": "PT-01", "outcome": "stored"}
    assert client.post("/internal/v1/frames", json={**frame, "site_id": "vehicle", "gateway_id": "unassigned"}).status_code == 403
    monkeypatch.delenv("IS3_IOT_PROJECT_ID")
    assert client.post("/internal/v1/frames", json={**frame, "site_id": "vehicle"}).status_code == 503
    assert request_count == 1


def test_mqtt_topic_can_wait_for_registration_or_activation(monkeypatch):
    from types import SimpleNamespace
    from fastapi import HTTPException
    import pytest

    states = []
    def read(query, args):
        assert args == ("PROJECT", "local-broker", "1884")
        return SimpleNamespace(fetchall=lambda: states)
    connection = SimpleNamespace(execute=read, close=lambda: None)
    monkeypatch.setenv("MQTT_BROKER_URL", "mqtt://local-broker:1884")
    monkeypatch.setattr(main.psycopg, "connect", lambda **kwargs: connection)
    for expected, rows in (("TOPIC_NOT_REGISTERED", []), ("TASK_OFFLINE", [("sensors/+", "stopped")])):
        states[:] = rows
        with pytest.raises(HTTPException) as caught:
            main.require_online_topic("PROJECT", "sensors/depth")
        assert caught.value.status_code == 425
        assert caught.value.detail["code"] == expected
    states[:] = [("sensors/#", "online")]
    main.require_online_topic("PROJECT", "sensors/depth", ("local-broker", 1884))
    main.require_online_topic("PROJECT", "sensors")
    with pytest.raises(HTTPException) as malformed:
        main.require_online_topic("PROJECT", "#")
    assert malformed.value.status_code == 422


def test_subscription_wildcards_and_feedback_lease(tmp_path):
    from app.mqtt_control import broker_address, matches_topic, read_feedback
    assert matches_topic("sensors/+/reading", "sensors//reading")
    assert not matches_topic("sensors/+", "sensors/a/reading")
    assert not matches_topic("#", "$SYS/count")
    assert matches_topic("$SYS/#", "$SYS/count")
    assert broker_address("mqtt://LAN-BROKER:1884") == ("lan-broker", 1884)
    assert broker_address("mqtt://user@host") is None
    station = dict(project="water", site="fixed", gateway="test")
    tasks = [dict(id="east", generation=2, state="online")]
    (tmp_path / "actual.json").write_text(json.dumps(dict(time=100, station=station, tasks=tasks)))
    assert read_feedback(tmp_path, station, 101) == (100, tasks)
    assert read_feedback(tmp_path, station, 131) == (0, [])
    assert read_feedback(tmp_path, {**station, "project": "other"}, 101) == (0, [])
