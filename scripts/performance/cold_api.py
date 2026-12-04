"""用本地回测栈的独立 API 进程测首读，原进程和生产缓存保持在线。"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.error
import urllib.request
import uuid

from ranges import measure


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("source", type=Path)
    p.add_argument("--container", default="is3-config-guide-local-is3-base-api-1")
    p.add_argument("--project", required=True)
    p.add_argument("--asset", required=True)
    p.add_argument("--trials", type=int, default=3)
    args = p.parse_args()
    info = json.loads(subprocess.check_output(["docker", "inspect", args.container]))[0]
    if ("local" not in info["Config"]["Labels"].get("com.docker.compose.project", "")
            or not 1 <= args.trials <= 10 or len(info["NetworkSettings"]["Networks"]) != 1):
        p.error("请选择单网络的本地回测栈，重复 1–10 轮")
    env = os.environ.copy()
    supplied = {}
    image = json.loads(subprocess.check_output(["docker", "image", "inspect", info["Image"]]))[0]
    defaults = set(image["Config"].get("Env") or [])
    for pair in info["Config"]["Env"]:
        if pair in defaults:
            continue
        key, _, value = pair.partition("=")
        supplied[key] = value
    supplied["IS3_SEED_ENABLED"] = "false"
    env.update(supplied)
    network = next(iter(info["NetworkSettings"]["Networks"]))
    results = []
    for _ in range(args.trials):
        name = "is3-perf-api-" + uuid.uuid4().hex[:12]
        command = ["docker", "run", "-d", "--name", name, "--network", network, "--volumes-from",
                   args.container + ":ro", "--cpus", str(info["HostConfig"]["NanoCpus"] / 1e9),
                   "--memory", str(info["HostConfig"]["Memory"]), "-p", "127.0.0.1::8080"]
        for key in supplied:
            command += ["-e", key]
        subprocess.run(command + [info["Image"]], env=env, stdout=subprocess.DEVNULL, check=True)
        try:
            port = subprocess.check_output(["docker", "port", name, "8080/tcp"], text=True).strip().split(":")[-1]
            origin = "http://127.0.0.1:" + port
            for attempt in range(180):
                try:
                    with urllib.request.urlopen(origin + "/actuator/health", timeout=2):
                        break
                except OSError:
                    if attempt == 179:
                        raise
                    time.sleep(1)
            result = measure(origin, args.project, args.asset, args.source)
            result["processId"] = name
            results.append(result)
        finally:
            subprocess.run(["docker", "rm", "-f", name], stdout=subprocess.DEVNULL, check=True)
    print(json.dumps({"scenario": "empty-process-verification-cache", "image": info["Image"],
                      "nanoCpus": info["HostConfig"]["NanoCpus"], "memoryBytes": info["HostConfig"]["Memory"],
                      "trials": results}, indent=2))
