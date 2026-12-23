#!/usr/bin/env python3
"""Turn CHANGELOG.md into the changelog.json that a release attaches next to the APK and a server serves.

    python3 tools/changelog-json.py                       # writes out/changelog.json
    python3 tools/changelog-json.py --check               # parse and validate only
    python3 tools/changelog-json.py -o /tmp/changelog.json

The app reads this file to answer one question on the update card: what changes if I update from the
version installed on THIS device. So the parser is strict about the two fields that decide that -
the version code and the language sections - and refuses to emit a file it cannot vouch for. A
release that ships a silently empty entry would show the user an empty dialog, which is worse than
no button at all.

Expected shape (see CHANGELOG.md, which documents it for humans); a section for another two-letter
language may follow the en one:

    ## 1.4.3 (29) - 2026-09-23
    ### en
    - bullet

Stdlib only, no third-party imports: CI and the release workflow run it in the image of tools/Dockerfile.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

# "## 1.4.3 (29) - 2026-09-23", with the date optional and either a hyphen or an em dash before it.
HEADING = re.compile(
    r"^##\s+(?P<version>\S+)\s*\((?P<code>\d+)\)\s*(?:[-–—]\s*(?P<date>\d{4}-\d{2}-\d{2}))?\s*$"
)
LANGUAGE = re.compile(r"^###\s+(?P<lang>[A-Za-z]{2})\s*$")
BULLET = re.compile(r"^[-*]\s+(?P<text>.+?)\s*$")
CONTINUATION = re.compile(r"^\s{2,}(?P<text>\S.*?)\s*$")

# Plenty for years of releases and small enough that a device on a slow link is not punished for
# having skipped a dozen versions.
MAX_ENTRIES = 50


class ChangelogError(Exception):
    """A changelog we refuse to publish, with the line that caused it."""


def parse(text: str) -> list[dict]:
    entries: list[dict] = []
    entry: dict | None = None
    lang: str | None = None

    for number, raw in enumerate(text.splitlines(), start=1):
        line = raw.rstrip()

        heading = HEADING.match(line)
        if heading:
            entry = {
                "version": heading.group("version"),
                "version_code": int(heading.group("code")),
                "date": heading.group("date") or "",
                "notes": {},
                "line": number,
            }
            entries.append(entry)
            lang = None
            continue

        # A "## " heading that did not match is a typo in the one field the app orders by, not prose.
        if line.startswith("## "):
            raise ChangelogError(f"line {number}: expected '## <version> (<code>) - <date>', got: {line}")

        language = LANGUAGE.match(line)
        if language:
            if entry is None:
                raise ChangelogError(f"line {number}: language section before any version heading")
            lang = language.group("lang").lower()
            entry["notes"].setdefault(lang, [])
            continue

        if entry is None or lang is None:
            continue  # Preamble and the file's own documentation.

        bullet = BULLET.match(line)
        if bullet:
            entry["notes"][lang].append(bullet.group("text"))
            continue

        # A wrapped bullet: indented continuation of the previous one.
        continuation = CONTINUATION.match(raw)
        if continuation and entry["notes"][lang]:
            entry["notes"][lang][-1] += " " + continuation.group("text")

    return entries


def validate(entries: list[dict]) -> None:
    if not entries:
        raise ChangelogError("no version entries found")

    seen: dict[int, str] = {}
    for entry in entries:
        where = f"{entry['version']} ({entry['version_code']}), line {entry['line']}"
        if entry["version_code"] in seen:
            raise ChangelogError(f"duplicate version code {entry['version_code']}: {seen[entry['version_code']]} and {where}")
        seen[entry["version_code"]] = where

        filled = {lang: notes for lang, notes in entry["notes"].items() if notes}
        if not filled:
            raise ChangelogError(f"{where}: no notes in any language")
        if not filled.get("en"):
            # Loud, not fatal: the app falls back to any language, but English is its fallback for every other one.
            print(f"warning: {where}: missing notes for en", file=sys.stderr)
        entry["notes"] = filled


def build(text: str) -> dict:
    entries = parse(text)
    validate(entries)
    entries.sort(key=lambda e: e["version_code"], reverse=True)
    for entry in entries:
        entry.pop("line", None)
    return {"entries": entries[:MAX_ENTRIES]}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("-i", "--input", default=None, help="CHANGELOG.md (default: next to this script's repo root)")
    parser.add_argument("-o", "--output", default=None, help="where to write changelog.json (default: out/changelog.json)")
    parser.add_argument("--check", action="store_true", help="parse and validate without writing")
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parent.parent
    source = Path(args.input) if args.input else repo_root / "CHANGELOG.md"
    try:
        text = source.read_text(encoding="utf-8")
    except OSError as error:
        print(f"error: cannot read {source}: {error}", file=sys.stderr)
        return 2

    try:
        document = build(text)
    except ChangelogError as error:
        print(f"error: {source}: {error}", file=sys.stderr)
        return 1

    payload = json.dumps(document, ensure_ascii=False, indent=2) + "\n"
    versions = ", ".join(f"{e['version']} ({e['version_code']})" for e in document["entries"][:3])
    if args.check:
        print(f"ok: {len(document['entries'])} entries, newest: {versions}")
        return 0

    destination = Path(args.output) if args.output else repo_root / "out" / "changelog.json"
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(payload, encoding="utf-8")
    print(f"wrote {destination} ({len(document['entries'])} entries, newest: {versions})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
