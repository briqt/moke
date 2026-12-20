#!/usr/bin/env python3
"""Check a release tag against the app version and print its release notes."""
import re
import sys
from pathlib import Path


def release_notes(tag, gradle, changelog):
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z]+(?:\.[0-9A-Za-z]+)*)?", tag):
        sys.exit("Invalid release tag")
    version = tag[1:]
    names = re.findall(r'^[ \t]*versionName = "([^"\n]+)"[ \t]*$', gradle, re.MULTILINE)
    if names != [version]:
        sys.exit("Expected a single versionName matching the release tag")

    lines = changelog.splitlines()
    heading = f"## [{version}]"
    matches = [i for i, line in enumerate(lines) if line.rstrip() == heading]
    if len(matches) != 1:
        sys.exit(f"Expected exactly one changelog heading {heading}")
    start = matches[0] + 1
    end = next((i for i in range(start, len(lines)) if lines[i].startswith("## ")), len(lines))
    body = "\n".join(lines[start:end]).strip()
    if not body:
        sys.exit(f"Empty release notes for {version}")
    return body


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("Usage: release-metadata.py TAG")
    print(release_notes(sys.argv[1], Path("app/build.gradle.kts").read_text(encoding="utf-8"),
                        Path("CHANGELOG.md").read_text(encoding="utf-8")))
