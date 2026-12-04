"""在本机沙箱同步提交三个独立项目的运行，用服务端审计时刻测量实际排队和受理时间。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
import http.client
from http.cookies import SimpleCookie
import json
import math
import os
from statistics import median
from threading import Barrier
import time
from urllib.parse import urlsplit
from uuid import uuid4

CASES = {
    "PRJ-SHATIN": ("AREA-01", "A04-M-01", "demo.1", ["RAIN", "TERRAIN", "DRAIN"]),
    "PRJ-BRIDGE": ("BRG-01", "ALGO-BRIDGE-CRACK", "mock.1", []),
    "PRJ-SIPING": ("AREA-SPL", "ALGO-BLDG-ENERGY", "mock.1", []),
}


def request(origin, headers, path, data=None):
    url = urlsplit(origin)
    if url.hostname not in {"127.0.0.1", "localhost"} or url.scheme != "http":
        raise ValueError("并发调度样本只投递本机测试栈")
    connection = http.client.HTTPConnection(url.hostname, url.port, timeout=20)
    try:
        connection.request("GET" if data is None else "POST", "/poc/v1" + path,
                           json.dumps(data) if data is not None else None,
                           dict(headers, Origin=origin, **{"Content-Type": "application/json"}))
        response = connection.getresponse()
        result = json.loads(response.read())
        if response.status >= 400:
            raise RuntimeError(f"{path} HTTP {response.status} {result.get('code')} {result.get('message')}")
        return result, response.getheaders()
    finally:
        connection.close()


def session(origin, project, role):
    values, fields = request(origin, {}, "/auth/login", {"mode": "password", "username": "admin", "role": role,
                             "password": os.environ["IS3_AUTH_SEED_PASSWORD"], "projectId": project})
    cookies = SimpleCookie()
    for name, val in fields:
        if name.lower() == "set-cookie":
            cookies.load(val)
    return {"Cookie": "; ".join(k + "=" + v.value for k, v in cookies.items()),
            "X-IS3-Session-Context": ":".join(values[k] for k in ("accountId", "projectId", "role"))}


def measure(origin, rounds, per_project):
    prefix = "PERF-" + uuid4().hex[:12].upper()
    clock = "2026-11-16T08:00:00+08:00"
    auth = {}
    for project, (obj, *_) in CASES.items():
        event = prefix + "-E-" + project
        duty = session(origin, project, "duty")
        request(origin, dict(duty, **{"Idempotency-Key": event}), "/events",
                {"eventId": event, "objectId": obj, "source": "sandboxNotice", "sourceTime": clock, "summary": "并发基线样本"})
        auth[project] = session(origin, project, "research")
    samples = []
    for n in range(rounds):
        jobs = [(p, i) for i in range(per_project) for p in CASES]
        barrier = Barrier(len(jobs))

        def submit(job):
            p, i = job
            obj, service, version, files = CASES[p]
            run = f"{prefix}-{p}-{n}-{i}"
            body = {"runId": run, "eventId": prefix + "-E-" + p, "serviceId": service, "serviceVersion": version,
                    "objectId": obj, "scenarioStart": clock, "snapshotId": run,
                    "inputs": [{"assetId": v, "version": "1"} for v in files]}
            barrier.wait(timeout=10)
            started = time.perf_counter()
            state, _ = request(origin, dict(auth[p], **{"Idempotency-Key": run}), "/runs", body)
            if state["compute"] not in {"submitting", "accepted", "running", "succeeded"}:
                raise ValueError(f"{run} 未进入调度队列 {state['compute']}")
            return p, run, round((time.perf_counter() - started) * 1000, 2)

        with ThreadPoolExecutor(max_workers=len(jobs)) as workers:
            pending = list(workers.map(submit, jobs))
        deadline = time.monotonic() + 60
        while pending and time.monotonic() < deadline:
            for item in list(pending):
                p, run, submit_ms = item
                replay, _ = request(origin, auth[p], "/runs/" + run + "/replay")
                stamps = {e["action"]: datetime.fromisoformat(e["at"].replace("Z", "+00:00")) for e in replay["timeline"]}
                if "analysis.failed" in stamps:
                    raise RuntimeError(f"{run} 调度或计算失败")
                if "analysis.accepted" not in stamps:
                    continue
                first, last = stamps["analysis.submitting"], stamps["analysis.accepted"]
                samples.append({"project": p, "round": n + 1, "runId": run, "submitHttpMs": submit_ms,
                                "queuedAt": first.isoformat(), "acceptedAt": last.isoformat(),
                                "dispatchMs": round((last-first).total_seconds()*1000, 2)})
                pending.remove(item)
            if pending:
                time.sleep(.2)
        if pending:
            raise TimeoutError(f"尚有 {len(pending)} 个运行没有专业服务受理记录")
    summary = {}
    for p in CASES:
        times = sorted(s["dispatchMs"] for s in samples if s["project"] == p)
        summary[p] = {"count": len(times), "medianMs": median(times), "p95Ms": times[math.ceil(.95*len(times))-1], "maxMs": times[-1]}
    return {"scenario": "three-project-dispatch", "origin": origin, "rounds": rounds, "perProjectPerRound": per_project,
            "metric": "analysis.submitting → analysis.accepted（服务端审计）", "summary": summary, "samples": samples}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--origin", default="http://127.0.0.1:28680")
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--per-project", type=int, default=4)
    args = parser.parse_args()
    if not (1 <= args.rounds <= 10 and 1 <= args.per_project <= 10):
        parser.error("参数取值范围均为 1 至 10")
    print(json.dumps(measure(args.origin, args.rounds, args.per_project), ensure_ascii=False, indent=2))
