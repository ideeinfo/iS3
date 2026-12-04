"""用独立 MQTT 代理、发行版网关和可断开的 HTTP 接收端测量离线缓冲恢复。"""
import argparse
from collections import Counter
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
import subprocess
import sys
import time
from threading import Thread
import uuid


def until(check, seconds, description):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if check():
            return
        time.sleep(.025)
    raise TimeoutError(description)


def receiver(count):
    spool, seen, errors = Path("/spool"), [], []
    control = spool / "control"
    control.mkdir(exist_ok=True)

    def register_listener():
        desired = {"station": {"project": "PERF", "gateway": "PERF-GW", "site": "vehicle"},
                   "tasks": [{"id": "perf", "generation": 1, "allowed": True, "host": "broker",
                              "port": 1883, "topic": "is3/perf/flow"}]}
        while True:
            temporary = control / "desired.tmp"
            temporary.write_text(json.dumps({**desired, "time": int(time.time())}))
            temporary.replace(control / "desired.json")
            time.sleep(2)

    Thread(target=register_listener, daemon=True).start()
    until(lambda: len(list(spool.glob("*.frame"))) == count, 65, "未收到完整的离线缓冲")
    frames = list(spool.glob("*.frame"))
    buffered = sum(f.stat().st_size for f in frames)
    for path in frames:
        packet = json.loads(path.read_bytes())
        if packet["mqtt_topic"] != "is3/perf/flow" or "mqtt_source" in packet["frame"]:
            raise ValueError("离线报文与旧版本网关的回退读取格式不一致")
    time.sleep(2)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            n = data["seq_no"]
            if (self.path != "/internal/v1/frames" or data.get("mqtt_source") != {"host": "broker", "port": 1883, "topic": "is3/perf/flow"}
                    or data["project_id"] != "PERF" or data["raw_payload"] != {"value": n}):
                errors.append(n)
            seen.append(n)
            self.send_response(200)
            self.end_headers()

    with HTTPServer(("0.0.0.0", 8080), Handler) as server:
        server.timeout = .05
        restored = time.monotonic()
        first = None
        while time.monotonic() - restored < 45:
            server.handle_request()
            if seen and first is None:
                first = time.monotonic()
            if seen and not any(spool.glob("*.frame")):
                break
        drained = time.monotonic()
    histogram = Counter(seen)
    missing = len(set(range(count)).difference(histogram))
    duplicates = sum(n - 1 for n in histogram.values())
    remaining = len(list(spool.glob("*.frame")))
    if missing or duplicates or remaining or errors or seen != list(range(count)):
        raise ValueError(f"补传校验失败 missing={missing} duplicates={duplicates} pending={remaining}")
    print(json.dumps({"frames": count, "offlineBytes": buffered, "offlineHoldAfterFullSeconds": 2,
                      "reconnectToFirstMs": round((first - restored) * 1000, 2),
                      "reconnectToEmptyMs": round((drained - restored) * 1000, 2),
                      "received": len(seen), "missing": missing, "duplicate": duplicates,
                      "pending": remaining, "ordered": True, "payloadAndTopicMatched": True}))


def docker(*args, input=None):
    result = subprocess.run(["docker", *args], text=True, input=input, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, timeout=105)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or f"Docker {args[0]} 失败")
    return result.stdout.strip()


def trial(args):
    prefix = "is3-perf-" + uuid.uuid4().hex[:12]
    network, volume = prefix + "-net", prefix + "-vol"
    broker, sink, gateway = (prefix + s for s in ("-broker", "-sink", "-gateway"))
    ids = []
    docker("network", "create", "--internal", network)
    try:
        docker("volume", "create", volume)
        mount = f"{volume}:/spool"
        # 每轮只对新建的独立测试卷赋予网关与接收器的容器账号读写权。
        docker("run", "--rm", "--network", "none", "--user", "0", "-v", mount,
               "--entrypoint", "sh", args.receiver_image, "-ec", "mkdir -p /spool/control && chmod 0777 /spool /spool/control")
        docker("run", "-d", "--name", broker, "--network", network, "--network-alias", "broker",
               "--cpus", ".08", "--memory", "128m", "--entrypoint", "sh", args.broker_image,
               "-c", "printf 'listener 1883\\nallow_anonymous true\\nlog_type all\\n' >/tmp/perf.conf && exec mosquitto -c /tmp/perf.conf")
        ids.append(broker)
        docker("create", "--name", sink, "--network", network, "--network-alias", "sink",
               "-v", mount, "--entrypoint", "python", args.receiver_image, "/tmp/receiver.py", "--receive", str(args.frames))
        ids.append(sink)
        docker("cp", str(Path(__file__).resolve()), sink + ":/tmp/receiver.py")
        docker("start", sink)
        docker("run", "-d", "--name", gateway, "--network", network, "-v", mount,
               "--cpus", ".20", "--memory", "512m", "-e", "IS3_GATEWAY_SPOOL=/spool",
               "-e", "IS3_IOT_PROJECT_ID=PERF", "-e", "IS3_SITE=vehicle", "-e", "IS3_GATEWAY_ID=PERF-GW",
               "-e", "IS3_MQTT_CONTROL_DIR=/spool/control",
               "-e", "PY_CONTROL_URL=http://sink:8080/internal/v1", args.gateway_image)
        ids.append(gateway)
        def subscribed():
            response = docker("exec", sink, "python", "-c",
                "from pathlib import Path; import json; p=Path('/spool/control/actual.json'); "
                "print(any(r['id']=='perf' and r['state']=='online' for r in json.loads(p.read_text())['tasks']) if p.exists() else False)")
            return response == "True"
        until(subscribed, 25, "网关未收到订阅回执")
        frames = [json.dumps({"deviceId": "PERF-SENSOR", "channel": "h", "seq": i,
                  "sampledAt": "2026-11-30T00:00:00Z", "payload": {"value": i}}) for i in range(args.frames)]
        docker("exec", "-i", broker, "mosquitto_pub", "-q", "1", "-t", "is3/perf/flow", "-l",
               input="\n".join(frames) + "\n")
        if docker("wait", sink) != "0":
            raise RuntimeError(subprocess.run(["docker", "logs", sink], stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True).stdout.strip())
        return json.loads(docker("logs", sink))
    finally:
        for name in reversed(ids):
            subprocess.run(["docker", "rm", "-f", name], capture_output=True, check=True)
        docker("volume", "rm", volume)
        docker("network", "rm", network)


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--receive":
        receiver(int(sys.argv[2]))
    else:
        p = argparse.ArgumentParser(description=__doc__)
        for name in ("gateway", "broker", "receiver"):
            p.add_argument("--" + name + "-image", required=True)
        p.add_argument("--frames", type=int, default=60)
        p.add_argument("--trials", type=int, default=3)
        args = p.parse_args()
        if not (1 <= args.trials <= 30 and 1 <= args.frames <= 10000):
            p.error("试验轮数 1–30，每轮 1–10000 帧")
        images = {k: docker("image", "inspect", "--format", "{{.Id}}", getattr(args, k + "_image"))
                  for k in ("gateway", "broker", "receiver")}
        print(json.dumps({"scenario": "mqtt-upstream-offline", "images": images,
                          "samples": [trial(args) for _ in range(args.trials)]}, indent=2))
