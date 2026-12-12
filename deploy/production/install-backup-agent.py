#!/usr/bin/env python3
"""在接收端安装当前用户专属的异机备份任务，复用受信任的 SSH 主机记录。"""
import argparse
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys

LABEL = "ai.ontobase.is3.backup-pull"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--since", required=True)
    parser.add_argument("--host", required=True)
    parser.add_argument("--library-sha", required=True)
    parser.add_argument("--pg-restore", required=True, type=Path)
    parser.add_argument("--local-receiver", action="store_true",
                        help="限异机拉取，接收端使用本机私有目录并保留最近七天的副本")
    args = parser.parse_args()
    os.umask(0o077)
    domain = f"gui/{os.getuid()}"
    subprocess.run([sys.executable, "-c", "import cryptography"], check=True)
    subprocess.run([args.pg_restore, "--version"], check=True)
    home = Path.home() / "Library"
    app = home / "Application Support" / LABEL
    app.mkdir(mode=0o700, exist_ok=True)
    if not args.root.parent.is_dir() or (not args.local_receiver and args.root.parent.stat().st_dev == app.stat().st_dev):
        parser.error("请指定另一块已挂载磁盘上的备份目录")
    args.root.mkdir(mode=0o700, exist_ok=True)
    key = app / "backup.key"
    if not key.exists():
        if any(args.root.glob("*.gcm")):
            raise ValueError("已有密文，须先取回原密钥")
        with key.open("xb") as target:
            target.write(os.urandom(32))
    for name in ("replicate-backup.py", "verify-backup-files.py"):
        stage = app / (name + ".new")
        shutil.copyfile(Path(__file__).with_name(name), stage)
        stage.replace(app / name)
    command = [sys.executable, str(app / "replicate-backup.py"), "--root", str(args.root.resolve()),
               "--key", str(key), "--library-sha", args.library_sha, "--pg-restore", str(args.pg_restore),
               "--since", args.since, "--host", args.host]
    if args.local_receiver:
        command.append("--local-receiver")
    job = home / "LaunchAgents" / (LABEL + ".plist")
    job.parent.mkdir(exist_ok=True)
    for filename in ("pull.log", "failure.log"):
        (app / filename).touch(mode=0o600)
        (app / filename).chmod(0o600)
    content = dict(Label=LABEL, ProgramArguments=command, RunAtLoad=True,
                   StartCalendarInterval=dict(Hour=2, Minute=40), StartInterval=3600,
                   StandardOutPath=str(app / "pull.log"), StandardErrorPath=str(app / "failure.log"),
                   ProcessType="Background", ThrottleInterval=60)
    tmp = job.with_suffix(".new")
    tmp.write_bytes(plistlib.dumps(content))
    tmp.replace(job)
    if subprocess.run(["launchctl", "print", domain + "/" + LABEL], stdout=subprocess.DEVNULL,
                      stderr=subprocess.DEVNULL).returncode == 0:
        subprocess.run(["launchctl", "bootout", domain + "/" + LABEL], check=True)
    subprocess.run(["launchctl", "bootstrap", domain, str(job)], check=True)
    print("已启用登录时、每天 02:40 及每小时补拉。结果见任务目录 status.json。")


if __name__ == "__main__":
    main()
