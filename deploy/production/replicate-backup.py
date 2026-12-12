#!/usr/bin/env python3
"""拉取已原子发布的快照，逐件验证后，加密写入另一台主机的独立磁盘。"""
import argparse
import datetime as dt
import fcntl
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import tarfile
import tempfile

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

checker = runpy.run_path(str(Path(__file__).with_name("verify-backup-files.py")))
verify = checker["verify"]
STAMP = r"20\d{6}T\d{6}Z"
FILES = {"database.dump", "database-inventory.json", "legacy-uploads.tar", "s3/manifest.json"}
MAGIC = b"IS3B1"
SSH = ["ssh", "-F", "/dev/null", "-oBatchMode=yes", "-oConnectTimeout=15", "-oStrictHostKeyChecking=yes",
       "-oServerAliveInterval=30", "-oServerAliveCountMax=3"]
SOURCE = "/var/backups/is3"


def checksum(file):
    with file.open("rb") as stream:
        return checker["digest"](stream)


def check(root, library, pg_restore):
    seen = set()
    for row in (root / "SHA256SUMS").read_text().splitlines():
        value, name = row.split("  ", 1)
        if name not in FILES or name in seen or checksum(root / name) != value:
            raise ValueError("快照清单异常或摘要不一致")
        seen.add(name)
    if seen != FILES:
        raise ValueError("快照清单缺项")
    subprocess.run([pg_restore, "--list", str(root / "database.dump")], stdout=subprocess.DEVNULL, check=True)
    inventory = json.loads((root / "database-inventory.json").read_text())
    if inventory.get("inventoryVersion") != 2:
        raise ValueError("仅复制已包含全部引用的第二版清单")
    verify(root, inventory, library)
    return {k: inventory[k] for k in ("flyway", "references", "projects", "assetVersions")}


def crypt(src, dest, key, label, decrypt=False):
    # 路径标识参与认证，防止互换同一密钥下的不同日期归档。
    with src.open("rb") as source, dest.open("xb") as output:
        remaining = src.stat().st_size
        if decrypt:
            if source.read(len(MAGIC)) != MAGIC or remaining < len(MAGIC) + 28:
                raise ValueError("副本头无效")
            nonce = source.read(12)
            source.seek(-16, 2)
            tag = source.read(16)
            source.seek(len(MAGIC) + 12)
            remaining -= len(MAGIC) + 28
            ctx = Cipher(algorithms.AES(key), modes.GCM(nonce, tag)).decryptor()
        else:
            nonce = os.urandom(12)
            output.write(MAGIC + nonce)
            ctx = Cipher(algorithms.AES(key), modes.GCM(nonce)).encryptor()
        ctx.authenticate_additional_data(MAGIC + label.encode())
        while remaining:
            chunk = source.read(min(remaining, 1024 * 1024))
            if not chunk:
                raise ValueError("副本被截断")
            output.write(ctx.update(chunk))
            remaining -= len(chunk)
        output.write(ctx.finalize())
        if not decrypt:
            output.write(ctx.tag)
        output.flush()
        os.fsync(output.fileno())


def publish(source, dest, key, work):
    if dest.exists():
        raise FileExistsError("已有副本受保护")
    with tempfile.TemporaryDirectory(prefix=".pending-", dir=dest.parent) as temp:
        pending = Path(temp) / dest.name
        crypt(source, pending, key, dest.name)
        probe = work / "校验临时文件"
        crypt(pending, probe, key, dest.name, True)
        if checksum(probe) != checksum(source):
            raise ValueError("解密校验失败")
        probe.unlink()
        os.link(pending, dest)


def unpack(archive, root):
    with tarfile.open(archive, "r:") as tar:
        for entry in tar:
            if not entry.isfile() or not (entry.name in FILES | {"SHA256SUMS"} or
                                          re.fullmatch(r"s3/\d{10}\.object", entry.name)):
                raise ValueError("快照文件不合法")
            path = root / entry.name
            path.parent.mkdir(parents=True, exist_ok=True)
            with tar.extractfile(entry) as source, path.open("xb") as output:
                shutil.copyfileobj(source, output)


def recover(root, stamp, library_sha, key, dest, pg_restore):
    if not re.fullmatch(STAMP, stamp) or dest.exists():
        raise ValueError("恢复目录必须为新目录，时间戳须合法")
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        work = Path(tmp)
        result = work / "restored"
        result.mkdir()
        for filename, output in [(stamp + ".tar.gcm", work / "snapshot.tar"),
                                 (library_sha + ".gcm", result / "official-library.tar.gz")]:
            crypt(root / filename, output, key, filename, True)
        lib = result / "official-library.tar.gz"
        if checksum(lib) != library_sha:
            raise ValueError("独立库摘要不一致")
        unpack(work / "snapshot.tar", result / stamp)
        info = check(result / stamp, lib, pg_restore)
        result.rename(dest)
        return info


def copy_remote(host, relative, local):
    subprocess.run(["rsync", "-rt", "--timeout=240", "-e", " ".join(SSH),
                    host + ":" + SOURCE + "/" + relative, str(local)], check=True, timeout=1800)


def rotate(root, stamps, receive, created):
    # 仅登记本机自动任务独占创建的密文。手工归档、同名替换件和源端已丢失的副本留给管理员核对。
    index = root / ".automatic.json"
    owned = json.loads(index.read_text()) if index.exists() else {}
    for stamp in created:
        owned[stamp] = checksum(root / (stamp + ".tar.gcm"))
    if len(stamps) > 2 and all((root / (s + ".tar.gcm")).is_file() for s in stamps[-2:]):
        for stamp in set(stamps).intersection(owned) - set(receive):
            file = root / (stamp + ".tar.gcm")
            if file.is_file() and not file.is_symlink() and checksum(file) == owned[stamp]:
                file.unlink()
                del owned[stamp]
    temp = root / ".automatic.new"
    temp.write_text(json.dumps(owned, sort_keys=True) + "\n")
    temp.replace(index)


def pull(args, key):
    listing = subprocess.check_output(SSH + [args.host, "cd " + SOURCE +
        " && for d in 20??????T??????Z; do test -f \"$d/SHA256SUMS\" && echo \"$d\"; done"],
        text=True, timeout=60).splitlines()
    stamps = sorted(s for s in listing if re.fullmatch(STAMP, s) and s >= args.since)
    if not stamps:
        raise ValueError("没有符合起始时间的已完成快照")
    latest = dt.datetime.strptime(stamps[-1], "%Y%m%dT%H%M%SZ").replace(tzinfo=dt.timezone.utc)
    # 仅轮换本任务创建、源端仍保留的自动副本。保留每日最新一份，并保留最近两份以便回退。
    receive = sorted(set({s[:8]: s for s in stamps}.values()) | set(stamps[-2:])) if args.local_receiver else stamps
    if args.local_receiver:
        days = sorted({s[:8] for s in stamps})[-7:]
        receive = [s for s in receive if s[:8] in days or s in stamps[-2:]]
    with tempfile.TemporaryDirectory(dir=args.key.parent) as temp:
        work = Path(temp)
        library = work / "official-library.tar.gz"
        packed = args.root / (args.library_sha + ".gcm")
        missing = [s for s in receive if not (args.root / (s + ".tar.gcm")).exists()]
        if packed.exists():
            if missing:
                crypt(packed, library, key, packed.name, True)
        else:
            copy_remote(args.host, args.library, library)
        if library.exists() and checksum(library) != args.library_sha:
            raise ValueError("独立归档与登记的 SHA-256 不一致")
        if not packed.exists():
            publish(library, packed, key, work)
        for stamp in missing:
            with tempfile.TemporaryDirectory(dir=work) as stage:
                current = Path(stage)
                source = current / stamp
                copy_remote(args.host, stamp, current)
                info = check(source, library, args.pg_restore)
                archive = current / "snapshot.tar"
                with tarfile.open(archive, "w") as tar:
                    for file in sorted(source.rglob("*")):
                        if file.is_file():
                            tar.add(file, arcname=str(file.relative_to(source)), recursive=False)
                publish(archive, args.root / (stamp + ".tar.gcm"), key, current)
                print("已核验并加密发布", stamp, info, flush=True)
        # 即使没有新快照，也核对最新副本和只读库，避免静默损坏。
        if stamps[-1] not in missing:
            recover(args.root, stamps[-1], args.library_sha, key, work / "check", args.pg_restore)
    if not dt.timedelta(minutes=-5) <= dt.datetime.now(dt.timezone.utc) - latest <= dt.timedelta(hours=28):
        raise ValueError("备份超过 28 小时未更新或时钟异常")
    if args.local_receiver:
        rotate(args.root, stamps, receive, missing)
    return dict(latest=stamps[-1], copied=len(missing), verified=True)


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--key", type=Path, required=True)
    parser.add_argument("--library-sha", required=True)
    parser.add_argument("--library", default="legacy-r5-20261211/official-library.tar.gz")
    parser.add_argument("--pg-restore", default="pg_restore")
    parser.add_argument("--host")
    parser.add_argument("--since")
    parser.add_argument("--restore")
    parser.add_argument("--dest", type=Path)
    parser.add_argument("--local-receiver", action="store_true",
                        help="限异机拉取，接收端使用本机私有目录并保留最近七天的副本")
    args = parser.parse_args()
    if not re.fullmatch("[a-f0-9]{64}", args.library_sha):
        parser.error("独立资料归档须指定可信摘要")
    if args.key.is_symlink() or args.key.stat().st_mode & 0o077 or args.key.stat().st_uid != os.getuid():
        raise ValueError("密钥所有者或权限不安全")
    key = args.key.read_bytes()
    if len(key) != 32:
        raise ValueError("需要 32 字节的独立密钥")
    if args.restore and args.dest:
        print(recover(args.root, args.restore, args.library_sha, key, args.dest, args.pg_restore))
        return
    if not re.fullmatch(STAMP, args.since or "") or not re.fullmatch(r"[\w.]+@[\w.-]+", args.host or ""):
        parser.error("请核对备份来源和起始时间")
    if not re.fullmatch(r"[\w-]+/official-library\.tar\.gz", args.library):
        parser.error("只读归档路径无效")
    with (args.key.parent / "pull.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        state = {"verified": False, "checkedAt": dt.datetime.now(dt.timezone.utc).isoformat()}
        try:
            if args.root.is_symlink() or (not args.local_receiver and args.root.stat().st_dev == args.key.stat().st_dev):
                raise ValueError("独立盘未挂载或和密钥位于同一磁盘")
            if args.local_receiver:
                if args.root.stat().st_mode & 0o077 or args.root.stat().st_uid != os.getuid():
                    raise ValueError("接收目录须为当前用户专用")
                if shutil.disk_usage(args.root).free < 5 * 1024**3:
                    raise ValueError("接收端剩余空间不足 5 GiB")
            state.update(pull(args, key))
        except Exception as exc:
            state["failure"] = type(exc).__name__
            raise
        finally:
            tmp = args.key.parent / "status.tmp"
            tmp.write_text(json.dumps(state, ensure_ascii=False) + "\n")
            tmp.replace(tmp.with_name("status.json"))
            print(state)


if __name__ == "__main__":
    main()
