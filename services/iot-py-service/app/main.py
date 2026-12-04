"""Control-plane adapter for the PoC gateway and the Java observation store."""

import json
import os
from contextlib import closing
from datetime import datetime
from decimal import Decimal, DecimalException, InvalidOperation
from pathlib import Path
from typing import Annotated, Any, Literal
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener

import psycopg
from fastapi import FastAPI, Header, HTTPException
from pydantic import AwareDatetime, BaseModel, ConfigDict, Field

from .mqtt_control import broker_address, listener_lifespan, matches_topic

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None, lifespan=listener_lifespan)
direct_http = build_opener(ProxyHandler({}))
Site = Literal["fixed", "vehicle"]
Label = Annotated[str, Field(min_length=1, max_length=300)]
FiniteDecimal = Annotated[Decimal, Field(allow_inf_nan=False)]


class ClosedModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class MqttSource(ClosedModel):
    host: Label
    port: Annotated[int, Field(ge=1, le=65535)]
    topic: Annotated[str, Field(min_length=1, max_length=1000)]


class TelemetryFrame(ClosedModel):
    project_id: Label
    site_id: Site
    gateway_id: Label
    mqtt_source: MqttSource | None = None
    device_code: Label
    channel_code: Label
    seq_no: Annotated[int, Field(strict=True, ge=0, le=2_147_483_647)]
    sampled_at: AwareDatetime
    received_at: AwareDatetime
    raw_payload: dict[str, Any]


class ConversionRequest(ClosedModel):
    field: Label
    factor: FiniteDecimal
    offset: FiniteDecimal
    sampled_at: AwareDatetime
    raw_payload: dict[str, Any]
    latest_sampled_at: AwareDatetime | None = None
    same_key: Literal["duplicate", "conflict"] | None = None


class ConversionResult(ClosedModel):
    outcome: Literal["stored", "missing", "late", "duplicate"]
    raw_value: Decimal | None = None
    value_si: Decimal | None = None


class DispatchRequest(ClosedModel):
    gateway_id: Label
    device_id: Label
    channel_code: Label
    point_id: Label
    site_mode: Site
    unit_factor: FiniteDecimal | None = None


@app.get("/health/ready")
def ready():
    return {"status": "ready"}


@app.post("/internal/v1/telemetry/convert", response_model=ConversionResult)
def convert(message: ConversionRequest):
    if message.same_key == "conflict":
        raise HTTPException(status_code=409, detail="Conflicting telemetry payload")
    if message.same_key == "duplicate":
        return ConversionResult(outcome="duplicate")

    raw = message.raw_payload.get(message.field)
    if raw is None:
        return ConversionResult(outcome="missing")
    if isinstance(raw, bool) or not isinstance(raw, (int, float, str)):
        raise HTTPException(status_code=422, detail="Telemetry value must be numeric or null")
    try:
        raw_value = Decimal(str(raw))
        value = raw_value * message.factor + message.offset
        if not _representable(raw_value) or not _representable(value):
            raise InvalidOperation
    except DecimalException as error:
        raise HTTPException(status_code=422, detail="Telemetry value is outside the supported range") from error

    latest: datetime | None = message.latest_sampled_at
    outcome = "late" if latest is not None and message.sampled_at < latest else "stored"
    return ConversionResult(outcome=outcome, raw_value=raw_value, value_si=value)


def _representable(number: Decimal) -> bool:
    return number.is_finite() and (number.is_zero() or -307 <= number.adjusted() <= 307)


@app.post("/internal/v1/twin-bindings/validate", response_model=DispatchRequest)
def validate_dispatch(command: DispatchRequest):
    # Validation is stateless. Java commits the configuration, tasks and marker together.
    return command


def adapter_credential() -> str:
    token_path = os.getenv("IS3_IOT_ADAPTER_TOKEN_FILE")
    try:
        if token_path:
            token = Path(token_path).read_text(encoding="utf-8").strip()
        else:
            token = os.getenv("IS3_IOT_ADAPTER_TOKEN", "").strip()
    except OSError as error:
        raise HTTPException(status_code=503, detail="Gateway adapter credential is unavailable") from error
    if not token or any(character.isspace() for character in token):
        raise HTTPException(status_code=503, detail="Gateway adapter credential is unavailable")
    return token


def require_online_topic(project: str, topic: str, address: tuple[str, int] | None = None) -> None:
    if not topic or len(topic) > 1000 or any(c in topic for c in ("+", "#", "\x00")):
        raise HTTPException(status_code=422, detail="Invalid source MQTT topic")
    # Version-one spool entries record only the topic and came from the station's provisioned broker.
    source = address or broker_address(os.getenv("MQTT_BROKER_URL", ""))
    try:
        with closing(psycopg.connect(connect_timeout=2, autocommit=True)) as db:
            rows = db.execute("""
                SELECT endpoint_json::jsonb->>'topic', state FROM iot_task WHERE project_id=%s AND protocol='mqtt'
                  AND lower(endpoint_json::jsonb->>'host')=%s AND endpoint_json::jsonb->>'port'=%s
                """, (project, source[0] if source else None, str(source[1]) if source else None)).fetchall()
    except psycopg.Error as error:
        raise HTTPException(status_code=503, detail="MQTT task registry is unavailable") from error
    states = [state for pattern, state in rows if matches_topic(pattern, topic)]
    if "online" not in states:
        reason = "TASK_OFFLINE" if states else "TOPIC_NOT_REGISTERED"
        raise HTTPException(status_code=425, detail={"code": reason}, headers={"Retry-After": "5"})


@app.post("/internal/v1/frames")
def ingest_frame(frame: TelemetryFrame, source_topic: Annotated[str | None, Header(alias="X-Iot-Mqtt-Topic")] = None):
    expected_project = os.getenv("IS3_IOT_PROJECT_ID")
    expected_gateway = os.getenv("IS3_GATEWAY_ID")
    if not expected_project or not expected_gateway:
        raise HTTPException(status_code=503, detail="Station project and gateway assignment required")
    expected_site = os.getenv("IS3_SITE", "fixed")
    if (frame.project_id, frame.site_id, frame.gateway_id) != (expected_project, expected_site, expected_gateway):
        raise HTTPException(status_code=403, detail="Frame does not belong to this project and site")
    if frame.mqtt_source is not None:
        source = frame.mqtt_source
        require_online_topic(frame.project_id, source.topic, (source.host.lower(), source.port))
    elif source_topic is not None:
        require_online_topic(frame.project_id, source_topic)
    destination = os.getenv("IS3_PLATFORM_BASE_URL", "http://is3-base-api:8080").rstrip("/")
    payload = {
        "deviceId": frame.device_code,
        "channel": frame.channel_code,
        "seq": frame.seq_no,
        "sampledAt": frame.sampled_at.isoformat(),
        "payload": frame.raw_payload,
    }
    request = Request(f"{destination}/poc/v1/observations", json.dumps(payload).encode("utf-8"), {
        "Content-Type": "application/json",
        "Authorization": f"Bearer {adapter_credential()}",
        "X-Is3-Gateway-Received-At": frame.received_at.isoformat(),
    }, method="POST")
    try:
        with direct_http.open(request, timeout=3) as response:
            result = json.load(response)
    except HTTPError as error:
        code = error.code if error.code in (409, 422) else 503
        raise HTTPException(status_code=code, detail="Platform rejected the gateway observation") from error
    except (URLError, TimeoutError, ValueError) as error:
        raise HTTPException(status_code=503, detail="Platform observation service is unavailable") from error
    if not isinstance(result, dict) or result.get("outcome") not in ("stored", "late", "duplicate", "missing"):
        raise HTTPException(status_code=503, detail="Invalid platform response")
    return result
