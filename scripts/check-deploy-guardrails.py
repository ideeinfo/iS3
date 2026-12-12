#!/usr/bin/env python3
"""Check the local release policy and Compose configuration without contacting a host."""

import argparse
import json
import os
import re
import subprocess
import sys
from decimal import Decimal
from pathlib import Path
from urllib.parse import urlsplit


ROOT = Path(__file__).resolve().parents[1]
PORT_RANGE = range(28332, 28391)
SEGMENT = r"[A-Za-z0-9][A-Za-z0-9._~-]*"
STATIC_RULES = (
    r"^(?:GET|HEAD):/(?:index[.]html|login)?$",
    r"^(?:GET|HEAD):/assets/(?:[A-Za-z0-9_-]+[.])*[A-Za-z0-9_-]+-[A-Za-z0-9_-]+[.](?:js|css)$",
    r"^(?:GET|HEAD):/assets/cesium/(?:Assets|ThirdParty|Widgets|Workers)/"
    r"(?:[A-Za-z0-9_-][A-Za-z0-9._-]*/)*[A-Za-z0-9_-][A-Za-z0-9._-]*"
    r"[.](?:css|gif|jpg|js|json|png|svg|wasm|xml)$",
)
HELP_RULE = (
    r"^(?:GET|HEAD):/help/(?:index[.]html|manual[.](?:css|js)|images/[A-Za-z0-9._-]+[.](?:png|jpg|webp|svg)"
    r"|(?:功能与列表操作|01-香港沙田防洪|02-城市桥梁监测|03-四平路建筑能耗)[.]html)$"
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def compose_model(binary, trial=False):
    command = [str(binary)] if binary else ["docker", "compose"]
    files = ["-f", "docker-compose.poc.yml"]
    if trial:
        files += ["-f", "deploy/compose.step13a.yml"]
    # Config does not need runtime secrets or the Docker daemon.
    env = {name: os.environ[name] for name in ("PATH", "HOME", "DOCKER_CONFIG") if name in os.environ}
    process = subprocess.run(
        command + ["--env-file", os.devnull] + files + ["config", "--format", "json"],
        cwd=ROOT, env=env, capture_output=True, text=True, timeout=30,
    )
    require(process.returncode == 0, "Compose 无法静态解析。请使用可用的 docker compose 或指定 --compose-bin。")
    return json.loads(process.stdout)


def check_compose(model, label="Compose 固定端"):
    require(model["name"] == "is3-poc-platform", "Compose 项目名必须为 is3-poc-platform。")
    cpu = Decimal(0)
    memory = 0
    published = set()
    services = model["services"]
    require(len(services) == 10, "固定端须有任务卡规定的 10 个服务。")
    for name, service in services.items():
        cpu_limit = Decimal(str(service.get("cpus", 0)))
        memory_limit = int(service.get("mem_limit", 0))
        require(cpu_limit.is_finite() and cpu_limit > 0 and memory_limit > 0, f"{name} 缺少明确的 CPU 或内存上限。")
        require(service.get("network_mode") != "host", f"{name} 不能使用主机网络。")
        cpu += cpu_limit
        memory += memory_limit
        for port in service.get("ports", []):
            host_port = int(port.get("published", 0))
            require(port.get("host_ip") == "127.0.0.1" and host_port in PORT_RANGE,
                    f"{name} 发布端口不在允许的 127.0.0.1:28332–28390 范围内。")
            binding = (host_port, port.get("protocol", "tcp"))
            require(binding not in published, f"Compose 回环端口 {host_port} 重复绑定。")
            published.add(binding)
    require(cpu <= Decimal("3.00") and memory <= 8192 * 1024**2,
            f"固定端超预算，当前 {cpu:.2f} CPU / {memory / 1024**2:g} MiB。")
    for name, port, target in (("is3-web", 28380, 80), ("is3-base-api", 28381, 8080)):
        require(any(str(item.get("published")) == str(port) and item.get("target") == target
                    and item.get("protocol", "tcp") == "tcp" for item in services[name].get("ports", [])),
                f"Nginx 对应的 {name} 回环映射 127.0.0.1:{port}:{target}/tcp 缺失。")
    print(f"{label}通过：{len(services)} 服务，{cpu:.2f} CPU / {memory / 1024**2:g} MiB，{len(published)} 个回环端口。")


def check_trial_data(model):
    services = model["services"]
    for name, service in services.items():
        require(service.get("image") == f"is3-poc-platform-{name}:latest",
                f"13A 镜像须使用 iS3 专属标签，检查服务 {name}。")
    api = services["is3-base-api"]
    env = api["environment"]
    require(env.get("IS3_SEED_ENABLED") == "true" and env.get("IS3_SEED_OFFICIAL_CASE_ROOT") == "/official-cases",
            "13A 固定端须初始化示范项目数据库并读取容器内的 /official-cases。")
    mounts = {item["target"]: item for item in api["volumes"]}
    for target in ("/samples", "/official-cases"):
        mount = mounts.get(target, {})
        require(mount.get("type") == "bind" and mount.get("read_only") is True,
                f"13A 的 {target} 须使用只读挂载。")
    require(not mounts["/official-cases"].get("bind", {}).get("create_host_path", False),
            "13A 须拒绝缺失的官方输入目录。")
    print("13A 交付通过：十个镜像使用 iS3 专属标签，两个样本目录只读，启用官方三案例初始化。")


def check_production(binary):
    command = [str(binary)] if binary else ["docker", "compose"]
    env = {name: os.environ[name] for name in ("PATH", "HOME", "DOCKER_CONFIG") if name in os.environ}
    # 仅解析 Compose 模型。此处的占位值不会创建容器或连接服务。
    env.update({name: "is3-static-compose-check" for name in (
        "POSTGRES_PASSWORD", "IS3_SESSION_SIGNING_KEY_BASE64", "IS3_ANALYSIS_WORKER_TOKEN",
        "IS3_SPATIAL_WORKER_TOKEN", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY",
    )})
    result = subprocess.run(command + ["--env-file", os.devnull, "-f", "docker-compose.prod.yml",
                            "config", "--format", "json"], cwd=ROOT, env=env,
                            capture_output=True, text=True, timeout=30)
    require(result.returncode == 0, "生产 Compose 无法静态解析。")
    model = json.loads(result.stdout)
    services = {name: service for name, service in model["services"].items() if not service.get("profiles")}
    require(model["name"] == "is3-production" and set(services) == {
        "api", "web", "postgres", "assets", "iot-flow", "iot-gateway", "analysis-worker", "spatial-worker", "valkey", "mqtt"
    }, "生产编排的服务清单不完整。")
    cpu = sum(Decimal(str(service["cpus"])) for service in services.values())
    memory = sum(int(service["mem_limit"]) for service in services.values())
    require(cpu <= Decimal(3) and memory <= 8192 * 1024**2, "生产编排超过固定端资源预算。")
    ports = {name: {(port["host_ip"], str(port["published"]), port["target"]) for port in service.get("ports", [])}
             for name, service in services.items()}
    for name, expected in {"web": ("127.0.0.1", "28380", 80), "api": ("127.0.0.1", "28381", 8080),
                           "iot-flow": ("127.0.0.1", "28382", 8082), "iot-gateway": ("127.0.0.1", "28390", 9100)}.items():
        require(ports.pop(name) == {expected}, f"生产 {name} 回环映射不符。")
    require(not any(ports.values()), "生产内部服务存在发布端口。")
    api = services["api"]["environment"]
    require(api["IS3_MODE"] == "production" and "IS3_AUTH_SEED_PASSWORD" not in api
            and "IS3_SEED_ENABLED" not in api and api["IS3_ASSETS_BUCKET"] == "is3-assets"
            and services["analysis-worker"]["environment"]["IS3_ANALYSIS_COMPATIBILITY"] == "false",
            "新装生产栈应采用正式认证和 S3，默认关闭历史样板加载。")
    require({"CF_ACCOUNT_ID", "CF_API_TOKEN", "CF_AI_MODEL", "CDSE_CLIENT_ID",
             "CDSE_CLIENT_SECRET", "TIANDITU_TK"} <= api.keys(),
            "生产编排缺少外部数据源或模型的环境变量接入。")
    for service in services.values():
        require(service.get("network_mode") != "host" and service.get("privileged") is not True,
                "生产服务使用了主机网络或特权模式。")
        require(not any(mount["target"] in ("/samples", "/official-cases", "/var/run/docker.sock")
                        for mount in service.get("volumes", [])), "新装生产栈挂载了样板或宿主机 Docker 套接字。")
    print(f"生产 Compose 通过：{len(services)} 服务，{cpu:.2f} CPU / {memory / 1024**2:g} MiB，默认无样板挂载。")


def api_rule(entry):
    method, path = entry.split(" ", 1)
    literals = path.removeprefix("/").split("/")
    require(method in {"GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"}, f"无效方法：{entry}")
    require(path.startswith("/poc/v1/") and all(
        re.fullmatch(r"[A-Za-z0-9_-]+(?::[A-Za-z0-9_-]+)?|\{[A-Za-z][A-Za-z0-9]*\}", segment) for segment in literals
    ), f"无效契约路径：{entry}")
    uuid = r"[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}"
    named_segments = {"{taskId}": uuid}
    if path.startswith("/poc/v1/assistant/blueprints/"):
        named_segments["{blueprintId}"] = "BP-AI-" + uuid
    segments = (named_segments.get(item, SEGMENT) if item.startswith("{") else item for item in literals)
    match = "(?:GET|HEAD)" if method == "GET" else method
    return (f"^{match}:/" + "/".join(segments) + "$").replace(":/poc/v1/", ":/(?:api|poc)/v1/")


def web_rules():
    routes = json.loads((ROOT / "ui-routes-spec.json").read_text())["pages"]
    entries = "|".join(re.escape(item["routePath"]) for item in routes if item.get("routeVisibility") != "lan")
    return (*STATIC_RULES, f"^(?:GET|HEAD):(?:{entries})$")


def public_api_rules(allowlist):
    return tuple(api_rule(entry) for entry in sorted(allowlist))


def public_configuration(domain, certificate, api_rules):
    def mapping(variable, patterns):
        rows = "".join(f'    "~{pattern}" 1;\n' for pattern in patterns)
        return f'map "$request_method:$uri" ${variable} {{\n    default 0;\n{rows}}}\n'

    return (
        mapping("is3_public_api", api_rules) + "\n"
        + """map "$request_method:$uri" $is3_api_cache_control {
    default "private, no-store";
    "~^(?:GET|HEAD):/(?:api|poc)/v1/assets/[A-Za-z0-9][A-Za-z0-9._~-]*/versions/[A-Za-z0-9][A-Za-z0-9._~-]*/entries/[A-Za-z0-9][A-Za-z0-9._~-]*$" "private, max-age=3600, immutable";
}

""" + mapping("is3_public_help", (HELP_RULE,)) + "\n"
        + mapping("is3_public_static", web_rules()) + f"""
geo $realip_remote_addr $is3_lan_peer {{
    default 0;
    192.168.0.0/16 1;
}}

map "$is3_lan_peer:$is3_public_help" $is3_ingress_uri {{
    default $uri$is_args$args;
    "~^1:" $request_uri;
    "0:1" $request_uri;
}}

map "$is3_lan_peer:$is3_public_api" $is3_api_allowed {{
    default 0;
    "0:1" 1;
    "1:0" 1;
    "1:1" 1;
}}

map "$is3_lan_peer:$is3_public_static:$is3_public_help" $is3_web_allowed {{
    default 0;
    "~^1:" 1;
    "0:1:0" 1;
    "0:0:1" 1;
    "0:1:1" 1;
}}

server {{
    listen 80;
    listen [::]:80;
    server_name {domain};
    if ($host != {domain}) {{
        return 404;
    }}
    return 308 https://{domain}$request_uri;
}}

server {{
    listen 443 ssl;
    listen [::]:443 ssl;
    server_name {domain};
    ssl_certificate {certificate}/fullchain.pem;
    ssl_certificate_key {certificate}/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;

    merge_slashes on;
    if ($host != {domain}) {{
        return 404;
    }}
    if ($request_uri != $is3_ingress_uri) {{
        return 404;
    }}

    location ~ "^/(?:mcp|mock|internal|actuator)(?:/|$)|^/ops(?!/audit-and-shells$)(?:/|$)" {{
        return 404;
    }}

    location ~ "^/(?:api|poc)/v1/" {{
        if ($is3_api_allowed = 0) {{
            return 403;
        }}
        client_max_body_size 200m;
        proxy_http_version 1.1;
        proxy_buffering off;
        proxy_request_buffering off;
        proxy_read_timeout 120s;
        proxy_set_header Host $http_host;
        proxy_set_header Connection "";
        proxy_set_header Authorization $http_authorization;
        proxy_set_header Forwarded "";
        proxy_set_header X-Forwarded-For $realip_remote_addr;
        proxy_set_header X-Real-IP $realip_remote_addr;
        proxy_set_header X-Forwarded-Proto https;
        proxy_set_header X-Forwarded-Host "";
        proxy_set_header X-Forwarded-Port "";
        proxy_set_header CF-Connecting-IP "";
        proxy_hide_header Cache-Control;
        add_header Cache-Control $is3_api_cache_control always;
        proxy_pass http://127.0.0.1:28381$is3_ingress_uri;
    }}

    location / {{
        if ($is3_web_allowed = 0) {{
            return 404;
        }}
        proxy_set_header Host $http_host;
        proxy_set_header Authorization "";
        proxy_pass http://127.0.0.1:28380$is3_ingress_uri;
    }}
}}
""")


def normalized_config(config):
    return "\n".join(" ".join(line.split()) for line in config.splitlines()
                     if line.strip() and not line.lstrip().startswith("#"))


def normalized_public_config(config):
    config = normalized_config(config)
    # API 白名单的所有匹配项都返回 1，顺序不影响边界。其余映射仍保留顺序校验。
    return re.sub(r'(map "\$request_method:\$uri" \$is3_public_api \{\n)((?:[^\n]+\n)*?[^\n]+)(\n\})',
                  lambda match: match[1] + "\n".join(sorted(match[2].splitlines())) + match[3], config, count=1)


def probe_path(contract_path):
    samples = {"runId": "R-W01", "resultId": "RES-W01", "assetId": "DISPLAY", "version": "1",
               "groupId": "TWIN-ENT-GROUP", "sceneId": "SC-W", "publicationId": "PUB-01",
               "blueprintId": "BP-FLOOD-NORTH-01", "batchId": "SYNC-01",
               "channelId": "bd9dc547-5bb5-46ab-9b16-553846274d31",
               "taskId": "e46cb89b-c7f3-47c8-8066-b11722c570b2"}
    if "/assistant/blueprints/" in contract_path:
        samples["blueprintId"] = "BP-AI-0f587bdc-e701-4b6d-9d36-cad0a5d0a389"
    return re.sub(r"\{([A-Za-z][A-Za-z0-9]*)\}", lambda match: samples.get(match[1], "GUARDRAIL-SAMPLE"), contract_path)


def check_public(tasks, openapi):
    target = tasks["deploymentTarget"]
    policy = tasks["publicReleaseGovernance13B"]
    require(policy["policyMode"] == "platform_reads_match_lan_existing_write_allowlist",
            "13B 须让平台读取沿用应用授权。")
    domain = urlsplit(target["publicDomain"]).hostname
    platform_operations = {f"{method.upper()} /poc/v1{path}" for path, operations in openapi["paths"].items()
                           for method, operation in operations.items()
                           if isinstance(operation, dict) and operation.get("operationId")}
    allowlist = policy["publicAllowlist13B"]
    blocked = policy["mustDenyPlatformOps13B"]
    prefixes = policy["mustDenyPrefixes13B"]
    require(allowlist and len(allowlist) == len(set(allowlist)), "13B 白名单缺少条目或存在重复。")
    require(set(allowlist + blocked) <= platform_operations, "13B 清单包含未登记在平台 OpenAPI 的操作。")
    require(set(allowlist).isdisjoint(blocked), "13B 白名单与拒绝清单有交集。")
    reads = {entry for entry in platform_operations if entry.startswith(("GET ", "HEAD "))}
    lan_only = {f"{method.upper()} /poc/v1{path}" for path, operations in openapi["paths"].items()
                for method, operation in operations.items() if operation.get("x-lan-only") is True}
    require((reads - lan_only) <= set(allowlist) and lan_only <= set(blocked),
            "公网读范围与应用的内网 API 隔离声明不一致。")
    private_rules = tuple(api_rule(entry) for entry in lan_only)

    r1 = {f"{method.upper()} /poc/v1{path}" for path, operations in openapi["paths"].items()
          for method, operation in operations.items() if operation.get("x-r1-public")}
    require(r1 and r1 <= set(allowlist), "R1 公开接口必须在现有 13B 白名单登记。")
    rules = public_api_rules(allowlist)
    public = ROOT / "deploy/nginx/is3.ontobase.ai.13b-public.conf"
    actual = normalized_public_config(public.read_text())
    expected = normalized_public_config(public_configuration(domain, target["tlsCertDir"], rules))
    require(actual == expected, "13B Nginx 配置与 443 公网读写清单、缓存或回环转发要求不一致。")

    def allows(method, path):
        # The checked vhost overwrites X-Real-IP. The application denies these operations before authentication.
        api_method = "GET" if method == "HEAD" else method
        if any(re.fullmatch(rule, f"{api_method}:{path}") for rule in private_rules):
            return False
        return any(re.fullmatch(rule, f"{method}:{path}") for rule in (*rules, *web_rules(), HELP_RULE))

    for entry in allowlist:
        method, template = entry.split(" ", 1)
        legacy = probe_path(template)
        for path in (legacy, legacy.replace("/poc/v1/", "/api/v1/", 1)):
            require(allows(method, path), f"获准操作没有通过：{method} {path}")
            if method == "GET":
                require(allows("HEAD", path), f"平台只读方法 HEAD 未通过：{path}")
            for alternate, alternative_path in ((method, path + "/"), (method, path + "/!invalid"), ("OPTIONS", path)):
                require(not allows(alternate, alternative_path), f"白名单意外放行：{alternate} {alternative_path}")
    for entry in set(blocked) | (platform_operations - set(allowlist)):
        method, template = entry.split(" ", 1)
        legacy = probe_path(template)
        for path in (legacy, legacy.replace("/poc/v1/", "/api/v1/", 1)):
            require(not allows(method, path), f"13B 放行了未登记为公开的操作：{method} {path}")
    for path in ("/api/v1/ops/check", "/api/v1/admin/internal", "/api/v1/observations/!invalid", "/ops/audit-and-shells"):
        require(not allows("GET", path), f"禁止通过公网读取：{path}")
    for prefix in prefixes:
        for path in (prefix, prefix.rstrip("/"), prefix.rstrip("/") + "/check"):
            require(all(not allows(method, path) for method in ("GET", "HEAD", "POST", "PUT")),
                    f"13B 放行了禁用路径：{path}")
    for method, path in (("GET", "/"), ("HEAD", "/index.html"), ("GET", "/login"), ("HEAD", "/login"), ("GET", "/assets/index-C7MtbOwu.js"),
                         ("GET", "/assets/three.module-d0yTp6cH.js"),
                         ("GET", "/assets/cesium/ThirdParty/draco_decoder.wasm"), ("GET", "/projects/list"), ("GET", "/scenes/cockpit"),
                         ("GET", "/iot/channels"),
                         ("GET", "/help/index.html"), ("HEAD", "/help/01-香港沙田防洪.html"),
                         ("GET", "/help/images/rebuild-water-19-cockpit-playback.png"), ("GET", "/assets/is3-guide-water-a6ec3374f5cf.js")):
        require(allows(method, path), f"前端运行所需静态资源未匹配：{path}")
    for method, path in (("POST", "/"), ("POST", "/login"), ("GET", "/login/extra"), ("GET", "/assets/"), ("GET", "/assets/secret.env"),
                         ("GET", "/assets/.local-C7MtbOwu.js"),
                         ("GET", "/assets/cesium/Workers/../secret.js"), ("GET", "/unknown"),
                         ("POST", "/help/index.html"), ("GET", "/help/private.env"), ("GET", "/help/packages/example.zip")):
        require(not allows(method, path), f"静态规则超出准入范围：{method} {path}")
    print(f"13B 通过：两个 API 前缀共用 {len(allowlist)} 项精确规则，"
          f"{len(reads - lan_only)} 项公开读取及 {len(blocked)} 项拒绝核验。")


def check_restricted():
    path = ROOT / "deploy/nginx/is3.ontobase.ai.13a-restricted.conf"
    config = normalized_config(path.read_text())
    require(config.count("server {") == 1, "13A 模板应仅包含一个受限 server。")
    top_level = []
    depth = 0
    for line in config.splitlines():
        if depth == 1:
            top_level.append(line)
        depth += line.count("{") - line.count("}")
    listener = "listen 8443 ssl http2;"
    name = "server_name is3.ontobase.ai;"
    require(re.findall(r"(?<!\S)listen [^;{}]+;", config) == [listener] and listener in top_level
            and re.findall(r"(?<!\S)server_name [^;{}]+;", config) == [name] and name in top_level,
            "13A 附加配置只能为 is3.ontobase.ai 增加一个 IPv4 8443 TLS 监听。")
    rules = re.findall(r"(?<!\S)(?:allow|deny) [^;{}]+;", config)
    expected = ["allow 127.0.0.1;", "allow ::1;", "allow 192.168.0.0/16;", "deny all;"]
    require(rules == expected and all(rule in top_level for rule in expected),
            "13A 须在 server 层按顺序完整保留三个 allow 与 deny all，并禁止局部覆盖。")
    require(re.findall(r"(?<!\S)satisfy [^;{}]+;", config) == ["satisfy all;"] and "satisfy all;" in top_level,
            "13A 须在 server 层固定 satisfy all，防止继承宽松的访问规则。")
    require(not re.search(r"(?<!\S)(?:real_ip_header|set_real_ip_from|include)\b", config),
            "13A 不能改变内网访问判定或载入未经此脚本检查的配置。")
    upstreams = re.findall(r"(?<!\S)proxy_pass ([^;{}]+);", config)
    require(upstreams and all(re.match(r"^http://127[.]0[.]0[.]1:2838[01](?:\$|/|$)", url) for url in upstreams),
            "13A 只能转发至 iS3 的 Web 或平台 API 回环端口。")
    print("13A 通过：独立 IPv4 8443 TLS 站点，固定内网白名单和 iS3 回环转发。")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--public-only", action="store_true", help="校验 Compose 与 13B，不读取 13A 模板")
    parser.add_argument("--compose-bin", type=Path, help="独立 Compose 插件的文件路径")
    parser.add_argument("--production", action="store_true", help="同时校验独立生产编排")
    parser.add_argument("--render-public", action="store_true", help="按公网清单生成 13B 配置并输出到标准输出")
    args = parser.parse_args()
    try:
        tasks = json.loads((ROOT / "agent-tasks.json").read_text())
        openapi = json.loads((ROOT / "platform.openapi.json").read_text())
        if args.render_public:
            target = tasks["deploymentTarget"]
            rules = public_api_rules(tasks["publicReleaseGovernance13B"]["publicAllowlist13B"])
            sys.stdout.write(public_configuration(urlsplit(target["publicDomain"]).hostname, target["tlsCertDir"], rules))
            return 0
        check_compose(compose_model(args.compose_bin))
        check_public(tasks, openapi)
        if args.production:
            check_production(args.compose_bin)
        if not args.public_only:
            trial = compose_model(args.compose_bin, trial=True)
            check_compose(trial, label="Compose 13A 固定端")
            check_trial_data(trial)
            check_restricted()
    except (ValueError, KeyError, OSError, subprocess.TimeoutExpired) as error:
        print(f"发布预检失败：{error}", file=sys.stderr)
        return 1
    print("本地发布预检通过。TLS、实际网关响应和 13A/13B 授权由各自阶段核验。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
