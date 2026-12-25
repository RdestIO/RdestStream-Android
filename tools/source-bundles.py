#!/usr/bin/env python3
"""Write the source bundles that licenses/components.json lists under "sourceBundles" into a directory.

    python3 tools/source-bundles.py -o out-source

A bundle is the corresponding source of LGPL code that the APK bundles in binary form: today libusb,
inside the UVCAndroid AAR. Each one is the GitHub archive of the pinned commit, checked against the
recorded tree hash and written again with sorted entries, fixed times and owners and no compression
timestamp, so that the same commit always gives the same bytes. GitHub's own archives are not
byte-stable, so the hash covers the unpacked tree instead: the SHA-256 of the lines
"<sha256 of the file>  <mode, 644 or 755>  <path>\\n" of every regular file, sorted by path, with the
archive's top directory left out. Links and other entry types are refused. A download that fails on
the network, with HTTP 408, 429 or a server error is tried again (ATTEMPTS, RETRY_DELAY_SECONDS,
RETRY_AFTER_CAP_SECONDS).

Stdlib only: the release workflow and scripts/source-bundles.sh run it in the image of tools/Dockerfile.
"""

from __future__ import annotations

import argparse
import datetime
import email.utils
import gzip
import hashlib
import http.client
import io
import json
import math
import sys
import tarfile
import time
import urllib.error
import urllib.request
from pathlib import Path

MAX_ARCHIVE_BYTES = 64 * 1024 * 1024
# A download that fails on the network, times out (HTTP 408), is rate-limited (HTTP 429) or meets a
# server error (HTTP 5xx) is tried again: three attempts in all, 30 seconds apart. After a 429 with
# Retry-After the next attempt waits that long instead, if it is at most RETRY_AFTER_CAP_SECONDS; a
# longer Retry-After, any other client error (the commit or repository is gone) and a tree hash that
# differs fail at once.
ATTEMPTS = 3
RETRY_DELAY_SECONDS = 30
RETRY_AFTER_CAP_SECONDS = 300
TRANSIENT_CLIENT_ERRORS = (408, 429)


def fail(message: str) -> None:
    sys.exit(f"source-bundles: {message}")


def read_members(data: bytes) -> list[tuple[tarfile.TarInfo, bytes]]:
    """The archive's directories and regular files with their contents, top directory stripped from the names."""
    members: list[tuple[tarfile.TarInfo, bytes]] = []
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
        for info in archive.getmembers():
            if info.type == tarfile.XGLTYPE or info.type == tarfile.XHDTYPE:
                continue
            parts = info.name.split("/", 1)
            name = parts[1].rstrip("/") if len(parts) == 2 else ""
            if name == "" and info.isdir():
                continue
            if name == "" or name.startswith("/") or ".." in name.split("/"):
                fail(f"unexpected entry {info.name!r}")
            if info.isdir():
                members.append((info.replace(name=name), b""))
            elif info.isfile():
                handle = archive.extractfile(info)
                assert handle is not None
                members.append((info.replace(name=name), handle.read()))
            else:
                fail(f"{info.name}: entry type {info.type!r} is not a regular file or directory")
    return members


def retry_after_seconds(value: str | None) -> int | None:
    """The wait a Retry-After value asks for, in whole seconds: delay-seconds or an HTTP-date. None when
    the header is missing or unreadable."""
    if value is None:
        return None
    value = value.strip()
    if value.isdigit():
        return int(value)
    try:
        when = email.utils.parsedate_to_datetime(value)
    except (TypeError, ValueError):
        return None
    if when.tzinfo is None:
        when = when.replace(tzinfo=datetime.timezone.utc)
    return max(0, math.ceil((when - datetime.datetime.now(datetime.timezone.utc)).total_seconds()))


def download(url: str) -> list[tuple[tarfile.TarInfo, bytes]]:
    """The unpacked archive at url, after up to ATTEMPTS tries."""
    for attempt in range(1, ATTEMPTS + 1):
        delay = RETRY_DELAY_SECONDS
        try:
            with urllib.request.urlopen(url, timeout=120) as response:
                data = response.read(MAX_ARCHIVE_BYTES + 1)
            if len(data) > MAX_ARCHIVE_BYTES:
                fail(f"{url}: larger than {MAX_ARCHIVE_BYTES} bytes")
            return read_members(data)
        except urllib.error.HTTPError as error:
            if error.code < 500 and error.code not in TRANSIENT_CLIENT_ERRORS:
                fail(f"{url}: HTTP {error.code}; README.md, \"Release\", says what to do when the upstream is gone")
            problem = f"HTTP {error.code}"
            if error.code == 429:
                wait = retry_after_seconds(error.headers.get("Retry-After"))
                if wait is not None and wait > RETRY_AFTER_CAP_SECONDS:
                    fail(f"{url}: HTTP 429, Retry-After {wait} s is more than {RETRY_AFTER_CAP_SECONDS} s; run the release again later")
                if wait is not None:
                    delay = wait
                    problem += f", Retry-After {wait} s"
        except (OSError, EOFError, http.client.HTTPException, tarfile.TarError) as error:
            problem = str(error) or type(error).__name__
        if attempt == ATTEMPTS:
            fail(f"{url}: {problem}, after {ATTEMPTS} attempts")
        print(f"source-bundles: {url}: {problem}; attempt {attempt + 1} of {ATTEMPTS} in {delay} s", file=sys.stderr)
        time.sleep(delay)
    raise AssertionError("unreachable")


def file_mode(info: tarfile.TarInfo) -> int:
    return 0o755 if info.mode & 0o111 else 0o644


def tree_hash(members: list[tuple[tarfile.TarInfo, bytes]]) -> str:
    lines = sorted(
        (info.name, f"{hashlib.sha256(content).hexdigest()}  {file_mode(info):o}  {info.name}\n")
        for info, content in members
        if info.isfile()
    )
    return hashlib.sha256("".join(line for _, line in lines).encode()).hexdigest()


def write_bundle(members: list[tuple[tarfile.TarInfo, bytes]], top: str, target: Path) -> None:
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w", format=tarfile.PAX_FORMAT) as archive:
        for info, content in sorted(members, key=lambda member: member[0].name):
            entry = tarfile.TarInfo(f"{top}/{info.name}")
            entry.mtime = 0
            entry.uid = entry.gid = 0
            entry.uname = entry.gname = ""
            if info.isdir():
                entry.type = tarfile.DIRTYPE
                entry.mode = 0o755
                archive.addfile(entry)
            else:
                entry.mode = file_mode(info)
                entry.size = len(content)
                archive.addfile(entry, io.BytesIO(content))
    with target.open("wb") as raw, gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0, compresslevel=9) as out:
        out.write(buffer.getvalue())


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("-o", "--output", required=True, type=Path, help="directory to write the bundles to")
    args = parser.parse_args()

    manifest = json.loads(Path("licenses/components.json").read_text(encoding="utf-8"))
    args.output.mkdir(parents=True, exist_ok=True)
    for bundle in manifest["sourceBundles"]:
        asset: str = bundle["asset"]
        if not asset.endswith("-source.tar.gz") or "/" in asset:
            fail(f"{asset}: the asset name must end in -source.tar.gz")
        members = download(bundle["url"])
        actual = tree_hash(members)
        if actual != bundle["treeSha256"]:
            fail(f"{bundle['url']}: tree hash {actual}, licenses/components.json records {bundle['treeSha256']}")
        target = args.output / asset
        write_bundle(members, asset.removesuffix(".tar.gz"), target)
        print(f"{hashlib.sha256(target.read_bytes()).hexdigest()}  {asset}")


if __name__ == "__main__":
    main()
