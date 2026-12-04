"""在 Linux 配额容器中测量单个真实 FBX 转换子进程的耗时和峰值驻留内存。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import statistics
import subprocess
import tempfile
import time


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def measure(binary, source, digest, directory):
    glb, manifest = directory / "display.glb", directory / "receipt.json"
    start = time.perf_counter()
    with subprocess.Popen([binary, source, glb, manifest, digest]) as child:
        _, status, usage = os.wait4(child.pid, 0)
        child.returncode = os.waitstatus_to_exitcode(status)
        if child.returncode:
            raise RuntimeError(f"转换进程退出码 {child.returncode}")
    elapsed = (time.perf_counter() - start) * 1000
    receipt = json.loads(manifest.read_text())
    with glb.open("rb") as stream:
        magic = stream.read(4)
    if receipt["sourceSha256"] != digest or magic != b"glTF":
        raise ValueError("原件或转换产物校验失败")
    return {"wallMs": round(elapsed, 2), "peakRssKiB": usage.ru_maxrss,
            "cpuUserS": round(usage.ru_utime, 4), "cpuSystemS": round(usage.ru_stime, 4),
            "glbBytes": glb.stat().st_size, "glbSha256": sha256(glb),
            "converter": receipt["converter"], "components": len(receipt["components"])}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("source", type=Path)
    parser.add_argument("--runs", type=int, default=5)
    parser.add_argument("--expect-source", required=True)
    parser.add_argument("--expect-output", required=True)
    args = parser.parse_args()
    if platform.system() != "Linux" or args.runs < 2:
        parser.error("在 Linux 上至少重复两次，ru_maxrss 的单位为 KiB")
    digest = sha256(args.source)
    if digest != args.expect_source:
        raise ValueError("输入文件与基准原件摘要不同")
    trials = []
    for _ in range(args.runs):
        with tempfile.TemporaryDirectory() as path:
            trials.append(measure(args.binary, args.source, digest, Path(path)))
    if any(t["glbSha256"] != args.expect_output for t in trials):
        raise ValueError("产物摘要与已验证的显示模型不同")
    group = Path("/sys/fs/cgroup")
    print(json.dumps({"scenario": "native-fbx", "arch": platform.machine(), "kernel": platform.release(),
                      "cpuMax": (group / "cpu.max").read_text().strip(),
                      "memoryMaxBytes": int((group / "memory.max").read_text()), "sourceSha256": digest,
                      "sourceBytes": args.source.stat().st_size, "binarySha256": sha256(args.binary),
                      "samples": trials, "medianMs": statistics.median(t["wallMs"] for t in trials),
                      "maxPeakRssMiB": max(t["peakRssKiB"] for t in trials) / 1024}, indent=2))
