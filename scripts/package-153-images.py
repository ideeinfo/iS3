#!/usr/bin/env python3
"""Package and verify the ten fixed-site images without a registry or SSH."""

import argparse
import csv
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tarfile


ROOT = Path(__file__).resolve().parents[1]
PROJECT = "is3-poc-platform"
SERVICES = frozenset({
    "is3-base-api", "is3-iot-cpp-gateway", "is3-iot-py-service", "is3-web",
    "mosquitto-mqtt", "stub-agent-harness", "stub-data-pg", "stub-s3-seaweed",
    "stub-tongyan-algo", "valkey-bus",
})
ARCHIVE = "images.tar.gz"
BUNDLE = "bundle.json"
DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
PLATFORM = re.compile(r"linux/[a-z0-9]+")
BLOB_PATH = re.compile(r"blobs/sha256/[0-9a-f]{64}")
CHUNK = 1024 * 1024
MAX_METADATA = 2 * CHUNK


def require(condition, message):
    if not condition:
        raise ValueError(message)


def local_environment():
    return {key: os.environ[key] for key in ("PATH", "HOME", "DOCKER_CONFIG") if key in os.environ}


def docker_command(socket):
    if socket is None:
        socket = os.environ.get("DOCKER_HOST")
    if socket is None:
        socket = subprocess.check_output(
            ["docker", "context", "inspect", "--format", "{{ .Endpoints.docker.Host }}"],
            env=local_environment(), text=True,
        ).strip()
    require(socket.startswith("unix:///"), "Only a local Unix Docker socket may be used.")
    require(stat.S_ISSOCK(Path(socket.removeprefix("unix://")).stat().st_mode),
            "The local Docker socket does not exist or is not a socket.")
    return ["docker", "--host", socket]


def docker_output(docker, *args):
    return subprocess.check_output(docker + list(args), env=local_environment(), text=True)


def scoped_name(service):
    return f"{PROJECT}-{service}:latest"


def compose_sources(docker, prefix):
    def model(*files):
        arguments = [arg for name in files for arg in ("-f", str(ROOT / name))]
        return json.loads(docker_output(docker, "compose", "--env-file", os.devnull,
                                        *arguments, "config", "--format", "json"))

    source = model("docker-compose.poc.yml")
    target = model("docker-compose.poc.yml", "deploy/compose.step13a.yml")
    require(source["name"] == target["name"] == PROJECT and
            source["services"].keys() == target["services"].keys() == SERVICES,
            "The Compose models must describe the same ten fixed-site services.")
    require(all(target["services"][name].get("image") == scoped_name(name) for name in SERVICES),
            "Every 13A service must use its own scoped deployment tag.")
    return {
        name: f"{prefix}-{name}:latest" if "build" in service else service["image"]
        for name, service in sorted(source["services"].items())
    }


def check_engine_platform(docker, platform):
    os_name, arch = docker_output(docker, "info", "--format", "{{.OSType}} {{.Architecture}}").split()
    arch = {"aarch64": "arm64", "x86_64": "amd64"}.get(arch, arch)
    require(f"{os_name}/{arch}" == platform,
            f"Docker engine runs {os_name}/{arch}, but this bundle requires {platform}.")


def read_acceptance(path, sources, platform):
    with path.open(encoding="utf-8", newline="") as stream:
        rows = list(csv.DictReader(stream, delimiter="\t"))
    by_image = {row["image"]: row for row in rows}
    require(len(rows) == len(by_image) == len(SERVICES) and by_image.keys() == set(sources.values()),
            "Acceptance evidence must name each of the ten source images exactly once.")
    images = []
    for service, source in sources.items():
        row = by_image[source]
        image_id = row["local image ID"]
        require(row["platform"] == platform and DIGEST.fullmatch(image_id),
                f"Acceptance evidence for {source} must include the chosen platform and full image ID.")
        images.append({"service": service, "source": source, "target": scoped_name(service),
                       "acceptanceId": image_id})
    return images


def inspect_images(docker, names, platform=None):
    if not names:
        return {}
    options = ["--platform", platform] if platform else []
    inspect = json.loads(docker_output(docker, "image", "inspect", *options, *names))
    require(len(inspect) == len(names), "Docker did not return every requested image.")
    return dict(zip(names, inspect))


def present_tags(docker):
    output = docker_output(docker, "image", "ls", "--format", "{{.Repository}}:{{.Tag}}")
    return set(output.splitlines())


def info_platform(info):
    return f"{info['Os']}/{info['Architecture']}"


def fingerprint(stream):
    stream.seek(0)
    digest = hashlib.sha256()
    for chunk in iter(lambda: stream.read(CHUNK), b""):
        digest.update(chunk)
    return {"name": ARCHIVE, "bytes": stream.tell(), "sha256": digest.hexdigest()}


def archive_stamp(stream):
    info = os.fstat(stream.fileno())
    require(stat.S_ISREG(info.st_mode), "The archive must be a regular file.")
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns


def archive_inventory(stream):
    stream.seek(0)
    inventory = {}
    with tarfile.open(fileobj=stream, mode="r|gz") as archive:
        for item in archive:
            if item.isdir() and item.name in {"blobs", "blobs/sha256", "."}:
                continue
            named = item.name in {"manifest.json", "index.json", "oci-layout", "repositories"}
            blob = BLOB_PATH.fullmatch(item.name)
            require(item.isfile() and (named or blob) and item.name not in inventory,
                    f"Unexpected entry in image archive: {item.name}")
            require(not named or item.size <= MAX_METADATA, f"Metadata is too large: {item.name}")
            digest = hashlib.sha256()
            content = bytearray() if item.size <= MAX_METADATA else None
            with archive.extractfile(item) as member:
                for data in iter(lambda: member.read(CHUNK), b""):
                    digest.update(data)
                    if content is not None:
                        content.extend(data)
            if blob:
                require(digest.hexdigest() == item.name.rsplit("/", 1)[-1],
                        f"Blob digest mismatch: {item.name}")
            document = None
            if content is not None:
                try:
                    document = json.loads(content)
                except (UnicodeError, ValueError):
                    require(not named, f"Invalid JSON in {item.name}")
            inventory[item.name] = (item.size, document)
    return inventory


def blob_path(digest):
    require(DIGEST.fullmatch(digest), "Invalid OCI descriptor digest.")
    return "blobs/" + digest.replace(":", "/", 1)


def descriptor(item, inventory):
    size, document = inventory[blob_path(item["digest"])]
    require(size == item["size"], f"Incorrect descriptor size for {item['digest']}.")
    return document


def runtime_images(item, inventory):
    document = descriptor(item, inventory)
    require(isinstance(document, dict), "Invalid OCI image metadata.")
    if "manifests" in document:
        for child in document["manifests"]:
            # An index can refer to architectures absent from the saved Docker store.
            if blob_path(child["digest"]) in inventory:
                yield from runtime_images(child, inventory)
        return
    config = document["config"]
    content = descriptor(config, inventory)
    platform = f"{content['os']}/{content['architecture']}"
    layers = document["layers"]
    for layer in layers:
        descriptor(layer, inventory)
    if platform != "unknown/unknown":
        yield platform, item["digest"], config["digest"], [blob_path(layer["digest"]) for layer in layers]


def bare_tag(value):
    return value.removeprefix("docker.io/library/")


def describe_archive(stream, images, platform):
    inventory = archive_inventory(stream)
    index = inventory["index.json"][1]
    legacy = inventory["manifest.json"][1]
    roots = {}
    attestations = []
    for item in index["manifests"]:
        annotations = item.get("annotations", {})
        named = annotations.get("io.containerd.image.name")
        if named is None:
            attestations.append(item)
            continue
        tag = bare_tag(named)
        require(tag not in roots, f"Duplicate OCI archive tag: {tag}")
        roots[tag] = item
    root_ids = {item["digest"] for item in roots.values()}
    for item in attestations:
        annotations = item.get("annotations", {})
        require(item["mediaType"] == "application/vnd.oci.image.manifest.v1+json" and
                "org.opencontainers.image.ref.name" not in annotations and
                annotations.get("io.containerd.manifest.subject") in root_ids and
                not list(runtime_images(item, inventory)),
                "Only untagged attestations attached to a scoped image are allowed.")
    legacy_tags = {}
    for item in legacy:
        for named in item["RepoTags"]:
            tag = bare_tag(named)
            require(tag not in legacy_tags, f"Duplicate Docker archive tag: {tag}")
            legacy_tags[tag] = item
    allowed = {image["target"] for image in images}
    require(roots.keys() == legacy_tags.keys() == allowed,
            "The OCI and Docker manifests must contain exactly the ten scoped iS3 tags.")
    if "repositories" in inventory:
        repositories = inventory["repositories"][1]
        require({bare_tag(f"{repo}:{tag}") for repo, tags in repositories.items() for tag in tags} == allowed,
                "The legacy repository map contains unexpected tags.")
    described = []
    for image in images:
        tag = image["target"]
        item = roots[tag]
        require(item["digest"] == image["acceptanceId"], f"Archive changed the accepted image ID for {tag}.")
        native = list(runtime_images(item, inventory))
        require(len(native) == 1 and native[0][0] == platform,
                f"{tag} must contain exactly one runnable image for {platform}.")
        _, manifest_id, config_id, layers = native[0]
        require(legacy_tags[tag]["Config"] == blob_path(config_id) and legacy_tags[tag]["Layers"] == layers,
                f"The Docker manifest disagrees with the verified OCI image for {tag}.")
        described.append({**image, "platformManifestId": manifest_id, "configId": config_id})
    return described


def check_bundle(directory, stream, expected_sha256):
    document = json.loads((directory / BUNDLE).read_text(encoding="utf-8"))
    platform = document["platform"]
    images = document["images"]
    require(document["schemaVersion"] == 1 and document["project"] == PROJECT and PLATFORM.fullmatch(platform),
            "Invalid 13A bundle manifest.")
    require(len(images) == len(SERVICES) and {image["service"] for image in images} == SERVICES,
            "The bundle must record all ten services exactly once.")
    expected_keys = {"service", "source", "target", "acceptanceId", "platformManifestId", "configId"}
    require(all(image.keys() == expected_keys and image["source"] and
                image["target"] == scoped_name(image["service"]) and
                DIGEST.fullmatch(image["acceptanceId"]) for image in images),
            "The bundle contains incomplete image evidence, an invalid image ID, or a non-scoped tag.")
    identity = fingerprint(stream)
    require(document["archive"] == identity, "Compressed archive name, size, or SHA-256 does not match.")
    if expected_sha256 is not None:
        require(identity["sha256"] == expected_sha256, "Archive does not match the supplied SHA-256.")
    require(images == describe_archive(stream, images, platform),
            "Archive image descriptors do not match the bundle manifest.")
    print(f"Verified {len(images)} scoped images for {platform}. Archive SHA-256: {document['archive']['sha256']}")
    return document


def verify_local_aliases(docker, images, platform, exact=True):
    existing = present_tags(docker)
    names = [image["target"] for image in images if image["target"] in existing]
    current = inspect_images(docker, names, platform=platform if exact else None)
    for image in images:
        tag = image["target"]
        if tag in current:
            info = current[tag]
            known_ids = {image["acceptanceId"]}
            if not exact:
                known_ids.update((image["platformManifestId"], image["configId"]))
            require(info_platform(info) == platform and info["Id"] in known_ids,
                    f"Refusing to overwrite a different image under {tag}.")
    return set(current)


def pack(args):
    docker = docker_command(args.docker_host)
    sources = compose_sources(docker, args.source_prefix)
    images = read_acceptance(args.evidence, sources, args.platform)
    roots = inspect_images(docker, list(sources.values()))
    # Docker tags the image index, while platform inspection identifies its runnable image.
    source_ids = {source: info["Id"] for source, info in roots.items()}
    current = inspect_images(docker, sorted(set(source_ids.values())), platform=args.platform)
    for image in images:
        info = current[source_ids[image["source"]]]
        require(info["Id"] == image["acceptanceId"] and info_platform(info) == args.platform,
                f"Source image changed since acceptance: {image['source']}")
    existing = verify_local_aliases(docker, images, args.platform)
    created = []
    args.output.mkdir(mode=0o700)
    archive = args.output / ARCHIVE
    metadata = args.output / BUNDLE
    try:
        for image in images:
            tag = image["target"]
            if tag not in existing:
                docker_output(docker, "image", "tag", source_ids[image["source"]], tag)
                created.append(tag)
        require(len(verify_local_aliases(docker, images, args.platform)) == len(images),
                "A scoped alias disappeared during staging.")
        command = docker + ["image", "save", "--platform", args.platform, *[image["target"] for image in images]]
        with subprocess.Popen(command, stdout=subprocess.PIPE, env=local_environment()) as process, \
                process.stdout, archive.open("xb") as raw, \
                gzip.GzipFile(fileobj=raw, mode="wb", filename="", compresslevel=1, mtime=0) as compressed:
            shutil.copyfileobj(process.stdout, compressed, CHUNK)
            require(process.wait() == 0, "Docker failed to save the scoped images.")
        with archive.open("rb") as stream:
            images = describe_archive(stream, images, args.platform)
            identity = fingerprint(stream)
        manifest = {"schemaVersion": 1, "project": PROJECT, "platform": args.platform,
                    "archive": identity, "images": images}
        with metadata.open("x", encoding="utf-8") as stream:
            json.dump(manifest, stream, indent=2)
            stream.write("\n")
        print(f"Packaged {len(images)} scoped images in {args.output}. Archive SHA-256: {manifest['archive']['sha256']}")
    except BaseException:
        archive.unlink(missing_ok=True)
        metadata.unlink(missing_ok=True)
        args.output.rmdir()
        raise
    finally:
        expected = {image["target"]: source_ids[image["source"]] for image in images}
        for tag in created:
            current_id = docker_output(docker, "image", "inspect", "--format", "{{.Id}}", tag).strip()
            if current_id == expected[tag]:
                docker_output(docker, "image", "rm", "--no-prune", tag)


def load(docker, manifest, stream, stamp):
    platform, images = manifest["platform"], manifest["images"]
    check_engine_platform(docker, platform)
    compose_sources(docker, "is3-r3-acceptance-build")
    existing = verify_local_aliases(docker, images, platform, exact=False)
    if len(existing) != len(images):
        require(archive_stamp(stream) == stamp, "The archive changed before Docker import.")
        stream.seek(0)
        subprocess.run(docker + ["image", "load"], stdin=stream, env=local_environment(), check=True)
    require(len(verify_local_aliases(docker, images, platform, exact=False)) == len(images),
            "Docker did not load every verified image under its scoped tag.")
    print(f"Verified {len(images)} installed scoped images on the local Docker engine for {platform}.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--docker-host", help="Explicit local Unix socket for pack or load")
    commands = parser.add_subparsers(dest="command", required=True)
    package = commands.add_parser("pack", help="Package the images recorded by local acceptance")
    package.add_argument("--platform", required=True)
    package.add_argument("--evidence", required=True, type=Path,
                         help="Acceptance local-images.tsv with IDs from docker image inspect --platform")
    package.add_argument("--source-prefix", default="is3-r3-acceptance-build")
    package.add_argument("--output", required=True, type=Path, help="New bundle directory")
    for name, note in (("verify", "Verify the bundle fully offline"),
                       ("load", "Verify and load into a local Unix Docker engine")):
        command = commands.add_parser(name, help=note)
        command.add_argument("directory", type=Path)
        command.add_argument("--expected-sha256", help="Pin the archive to the independently recorded SHA-256")
    args = parser.parse_args()
    try:
        if args.command == "pack":
            require(PLATFORM.fullmatch(args.platform), "Use the exact Linux platform, such as linux/arm64.")
            require(re.fullmatch(r"[a-z0-9][a-z0-9._-]*", args.source_prefix), "Invalid local source image prefix.")
            pack(args)
        else:
            archive = args.directory / ARCHIVE
            descriptor = os.open(archive, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            with os.fdopen(descriptor, "rb") as stream:
                initial = archive_stamp(stream)
                manifest = check_bundle(args.directory, stream, args.expected_sha256)
                require(archive_stamp(stream) == initial, "The archive changed during verification.")
                if args.command == "load":
                    load(docker_command(args.docker_host), manifest, stream, initial)
    except (OSError, ValueError, KeyError, TypeError, AttributeError, tarfile.TarError,
            subprocess.CalledProcessError, KeyboardInterrupt) as error:
        print(f"13A image bundle: {error or 'interrupted'}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
