"""Exchange project listener assignments and broker acknowledgements with the local gateway."""

import json
import logging
import os
import time
from contextlib import asynccontextmanager
from pathlib import Path
from threading import Event, Thread
from urllib.parse import urlsplit

import psycopg

LEASE_SECONDS = 30
LOG = logging.getLogger(__name__)


def broker_address(url):
    try:
        address = urlsplit(url if "://" in url else "mqtt://" + url)
        if address.scheme != "mqtt" or not address.hostname or address.username is not None or address.password is not None:
            return None
        if address.path or address.query or address.fragment:
            return None
        port = address.port if address.port is not None else 1883
        return (address.hostname.lower(), port) if port else None
    except ValueError:
        return None


def allowed_brokers():
    entries = [os.getenv("MQTT_BROKER_URL", ""), *os.getenv("IS3_MQTT_ALLOWED_BROKERS", "").split(",")]
    return {address for entry in entries if (address := broker_address(entry.strip()))}


def matches_topic(pattern, topic):
    if not pattern or not topic or ("#" in topic or "+" in topic):
        return False
    if topic.startswith("$") and pattern[0] in ("#", "+"):
        return False
    levels = topic.split("/")
    parts = pattern.split("/")
    for i, part in enumerate(parts):
        if part == "#":
            return i == len(parts) - 1
        if i >= len(levels) or (part != "+" and part != levels[i]):
            return False
    return len(parts) == len(levels)


def read_feedback(directory, station, now):
    try:
        message = json.loads((directory / "actual.json").read_bytes())
        stamp = message["time"]
        if message["station"] == station and isinstance(stamp, int) and now - LEASE_SECONDS < stamp <= now + 2:
            return stamp, message["tasks"]
    except (OSError, ValueError, TypeError, KeyError):
        pass
    return 0, []


def sync_tasks(directory, station, allowed):
    now = int(time.time())
    stamp, feedback = read_feedback(directory, station, now)
    tasks = []
    with psycopg.connect(connect_timeout=2) as db:
        records = db.execute("""
            SELECT task_code, listener_generation, endpoint_json::jsonb FROM iot_task
            WHERE project_id=%s AND protocol='mqtt' AND state='online' ORDER BY task_code
            """, (station["project"],)).fetchall()
        for ident, generation, endpoint in records:
            address = str(endpoint.get("host", "")).lower(), endpoint.get("port")
            tasks.append(dict(id=ident, generation=generation, host=address[0], port=address[1],
                              topic=endpoint.get("topic", ""), allowed=address in allowed))
        for receipt in feedback:
            if receipt.get("state") not in ("pending", "online", "failed"):
                continue
            db.execute("""
                UPDATE iot_task SET listener_status=%s, listener_seen_at=to_timestamp(%s)
                WHERE project_id=%s AND task_code=%s AND listener_generation=%s AND state='online'
                  AND protocol='mqtt' AND (listener_seen_at IS NULL OR listener_seen_at < to_timestamp(%s))
                """, (receipt["state"], stamp, station["project"], receipt["id"], receipt["generation"], stamp))
    temp = directory / "desired.tmp"
    temp.write_text(json.dumps(dict(station=station, time=now, tasks=tasks), ensure_ascii=False), encoding="utf-8")
    temp.replace(directory / "desired.json")


def run_sync(directory, station, stopped):
    allowed = allowed_brokers()
    was_available = True
    while not stopped.is_set():
        try:
            sync_tasks(directory, station, allowed)
            was_available = True
        except (OSError, psycopg.Error, ValueError, KeyError, TypeError):
            if was_available:
                LOG.warning("MQTT listener configuration is temporarily unavailable")
            was_available = False
        stopped.wait(2)


@asynccontextmanager
async def listener_lifespan(_app):
    path = os.getenv("IS3_MQTT_CONTROL_DIR")
    station = {"project": os.getenv("IS3_IOT_PROJECT_ID"), "gateway": os.getenv("IS3_GATEWAY_ID"),
               "site": os.getenv("IS3_SITE", "fixed")}
    stopped = Event()
    thread = None
    if path and all(station.values()):
        thread = Thread(target=run_sync, args=(Path(path), station, stopped), daemon=True)
        thread.start()
    try:
        yield
    finally:
        stopped.set()
        if thread is not None:
            thread.join(timeout=4)
