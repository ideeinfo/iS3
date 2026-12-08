#!/usr/bin/env python3
"""Provision a short-lived bearer for the isolated iS3 sandbox environment."""

import argparse
import base64
import binascii
import hmac
import json
import os
from pathlib import Path
import time


def compact_json(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def b64url(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=")


def operation_roles():
    contract = Path(__file__).resolve().parents[1] / "platform.openapi.json"
    platform = json.loads(contract.read_text(encoding="utf-8"))
    return {
        role
        for path in platform["paths"].values()
        for operation in path.values()
        if isinstance(operation, dict)
        for role in operation.get("x-roles", [])
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--principal", required=True)
    parser.add_argument("--role", action="append", choices=sorted(operation_roles()), required=True)
    scope = parser.add_mutually_exclusive_group()
    scope.add_argument("--object", action="append")
    scope.add_argument("--all-objects", action="store_true")
    parser.add_argument("--ttl-seconds", type=int, default=600)
    parser.add_argument("--gateway-site")
    parser.add_argument("--gateway-id")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    roles = set(args.role)
    if len(roles) > 1 and roles.intersection({"adapter", "worker", "config_assistant"}):
        parser.error("service and agent credentials each require a single role")
    if {"operator", "authorizer"} <= roles:
        parser.error("operators and independent signers need separate credentials")

    if args.gateway_site is not None or args.gateway_id is not None:
        if roles != {"adapter"} or not (args.gateway_site or "").strip() or not (args.gateway_id or "").strip():
            parser.error("gateway scope requires an adapter role, site and gateway ID")

    if os.environ.get("IS3_MODE") != "sandbox":
        parser.error("local provisioning requires IS3_MODE=sandbox")
    if not 1 <= args.ttl_seconds <= 900:
        parser.error("session lifetime must be between 1 and 900 seconds")
    if any(not value.strip() for value in [args.project, args.principal, *(args.object or [])]):
        parser.error("project, principal and object IDs cannot be blank")
    try:
        key = base64.b64decode(os.environ.get("IS3_SESSION_SIGNING_KEY_BASE64", ""), validate=True)
    except (ValueError, binascii.Error):
        parser.error("IS3_SESSION_SIGNING_KEY_BASE64 is invalid")
    if len(key) < 32:
        parser.error("IS3_SESSION_SIGNING_KEY_BASE64 must encode at least 32 bytes")

    issued = int(time.time())
    header = {"alg": "HS256", "typ": "JWT"}
    claims = {
        "iss": "is3-poc-platform",
        "aud": "is3-platform-api",
        "sub": args.principal,
        "iat": issued,
        "exp": issued + args.ttl_seconds,
        "projectId": args.project,
        "roles": sorted(roles),
        "objectIds": sorted(set(args.object or [])),
        "allObjects": args.all_objects,
    }
    if args.gateway_site is not None:
        claims.update(gatewaySite=args.gateway_site, gatewayId=args.gateway_id)
    unsigned = b".".join((b64url(compact_json(header)), b64url(compact_json(claims))))
    token = unsigned + b"." + b64url(hmac.digest(key, unsigned, "sha256"))
    if len(token) > 8192:
        parser.error("the object scope exceeds the maximum session token size")
    try:
        fd = os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as output:
            output.write(token + b"\n")
    except OSError as error:
        parser.exit(1, f"Cannot write the session file: {error.strerror}\n")


if __name__ == "__main__":
    main()
