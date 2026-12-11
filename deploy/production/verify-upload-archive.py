"""校验旧版上传文件与同一数据库快照登记的摘要。"""

import hashlib
import json
import sys
import tarfile
from pathlib import Path


def verify(inventory, archive):
    references = json.loads(inventory.read_text(encoding="utf-8"))["uploads"]
    with tarfile.open(archive) as packed:
        names = {member.name.removeprefix("./"): member for member in packed.getmembers() if member.isfile()}
        for name, expected in references.items():
            member = names.get(name)
            if member is None:
                raise ValueError("备份缺少数据库引用的历史上传文件")
            with packed.extractfile(member) as content:
                sha256 = hashlib.sha256()
                for chunk in iter(lambda: content.read(1024 * 1024), b""):
                    sha256.update(chunk)
                if sha256.hexdigest() != expected.lower():
                    raise ValueError("历史上传文件摘要不一致")
    print(f"已核验历史上传文件 {len(references)} 件")


if __name__ == "__main__":
    verify(Path(sys.argv[1]), Path(sys.argv[2]))
