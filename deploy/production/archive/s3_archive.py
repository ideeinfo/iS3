"""核对数据库中的资产摘要，逐件保存或恢复 S3 对象及其 S3 元数据。"""

import argparse
import hashlib
import json
import os
import sys
from pathlib import Path

import boto3
from botocore.config import Config
from botocore.exceptions import BotoCoreError, ClientError

CHUNK_BYTES = 1024 * 1024
S3_HEADERS = ("ContentType", "CacheControl", "ContentDisposition", "ContentEncoding", "ContentLanguage")


def digest(stream):
    checksum = hashlib.sha256()
    for chunk in iter(lambda: stream.read(CHUNK_BYTES), b""):
        checksum.update(chunk)
    return checksum.hexdigest()


def list_objects(s3, bucket):
    for page in s3.get_paginator("list_objects_v2").paginate(Bucket=bucket):
        yield from page.get("Contents", ())


def backup(s3, bucket, target, expected):
    target.mkdir()
    objects = []
    for index, entry in enumerate(list_objects(s3, bucket)):
        key = entry["Key"]
        response = s3.get_object(Bucket=bucket, Key=key, IfMatch=entry["ETag"])
        filename = f"{index:010d}.object"
        sha256 = hashlib.sha256()
        with response["Body"] as body, (target / filename).open("xb") as output:
            for chunk in iter(lambda: body.read(CHUNK_BYTES), b""):
                sha256.update(chunk)
                output.write(chunk)
        size = (target / filename).stat().st_size
        if size != entry["Size"] or size != response["ContentLength"]:
            raise ValueError("对象备份过程中文件长度发生变化")
        headers = {key: response[key] for key in S3_HEADERS if response.get(key)}
        objects.append(dict(key=key, filename=filename, size=size, sha256=sha256.hexdigest(),
                            metadata=response["Metadata"], headers=headers))
    verify_references(objects, expected)
    (target / "manifest.json").write_text(json.dumps(objects, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return len(objects)


def verify_references(objects, expected):
    saved = {item["key"]: item["sha256"] for item in objects}
    if len(saved) != len(objects) or any(saved.get(key) != sha.lower() for key, sha in expected.items()):
        raise ValueError("备份缺少数据库引用的对象或内容摘要不匹配")


def restore(s3, bucket, target, expected):
    objects = json.loads((target / "manifest.json").read_text(encoding="utf-8"))
    verify_references(objects, expected)
    if any(item["Name"] == bucket for item in s3.list_buckets()["Buckets"]):
        raise ValueError("恢复目标已存在相同的存储桶")
    for index, item in enumerate(objects):
        filename = f"{index:010d}.object"
        source = target / filename
        if item["filename"] != filename or source.stat().st_size != item["size"]:
            raise ValueError("对象归档结构或文件长度不一致")
        with source.open("rb") as file:
            if digest(file) != item["sha256"]:
                raise ValueError("对象归档摘要不一致")
    s3.create_bucket(Bucket=bucket)
    for item in objects:
        s3.upload_file(str(target / item["filename"]), bucket, item["key"],
                       ExtraArgs={**item["headers"], "Metadata": item["metadata"]})
        response = s3.get_object(Bucket=bucket, Key=item["key"])
        with response["Body"] as body:
            if (response["ContentLength"] != item["size"] or response["Metadata"] != item["metadata"]
                    or digest(body) != item["sha256"]):
                raise ValueError("恢复后的 S3 内容或元数据校验失败")
    if sum(1 for _ in list_objects(s3, bucket)) != len(objects):
        raise ValueError("恢复后的 S3 对象数不一致")
    return len(objects)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("backup", "restore"))
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    s3 = boto3.client("s3", endpoint_url=os.environ["S3_ENDPOINT"], region_name="us-east-1", config=Config(
        s3={"addressing_style": "path"}, retries={"mode": "standard", "max_attempts": 4},
        request_checksum_calculation="when_required", response_checksum_validation="when_required",
    ))
    try:
        info = json.loads((args.directory / "database-inventory.json").read_text(encoding="utf-8"))
        operation = backup if args.operation == "backup" else restore
        count = operation(s3, os.environ["IS3_ASSETS_BUCKET"], args.directory / "s3", info["s3"])
    except ClientError as error:
        print(f"S3 操作失败（{error.operation_name} HTTP {error.response['ResponseMetadata']['HTTPStatusCode']}）", file=sys.stderr)
        return 1
    except (BotoCoreError, OSError, ValueError) as error:
        print(f"对象归档失败（{type(error).__name__}）" if not isinstance(error, ValueError) else str(error), file=sys.stderr)
        return 1
    print(f"已核验 S3 对象 {count} 件")
    return 0


if __name__ == "__main__":
    sys.exit(main())
