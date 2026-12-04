#!/usr/bin/env python3
"""
iS3 概念验证三大测试案例 —— 统一监测时序模拟数据流发生器（零第三方强依赖）
支持三种输出通道（--sink）：
  1. stdout      : 标准输出 NDJSON 流（用于管道、单元测试与快速校验）
  2. http        : 直推 C++/Python 物联管控服务或 Java 基座接口（urllib 标准库）
  3. mqtt        : 推送至 Mosquitto Broker（自动检测 paho-mqtt 或 mosquitto_pub CLI）

覆盖全部三个验证案例的实时时序流：
  - bridge       : Topic `integrated_crack_meter`（C_censor01..04 裂缝宽度 mm，含 >0.10mm 报警帧）
  - building     : Topic `building_electricity_case`（SPL_088/092/093/094 四栋楼 5min 实时电量 kWh）
  - hk_water     : Topic `hk_underpass_water_gauge`（DEV-01/DEV-02 通道电子水尺 depth_mm，支持注入重复/冲突/乱序/缺测）
  - all          : 交错并发输出三大案例时序模拟流
"""
from __future__ import annotations
import argparse, datetime as dt, json, math, random, shutil, subprocess, sys, time, urllib.request

BRIDGE_SENSORS = [
    ("C_censor01", "C01", 0.14),  # 首帧即复现官方案例超限值 0.14 > 0.10 -> High
    ("C_censor02", "C02", 0.05),
    ("C_censor03", "C03", 0.08),
    ("C_censor04", "C04", 0.11),  # 首帧即复现官方案例超限值 0.11 > 0.10 -> High
]

BUILDINGS = [
    ("SPL_088", "衷和楼", 422.0),
    ("SPL_092", "北楼",   225.0),
    ("SPL_093", "图书馆", 279.0),
    ("SPL_094", "南楼",   227.5),
]

def gen_bridge_frame(step: int, base_time: dt.datetime, rng: random.Random) -> dict:
    ts = (base_time + dt.timedelta(minutes=5 * step)).strftime("%Y-%m-%d %H:%M:%S")
    items = []
    for dev, code, init_val in BRIDGE_SENSORS:
        val = init_val if step == 0 else round(max(0.02, init_val + rng.uniform(-0.015, 0.02)), 3)
        items.append({"deviceCode": dev, "monCode": code, "time": ts, "crackWidth": val})
    return {"case": "bridge", "topic": "integrated_crack_meter", "seq": step + 1, "payload": items}

def gen_building_frame(step: int, base_time: dt.datetime, rng: random.Random) -> dict:
    ts = (base_time + dt.timedelta(minutes=5 * step)).isoformat()
    diurnal = 1.0 + 0.25 * math.sin(step * math.pi / 12.0)
    items = []
    for bid, bname, base_kwh in BUILDINGS:
        kwh = round(base_kwh * diurnal + rng.uniform(-5.0, 5.0), 2)
        items.append({
            "building_id": bid,
            "building_name": bname,
            "sampled_at": ts,
            "realtime_electricity": kwh,
            "power_kw": round(kwh * 12.0, 2),
        })
    return {"case": "building", "topic": "building_electricity_case", "seq": step + 1, "payload": items}

def gen_hk_water_frames(step: int, base_time: dt.datetime, inject_anomalies: bool) -> list[dict]:
    if inject_anomalies and step == 0:
        # 严格输出与 samples/telemetry.ndjson 完全一致的 6 条确定性验证序列（正常/重复/异文409/迟到/缺测/第二设备）
        return [
            {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-01", "channel": "h", "seq": 1, "sampledAt": "2026-11-16T08:15:00+08:00", "payload": {"depth_mm": 120}}},
            {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-01", "channel": "h", "seq": 1, "sampledAt": "2026-11-16T08:15:00+08:00", "payload": {"depth_mm": 120}}},
            {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-01", "channel": "h", "seq": 1, "sampledAt": "2026-11-16T08:15:00+08:00", "payload": {"depth_mm": 999}}},
            {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-01", "channel": "h", "seq": 2, "sampledAt": "2026-11-16T08:10:00+08:00", "payload": {"depth_mm": 60}}},
            {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-01", "channel": "h", "seq": 3, "sampledAt": "2026-11-16T08:20:00+08:00", "payload": {"depth_mm": None}}},
            {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-02", "channel": "h", "seq": 1, "sampledAt": "2026-11-16T08:15:00+08:00", "payload": {"depth_mm": 80}}},
        ]
    ts = (base_time + dt.timedelta(minutes=5 * step)).isoformat()
    depth_dev1 = min(380, 80 + step * 45)
    depth_dev2 = min(240, 50 + step * 30)
    return [
        {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-01", "channel": "h", "seq": 100 + step, "sampledAt": ts, "payload": {"depth_mm": depth_dev1}}},
        {"case": "hk_water", "topic": "hk_underpass_water_gauge", "payload": {"deviceId": "DEV-02", "channel": "h", "seq": 100 + step, "sampledAt": ts, "payload": {"depth_mm": depth_dev2}}},
    ]

def emit_event(ev: dict, args):
    line = json.dumps(ev, ensure_ascii=False)
    if args.sink == "stdout":
        print(line, flush=True)
    elif args.sink == "http":
        req = urllib.request.Request(
            args.http_url,
            data=json.dumps(ev["payload"], ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json; charset=utf-8"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            print(f"HTTP {resp.status} -> topic={ev['topic']}", flush=True)
    elif args.sink == "mqtt":
        msg = json.dumps(ev["payload"], ensure_ascii=False)
        try:
            import paho.mqtt.publish as publish  # type: ignore
            publish.single(ev["topic"], payload=msg, hostname=args.mqtt_host, port=args.mqtt_port)
        except ImportError:
            pub_bin = shutil.which("mosquitto_pub")
            if not pub_bin:
                raise RuntimeError("未找到 paho-mqtt 或 mosquitto_pub，请安装后重试或改用 --sink stdout/http")
            subprocess.run([pub_bin, "-h", args.mqtt_host, "-p", str(args.mqtt_port), "-t", ev["topic"], "-m", msg], check=True)
        print(f"MQTT -> {args.mqtt_host}:{args.mqtt_port}/{ev['topic']}", flush=True)

def main():
    ap = argparse.ArgumentParser(description="iS3 三大测试案例监测时序模拟数据流发生器")
    ap.add_argument("--case", choices=["bridge", "building", "hk_water", "all"], default="all")
    ap.add_argument("--sink", choices=["stdout", "http", "mqtt"], default="stdout")
    ap.add_argument("--steps", type=int, default=3, help="生成的采样时间步数（0 表示无限持续流）")
    ap.add_argument("--interval-sec", type=float, default=0.0, help="步间休眠秒数（实时流演示建议 1.0~5.0，单测取 0）")
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--inject-anomalies", action="store_true", help="首步注入香港水尺 6 条边界异常报文")
    ap.add_argument("--mqtt-host", default="127.0.0.1")
    ap.add_argument("--mqtt-port", type=int, default=1883)
    ap.add_argument("--http-url", default="http://127.0.0.1:8080/poc/v1/iot/observations")
    args = ap.parse_args()

    rng = random.Random(args.seed)
    tz_cn = dt.timezone(dt.timedelta(hours=8))
    base_time = dt.datetime(2026, 11, 16, 8, 0, 0, tzinfo=tz_cn)

    step = 0
    while args.steps == 0 or step < args.steps:
        batch = []
        if args.case in ("bridge", "all"):
            batch.append(gen_bridge_frame(step, base_time, rng))
        if args.case in ("building", "all"):
            batch.append(gen_building_frame(step, base_time, rng))
        if args.case in ("hk_water", "all"):
            batch.extend(gen_hk_water_frames(step, base_time, args.inject_anomalies))
        for ev in batch:
            emit_event(ev, args)
        step += 1
        if args.interval_sec > 0 and (args.steps == 0 or step < args.steps):
            time.sleep(args.interval_sec)

if __name__ == "__main__":
    main()
