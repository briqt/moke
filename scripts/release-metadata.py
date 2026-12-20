#!/usr/bin/env python3
"""Check a release tag against the app version and print its release notes."""
import re
import sys
from pathlib import Path


def release_notes(tag, gradle, changelog):
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z]+(?:\.[0-9A-Za-z]+)*)?", tag):
        sys.exit("Invalid release tag")
    version = tag[1:]
    # Reject ambiguous or computed versions instead of selecting one literal.
    candidates = [line for line in gradle.splitlines() if re.search(r"\bversionName\b", line)]
    assignment = rf'[ \t]*versionName[ \t]*=[ \t]*"{re.escape(version)}"[ \t]*'
    if len(candidates) != 1 or not re.fullmatch(assignment, candidates[0]):
        sys.exit("Expected a single literal versionName matching the release tag")

    lines = changelog.splitlines()
    headings = {}
    for index, line in enumerate(lines):
        match = re.fullmatch(r" {0,3}##(?:[ \t]+(.*))?", line)
        if match:
            headings[index] = (match[1] or "").strip(" \t")
    target = f"[{version}]"
    matches = [index for index, title in headings.items() if title.startswith(target)]
    if len(matches) != 1 or headings[matches[0]] != target:
        sys.exit(f"Expected exactly one changelog heading ## {target}")
    start = matches[0] + 1
    end = next((index for index in headings if index >= start), len(lines))
    body = "\n".join(lines[start:end]).strip()
    if not body:
        sys.exit(f"Empty release notes for {version}")
    return body


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("Usage: release-metadata.py TAG")
    print(release_notes(sys.argv[1], Path("app/build.gradle.kts").read_text(encoding="utf-8"),
                        Path("CHANGELOG.md").read_text(encoding="utf-8")))
