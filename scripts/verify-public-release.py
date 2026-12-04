#!/usr/bin/env python3
"""Verify the Step 13B public iS3 gateway without changing server data."""

import argparse
import base64
import hashlib
from html.parser import HTMLParser
import http.client
import ipaddress
import json
import os
import re
import ssl
import stat
import sys
import time
from pathlib import Path
from urllib.parse import urlsplit


ROOT = Path(__file__).resolve().parents[1]
HTTP_METHODS = ("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
TLS_PORT = 443
RESTRICTED_TRIAL_PORT = 8443
DENIED_CODES = (403, 404)
APPROVAL_REF = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,79}")
SAMPLE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._~-]{0,127}")
SAMPLE_KEYS = ("runId", "resultId", "sceneId", "sceneVersion", "assetId", "assetVersion")
WEB_ASSET = re.compile(r"/assets/(?:[A-Za-z0-9_-]+[.])*[A-Za-z0-9_-]+-[A-Za-z0-9_-]+[.](js|css)")
MIME_TYPES = {"js": {"text/javascript", "application/javascript"}, "css": {"text/css"}}
PREFIX_ROUTES = {
    "/mcp": ("GET /mcp", "POST /mcp"),
    "/mcp/": ("GET /mcp/", "GET /mcp/is3-base", "POST /mcp/is3-base"),
    "/mock/pro/v1/": ("GET /mock/pro/v1/",),
    "/internal/v1/": (
        "GET /internal/v1/",
        "POST /internal/v1/telemetry/convert",
        "POST /internal/v1/twin-bindings/validate",
        "POST /internal/v1/frames",
    ),
    "/ops/": ("GET /ops/", "GET /ops/status"),
    "/actuator/": ("GET /actuator/", "GET /actuator/health"),
}


def load_json(name):
    return json.loads((ROOT / name).read_text(encoding="utf-8"))


def openapi_operations(document):
    server, = document["servers"]
    return [
        f"{method.upper()} {server['url']}{path}"
        for path, methods in document["paths"].items()
        for method in methods
        if method.upper() in HTTP_METHODS
    ]


def concrete_request(operation):
    method, path = operation.split()
    path = re.sub(r"\{([A-Za-z][A-Za-z0-9]*)\}", lambda m: "1" if m[1] == "version" else "IS3-13B-PROBE", path)
    if method not in HTTP_METHODS or not re.fullmatch(r"/[A-Za-z0-9._~/-]*", path):
        raise ValueError(f"验收路径无法展开：{operation}")
    return method, path


def verification_plan(tasks):
    policy = tasks["publicReleaseGovernance13B"]
    platform = set(openapi_operations(load_json("platform.openapi.json")))
    professional = openapi_operations(load_json("professional.openapi.json"))
    denied = policy["mustDenyPlatformOps13B"]
    allowed = set(policy["publicAllowlist13B"])
    if not denied or len(denied) != len(set(denied)) or not set(denied) <= platform or allowed.intersection(denied):
        raise ValueError("任务卡的平台禁止操作须唯一、已登记且与公网白名单无交集。")
    prefixes = policy["mustDenyPrefixes13B"]
    if len(prefixes) != len(PREFIX_ROUTES) or set(prefixes) != set(PREFIX_ROUTES):
        raise ValueError("任务卡的禁止前缀与验收覆盖不一致。")

    groups = [("平台禁止操作", [concrete_request(operation) for operation in denied])]
    for prefix in prefixes:
        operations = list(PREFIX_ROUTES[prefix])
        operations.extend(operation for operation in professional if operation.split()[1].startswith(prefix))
        requests = [concrete_request(operation) for operation in operations]
        if any(not path.startswith(prefix) for _, path in requests):
            raise ValueError(f"验收路径不属于禁止前缀 {prefix}")
        groups.append((prefix, requests))
    return groups


def origins_for(args, public_domain):
    public = urlsplit(public_domain)
    if (
        public.scheme != "https" or not public.hostname or public.netloc != public.hostname
        or public.path not in ("", "/") or public.query or public.fragment
    ):
        raise ValueError("任务卡的公网目标须为无凭据、路径和端口的 HTTPS 主机。")
    if args.live is not None:
        if not APPROVAL_REF.fullmatch(args.live):
            raise ValueError("须提供单独批准 13B 的审批引用。")
        return public.hostname, [("https", public.hostname, TLS_PORT)]
    if args.loopback_url is not None:
        endpoint = urlsplit(args.loopback_url)
        if (
            endpoint.scheme not in ("http", "https") or not endpoint.hostname or not endpoint.port
            or endpoint.path not in ("", "/") or endpoint.query or endpoint.fragment
            or endpoint.username is not None or endpoint.password is not None
            or not ipaddress.ip_address(endpoint.hostname).is_loopback
        ):
            raise ValueError("本地模拟只接受明确端口的回环 IP 地址，例如 http://127.0.0.1:18080。")
        if args.ca_file and endpoint.scheme != "https":
            raise ValueError("仅 HTTPS 回环模拟使用 --ca-file。")
        return public.hostname, [(endpoint.scheme, endpoint.hostname, endpoint.port)]
    return public.hostname, []


def fetch(origin, virtual_host, method, path, tls_context, reader=None, bearer=None):
    scheme, host, port = origin
    if scheme == "https":
        connection = http.client.HTTPSConnection(host, port, timeout=5, context=tls_context)
    else:
        connection = http.client.HTTPConnection(host, port, timeout=5)
    # http.client does not follow redirects. Only approved positive API reads get a bearer.
    try:
        headers = {"Host": virtual_host, "Accept": "*/*" if reader else "application/json"}
        if bearer is not None:
            headers["Authorization"] = "Bearer " + bearer
        connection.request(method, path, headers=headers)
        response = connection.getresponse()
        media = response.getheader("Content-Type", "").partition(";")[0].strip().lower()
        return response.status, media, reader(response) if reader and response.status == 200 else None
    finally:
        connection.close()


def load_samples(path):
    try:
        samples = json.loads(path.read_text(encoding="utf-8"))
        if set(samples) != {*SAMPLE_KEYS, "assetBytes", "assetSha256"}:
            raise ValueError
        if any(not SAMPLE_ID.fullmatch(samples[key]) for key in SAMPLE_KEYS):
            raise ValueError
        if type(samples["assetBytes"]) is not int or samples["assetBytes"] <= 0:
            raise ValueError
        if not re.fullmatch(r"[a-f0-9]{64}", samples["assetSha256"]):
            raise ValueError
        return samples
    except (OSError, ValueError, TypeError, KeyError):
        raise ValueError("获准样本文件须含运行、成果、场景及资产标识、资产字节数与 SHA-256。") from None


def load_viewer_token(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as source:
            mode = os.fstat(source.fileno())
            if not stat.S_ISREG(mode.st_mode) or mode.st_uid != os.getuid() or mode.st_mode & 0o077:
                raise ValueError
            raw = source.read(8194)
        token = raw.decode("ascii").strip()
        if len(raw) > 8193 or not re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", token):
            raise ValueError
        encoded = token.split(".")[1]
        claims = json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
        issued, expires = claims["iat"], claims["exp"]
        audience = claims["aud"]
        now = int(time.time())
        if isinstance(audience, str):
            audience = [audience]
        if (claims["iss"] != "is3-poc-platform" or not isinstance(audience, list) or "is3-platform-api" not in audience
                or claims["roles"] != ["viewer"] or type(issued) is not int or type(expires) is not int
                or not (0 < expires - issued <= 900 and issued <= now < expires)):
            raise ValueError
        return token
    except (OSError, ValueError, TypeError, KeyError):
        raise ValueError("请提供当前用户独有、仅本人可读的有效短时 viewer 凭证文件。") from None


class ShellAssets(HTMLParser):
    def __init__(self):
        super().__init__()
        self.app = False
        self.assets = set()

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "div" and attrs.get("id") == "app":
            self.app = True
        if tag == "script" and attrs.get("type") == "module":
            self.assets.add(("js", attrs.get("src") or ""))
        if tag == "link" and attrs.get("rel") == "stylesheet":
            self.assets.add(("css", attrs.get("href") or ""))
        if tag == "link" and attrs.get("rel") == "modulepreload":
            self.assets.add(("js", attrs.get("href") or ""))


def bounded_json(response):
    data = response.read(1_048_577)
    if len(data) > 1_048_576:
        raise ValueError("JSON response limit")
    value = json.loads(data)
    if not isinstance(value, dict):
        raise ValueError("Expected JSON object")
    return value


def shell_check(request, inspect_assets):
    status, media, html = request("GET", "/", reader=(lambda response: response.read(65_537)) if inspect_assets else None)
    if status != 200 or (inspect_assets and (media != "text/html" or len(html) > 65_536)):
        print(f"失败 GET / 返回 {status}，展演入口对照未通过。")
        return {"passed": False, "assets": 0}
    print("通过 GET / 200")
    if not inspect_assets:
        return {"passed": True, "assets": 0}
    shell = ShellAssets()
    shell.feed(html.decode("utf-8"))
    valid = shell.app and {kind for kind, _ in shell.assets} == set(MIME_TYPES) and len(shell.assets) <= 32
    for kind, path in shell.assets:
        match = WEB_ASSET.fullmatch(path)
        valid = valid and bool(match and match[1] == kind)
    if not valid:
        print("失败 首页未提供合规的本地展演入口资源。")
        return {"passed": False, "assets": 0}
    assets = 0
    for kind, path in sorted(shell.assets):
        status, media, first = request("GET", path, reader=lambda response: response.read(1))
        good = status == 200 and media in MIME_TYPES[kind] and bool(first)
        assets += good
        print(f"{'通过' if good else '失败'} [{kind.upper()}] {path} {status}")
    return {"passed": assets == len(shell.assets), "assets": assets}


def sample_checks(samples, allowlist):
    paths = (
        ("运行", "/poc/v1/runs/{runId}"),
        ("成果", "/poc/v1/results/{resultId}/manifest"),
        ("场景", "/poc/v1/scenes/{sceneId}/versions/{sceneVersion}"),
        ("资产", "/poc/v1/assets/{assetId}/versions/{assetVersion}/content"),
    )
    for _, template in paths:
        canonical = template.replace("{sceneVersion}", "{version}").replace("{assetVersion}", "{version}")
        if f"GET {canonical}" not in allowlist:
            raise ValueError("获准样本的正向探测须全部登记在公网 GET 白名单。")
    return [(label, template.format_map(samples)) for label, template in paths]


def same_asset(value, samples):
    return (isinstance(value, dict) and value.get("assetId") == samples["assetId"]
            and value.get("version") == samples["assetVersion"])


def digest_asset(response, expected_bytes):
    digest = hashlib.sha256()
    remaining = expected_bytes
    deadline = time.monotonic() + 90
    while remaining:
        if time.monotonic() >= deadline:
            raise ValueError("Asset verification deadline")
        chunk = response.read1(min(65_536, remaining))
        if not chunk:
            return None
        remaining -= len(chunk)
        digest.update(chunk)
    return None if response.read(1) else digest.hexdigest()


def anonymous_checks(request, checks):
    succeeded = 0
    for label, path in checks:
        status, media, _ = request("GET", path)
        good = status == 401 and media == "application/json"
        succeeded += good
        print(f"{'通过' if good else '失败'} [匿名·{label}] {status}")
    return {"passed": succeeded, "total": len(checks)}


def positive_checks(request, checks, samples, token):
    run_id, result_id, scene_id, version = (samples[key] for key in SAMPLE_KEYS[:4])

    def approved_run(run):
        result_ids = run.get("resultIds")
        return (run.get("runId") == run_id and run.get("compute") == "succeeded"
                and run.get("ingest") == "ready" and isinstance(result_ids, list) and result_id in result_ids)

    def approved_manifest(manifest):
        files = manifest.get("files")
        return manifest.get("resultId") == result_id and isinstance(files, list) and bool(files)

    def approved_scene(scene):
        bindings = scene.get("layerBindings")
        return (scene.get("sceneId") == scene_id and scene.get("version") == version
                and isinstance(bindings, list)
                and any(isinstance(binding, dict) and binding.get("resultId") == result_id for binding in bindings))

    total = len(checks)
    passed = 0
    values = []
    for (label, path), validate in zip(checks, (approved_run, approved_manifest, approved_scene)):
        try:
            status, media, payload = request("GET", path, reader=bounded_json, bearer=token)
            good = status == 200 and media == "application/json" and validate(payload)
        except (OSError, http.client.HTTPException, ValueError, TypeError, AttributeError):
            status, good = "响应无效", False
        print(f"{'通过' if good else '失败'} [获准·{label}] {status}")
        if not good:
            return {"passed": passed, "total": total}
        passed += 1
        values.append(payload)

    label, path = checks[-1]
    manifest, scene = values[1:]
    files = [entry.get("file") for entry in manifest["files"] if isinstance(entry, dict)]
    matching_files = [file for file in files if same_asset(file, samples)]
    if (not matching_files and not same_asset(scene.get("model"), samples)
            or any(file.get("byteSize") != samples["assetBytes"] or file.get("sha256") != samples["assetSha256"]
                   for file in matching_files)):
        print(f"失败 [获准·{label}] 资产与场景或成果证据不符")
        return {"passed": passed, "total": total}
    try:
        status, media, digest = request("GET", path,
                                        reader=lambda response: digest_asset(response, samples["assetBytes"]), bearer=token)
        good = status == 200 and media == "application/octet-stream" and digest == samples["assetSha256"]
    except (OSError, http.client.HTTPException, ValueError):
        status, good = "响应无效", False
    print(f"{'通过' if good else '失败'} [获准·{label}] {status}，核对大小与 SHA-256")
    return {"passed": passed + good, "total": total}


def negative_checks(request, groups):

    passed = 0
    total = 0
    for group, requests in groups:
        for method, path in requests:
            total += 1
            try:
                status, media_type, _ = request(method, path)
            except (OSError, http.client.HTTPException):
                print(f"失败 [{group}] {method} {path} 无有效响应")
                continue
            # An application JSON error alone is not evidence of an edge denial.
            if status not in DENIED_CODES:
                print(f"失败 [{group}] {method} {path} {status}")
                continue
            if media_type == "application/json" or media_type.endswith("+json"):
                print(f"失败 [{group}] {method} {path} {status} 应用 JSON 响应")
                continue
            passed += 1
            print(f"通过 [{group}] {method} {path} {status}")
    print(f"反向验收 {passed}/{total}")
    return {"passed": passed, "total": total}


def check_gateway(origin, virtual_host, groups, tls_context, samples=None, checks=(), token=None):
    scheme, host, port = origin
    label = f"[{host}]" if ":" in host else host
    print(f"验收入口 {scheme}://{label}:{port}")

    def request(method, path, reader=None, bearer=None):
        return fetch(origin, virtual_host, method, path, tls_context, reader=reader, bearer=bearer)

    try:
        shell = shell_check(request, samples is not None)
        if not shell["passed"]:
            return None
        negative = negative_checks(request, groups)
        if negative["passed"] != negative["total"]:
            return None
        report = {"port": port, "shell": shell, "negative": negative}
        if samples is not None:
            anonymous = anonymous_checks(request, checks)
            if anonymous["passed"] != anonymous["total"]:
                return None
            positive = positive_checks(request, checks, samples, token)
            if positive["passed"] != positive["total"]:
                return None
            report.update(anonymous=anonymous, positive=positive)
        return report
    except (OSError, http.client.HTTPException, ValueError):
        print("失败 网关验证未取得可用响应。")
        return None


def save_report(path, report):
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as output:
            json.dump(report, output, ensure_ascii=False, indent=2)
            output.write("\n")
    except OSError:
        raise ValueError("无法创建验收报告。请使用尚不存在的报告文件路径。") from None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--live", metavar="APPROVAL_REF", help="验收公网 HTTPS 443，并核对公网 8443 不放行受限路径")
    mode.add_argument("--loopback-url", metavar="ORIGIN", help="只通过指定的回环地址模拟")
    parser.add_argument("--ca-file", type=Path, help="HTTPS 回环模拟使用的 CA 证书")
    parser.add_argument("--samples-file", type=Path, help="经批准的试部署样本 JSON")
    parser.add_argument("--viewer-token-file", type=Path, help="验收 viewer 短时令牌的私有文件")
    parser.add_argument("--trial-id", help="经验证的 13A 试部署 ID")
    parser.add_argument("--prior-approval", help="13A 的审批引用")
    parser.add_argument("--report-file", type=Path, help="全部验收通过后创建的报告文件")
    args = parser.parse_args()
    if args.ca_file and not args.loopback_url:
        parser.error("--ca-file 只适用于 --loopback-url")

    try:
        tasks = load_json("agent-tasks.json")
        groups = verification_plan(tasks)
        virtual_host, origins = origins_for(args, tasks["deploymentTarget"]["publicDomain"])
        if not origins:
            if any((args.samples_file, args.viewer_token_file, args.trial_id, args.prior_approval, args.report_file)):
                raise ValueError("离线模式仅列出验收清单。")
            print("离线路径清单")
            print("连通对照 GET /")
            for group, requests in groups:
                for method, path in requests:
                    print(f"[{group}] {method} {path}")
            return 0
        if args.live is not None:
            if not re.fullmatch(r"trial\.[A-Za-z0-9]{8}", args.trial_id or ""):
                raise ValueError("公网验收须提供已经验证的 13A 试部署 ID。")
            if not APPROVAL_REF.fullmatch(args.prior_approval or "") or args.prior_approval == args.live:
                raise ValueError("公网验收须提供 13A 审批引用与独立的 13B 审批引用。")
        samples, token, checks = None, None, ()
        if args.live is not None or any((args.samples_file, args.viewer_token_file, args.report_file)):
            if not args.samples_file or not args.viewer_token_file:
                raise ValueError("完整验收须提供获准样本文件与 viewer 凭证文件。")
            samples = load_samples(args.samples_file)
            token = load_viewer_token(args.viewer_token_file)
            checks = sample_checks(samples, tasks["publicReleaseGovernance13B"]["publicAllowlist13B"])
        if args.report_file and os.path.lexists(args.report_file):
            raise ValueError("请使用尚不存在的报告文件路径。")
        tls_context = ssl.create_default_context(cafile=args.ca_file)
        results = [check_gateway(origin, virtual_host, groups, tls_context, samples, checks, token) for origin in origins]
        if not all(results):
            return 1
        alternate_port = None
        if args.live is not None:
            alternate_origin = ("https", virtual_host, RESTRICTED_TRIAL_PORT)

            def alternate_request(method, path):
                return fetch(alternate_origin, virtual_host, method, path, tls_context)

            try:
                status, _, _ = alternate_request("GET", "/")
            except (OSError, http.client.HTTPException) as error:
                raise ValueError("无法核对公网 8443 的路由和访问限制。") from error
            if status not in (200, *DENIED_CODES):
                raise ValueError(f"公网 8443 首页返回非预期状态 {status}。")
            print(f"核对公网 {RESTRICTED_TRIAL_PORT}，首页 {status}")
            negative = negative_checks(alternate_request, groups)
            if negative["passed"] != negative["total"]:
                return 1
            alternate_port = {"port": RESTRICTED_TRIAL_PORT, "status": status, "negative": negative}
        if args.report_file:
            report = {
                "phase": "13B", "mode": "live" if args.live is not None else "loopback",
                "trialId": args.trial_id, "trialApprovalRef": args.prior_approval,
                "publicApprovalRef": args.live, "publicDomain": tasks["deploymentTarget"]["publicDomain"],
                "samples": samples, "ports": results,
            }
            if alternate_port is not None:
                report["alternatePort"] = alternate_port
            save_report(args.report_file, report)
        return 0
    except (OSError, ValueError, KeyError) as error:
        print(f"公网验收失败：{error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
