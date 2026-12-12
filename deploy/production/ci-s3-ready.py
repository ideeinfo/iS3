"""只在发布测试的独立对象存储上确认建桶、写入及回读能力。"""
from contextlib import closing
import os
import sys
import time
import uuid


def probe(client, sleep=time.sleep):
    bucket = "is3-ci-ready-" + uuid.uuid4().hex
    key = "ready"
    content = uuid.uuid4().bytes
    client.create_bucket(Bucket=bucket)
    try:
        for attempt in range(5):
            try:
                client.put_object(Bucket=bucket, Key=key, Body=content)
                with client.get_object(Bucket=bucket, Key=key)["Body"] as body:
                    if body.read() != content:
                        raise ValueError("对象存储回读内容不一致")
                return
            except client.exceptions.ClientError as error:
                status = error.response.get("ResponseMetadata", {}).get("HTTPStatusCode", 0)
                if status not in (500, 502, 503, 504) or attempt == 4:
                    raise
                print(f"测试存储暂未就绪，HTTP {status}，等待第 {attempt + 2} 次读写检查", flush=True)
                sleep(2 ** attempt)
    finally:
        client.delete_object(Bucket=bucket, Key=key)
        client.delete_bucket(Bucket=bucket)


if __name__ == "__main__":
    import boto3
    from botocore.config import Config

    if os.environ.get("S3_ENDPOINT") != "http://assets:8333":
        sys.exit("仅允许在测试编排内部执行对象读写检查")
    config = Config(s3={"addressing_style": "path"}, connect_timeout=3, read_timeout=12,
                    retries={"total_max_attempts": 1}, request_checksum_calculation="when_required",
                    response_checksum_validation="when_required")
    client = boto3.client("s3", endpoint_url=os.environ["S3_ENDPOINT"], region_name="us-east-1", config=config)
    with closing(client):
        probe(client)
    print("测试存储写入、原样回读和清理通过")
