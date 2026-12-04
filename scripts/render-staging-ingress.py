#!/usr/bin/env python3
"""Use the production 13B policy on a dedicated staging listener."""

import argparse
import re
from pathlib import Path


def render(config: str, hostname: str) -> str:
    label = r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
    if len(hostname) > 253 or not re.fullmatch(rf"{label}(?:\.{label})+", hostname):
        raise ValueError("Staging must use a DNS hostname.")

    policy, redirect, tls_server = config.split("\nserver {")
    server_name = re.search(r"^    server_name ([a-z0-9.-]+);$", tls_server, re.MULTILINE)
    if "listen 80;" not in redirect or "listen 443 ssl;" not in tls_server or not server_name:
        raise ValueError("Expected the HTTP redirect and production 13B TLS server.")
    if hostname == server_name[1]:
        raise ValueError("Staging must use a distinct hostname.")

    policy, replaced = re.subn(
        r"^geo \$realip_remote_addr \$is3_lan_peer \{[^}]+\}",
        "map $request_method $is3_lan_peer {\n    default 0;\n}",
        policy,
        flags=re.MULTILINE,
    )
    if replaced != 1:
        raise ValueError("Expected the production 13B peer classification.")

    tls_server = re.sub(
        r"^    (?:listen |ssl_)[^\n]*\n", "", tls_server, flags=re.MULTILINE
    ).replace(server_name[1], hostname)

    upstreams = []
    for published, name, service in (
        ("28381", "staging_api", "is3-base-api:8080"),
        ("28380", "staging_web", "is3-web:80"),
    ):
        production_upstream = f"proxy_pass http://127.0.0.1:{published}$is3_ingress_uri;"
        if tls_server.count(production_upstream) != 1:
            raise ValueError(f"Expected the production proxy on port {published}.")
        upstreams.append(f"upstream {name} {{\n    server {service};\n}}")
        tls_server = tls_server.replace(
            production_upstream, f"proxy_pass http://{name}$is3_ingress_uri;"
        )

    return (
        policy.rstrip() + "\n\n" + "\n\n".join(upstreams)
        + "\n\nserver {\n    listen 80 default_server;" + tls_server
    )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("production_policy", type=Path)
    parser.add_argument("hostname")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    try:
        config = render(args.production_policy.read_text(encoding="utf-8"), args.hostname)
        args.output.write_text(config, encoding="utf-8")
    except (OSError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
