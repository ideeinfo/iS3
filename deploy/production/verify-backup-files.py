"""逐件核对快照内的对象、上传文件以及历史工程的独立只读归档。"""
import hashlib
import json
import sys
import tarfile
from pathlib import Path


def digest(stream):
    h = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        h.update(chunk)
    return h.hexdigest()


def check_tar(path, expected):
    remaining = dict(expected)
    with tarfile.open(path, "r|*") as archive:
        for entry in archive:
            name = entry.name.removeprefix("./")
            if name not in expected:
                continue
            if name not in remaining or not entry.isfile():
                raise ValueError("归档存在重复键或非文件条目")
            with archive.extractfile(entry) as stream:
                if digest(stream) != remaining.pop(name).lower():
                    raise ValueError("归档内容与登记摘要不符")
    if remaining:
        raise ValueError(f"归档缺少 {len(remaining)} 个引用文件")


def verify(root, inventory, library=None):
    objects = {}
    folder = root / "s3"
    for index, item in enumerate(json.loads((folder / "manifest.json").read_text())):
        key = item["key"]
        file = folder / f"{index:010d}.object"
        if key in objects or file.name != item["filename"] or file.stat().st_size != item["size"]:
            raise ValueError("对象备份编号、长度或唯一性异常")
        with file.open("rb") as stream:
            objects[key] = digest(stream)
        if objects[key] != item["sha256"]:
            raise ValueError("对象备份内容损坏")
    if any(objects.get(k) != v.lower() for k, v in inventory["s3"].items()):
        raise ValueError("备份缺少主资产、包内或离线引用对象")
    check_tar(root / "legacy-uploads.tar", inventory["uploads"])
    refs = inventory.get("library", {})
    if refs:
        if not library:
            raise ValueError("历史库快照需要只读资料归档")
        prefix = {"sample": "samples/files/", "official": "official-cases/"}
        check_tar(library, {prefix[k.split(":", 1)[0]] + k.split(":", 1)[1]: v for k, v in refs.items()})
    print(f'实物核验通过，S3 {len(inventory["s3"])} 键，历史上传 {len(inventory["uploads"])} 键，独立资料 {len(refs)} 键')


if __name__ == "__main__":
    directory = Path(sys.argv[1])
    import os
    archive = (sys.argv[3] if len(sys.argv) > 3 else os.getenv("IS3_LIBRARY_ARCHIVE"))
    verify(directory, json.loads(Path(sys.argv[2]).read_text()), archive)
