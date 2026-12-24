#!/usr/bin/env python3
"""Extract and validate a version section from CHANGELOG.md for GitHub Releases.

Usage:
  python3 scripts/extract-changelog.py 1.4.8
  python3 scripts/extract-changelog.py 1.4.8 --out /tmp/release-notes.md
"""
import argparse
import pathlib
import re
import sys


def extract(text: str, version: str) -> str:
    ver = version.lstrip("v")
    # The "## v..." sections further down are those of upstream TailRemote.
    name = f"## CokacRemote {ver}"
    pattern = re.compile(rf"^{re.escape(name)}(?:[ \t]+\([^)\n]+\))?[ \t]*$", re.MULTILINE)
    match = pattern.search(text)
    if not match:
        raise ValueError(f"Section '{name}' not found in CHANGELOG.md")

    start = match.end()
    next_heading = re.search(r"^## ", text[start:], re.MULTILINE)
    body = text[start : start + next_heading.start()] if next_heading else text[start:]
    body = body.strip()

    if not body:
        raise ValueError(f"Section '{name}' is empty")

    return f"## What changed\n\n{body}\n"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("version", help="Release version (e.g. 1.4.8 or v1.4.8)")
    parser.add_argument("--changelog", default="CHANGELOG.md")
    parser.add_argument("--out", help="Optional output file path")
    args = parser.parse_args()

    path = pathlib.Path(args.changelog)
    if not path.is_file():
        print(f"Error: {path} not found", file=sys.stderr)
        return 1

    try:
        notes = extract(path.read_text(encoding="utf-8"), args.version)
    except ValueError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1

    if args.out:
        pathlib.Path(args.out).write_text(notes, encoding="utf-8")
    else:
        sys.stdout.write(notes)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
