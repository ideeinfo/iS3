"""通过正常登录会话读取确定的 64 KiB 区间，每段与本地原件逐字节比对。"""
import argparse
import hashlib
import http.client
from http.cookies import SimpleCookie
import json
import math
import os
from pathlib import Path
import statistics
import time
from urllib.parse import quote, urlsplit


def measure(origin, project, asset, source):
    parsed = urlsplit(origin)
    if parsed.scheme == "https":
        client = http.client.HTTPSConnection(parsed.hostname, parsed.port, timeout=45)
    elif parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost"):
        client = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=45)
    else:
        raise ValueError("请使用 HTTPS 或本机回环地址")
    size, block = source.stat().st_size, 65536
    if size <= block:
        raise ValueError("测量原件必须大于一个分段")
    with source.open("rb") as stream:
        source_hash = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            source_hash.update(chunk)
    samples = []
    try:
        credentials = {"mode": "password", "username": os.environ.get("IS3_BENCH_USER", "admin"),
                       "password": os.environ["IS3_AUTH_SEED_PASSWORD"], "projectId": project, "role": "integrator"}
        client.request("POST", "/poc/v1/auth/login", json.dumps(credentials),
                       {"Content-Type": "application/json", "Origin": origin})
        login = client.getresponse()
        login.read()
        cookies = SimpleCookie()
        for key, value in login.getheaders():
            if key.lower() == "set-cookie":
                cookies.load(value)
        if login.status != 200 or not cookies:
            raise RuntimeError(f"登录失败，HTTP {login.status}")
        session = "; ".join(f"{k}={v.value}" for k, v in cookies.items())
        path = f"/poc/v1/assets/{quote(asset, safe='')}/versions/1/content"
        with source.open("rb") as stream:
            for i in range(17):
                start = i * 2241371 % (size - block)
                end = start + block - 1
                before = time.perf_counter()
                client.request("GET", path, headers={"Cookie": session, "Range": f"bytes={start}-{end}"})
                response = client.getresponse()
                data = response.read()
                elapsed = (time.perf_counter() - before) * 1000
                stream.seek(start)
                if (response.status != 206 or response.getheader("Content-Range") != f"bytes {start}-{end}/{size}"
                        or len(data) != block or data != stream.read(block)):
                    raise ValueError(f"分段 {i + 1} 校验失败，HTTP {response.status}")
                samples.append({"offset": start, "ms": round(elapsed, 2), "status": response.status})
    finally:
        client.close()
    warm = sorted(s["ms"] for s in samples[1:])
    return {"origin": origin, "project": project, "asset": asset, "sourceSha256": source_hash.hexdigest(),
            "sourceBytes": size, "rangeBytes": block, "samples": samples, "firstMs": samples[0]["ms"],
            "warmMedianMs": statistics.median(warm), "warmP95Ms": warm[math.ceil(.95 * len(warm)) - 1]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("origin")
    parser.add_argument("project")
    parser.add_argument("asset")
    parser.add_argument("source", type=Path)
    args = parser.parse_args()
    print(json.dumps(measure(args.origin, args.project, args.asset, args.source), indent=2))
