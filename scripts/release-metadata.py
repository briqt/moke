#!/usr/bin/env python3
"""Check a release tag against the app version and print its release page."""
import re
import sys
from pathlib import Path

DOWNLOADS = "https://github.com/briqt/moke-terminal/releases/download"


def highlights(body, version):
    """Return the one-line bullet points that precede the first ### heading."""
    found = []
    for line in body.splitlines():
        if re.match(r" {0,3}###(?:[ \t]|$)", line):
            break
        # The lookahead keeps a "- - -" rule from counting as a bullet.
        if re.match(r"- (?![- \t]*$)\S", line):
            found.append(line.rstrip())
        elif line.strip():
            sys.exit(f"Only one-line '- ' highlights may precede the first ### heading "
                     f"for {version}, found: {line!r}")
    if not 1 <= len(found) <= 3:
        sys.exit(f"Expected one to three highlights for {version}, found {len(found)}")
    return found


def release_page(tag, version, body):
    # GitHub renders Markdown inside <details> only after a blank line.
    return "\n".join([
        *highlights(body, version),
        "",
        "| 平台 / Platform | 下载 / Download |",
        "|---|---|",
        f"| Android 11 及以上 / Android 11+ | [点击下载 / Download APK]({DOWNLOADS}/{tag}/moke-terminal-{tag}.apk) |",
        "",
        "<details><summary>完整更新说明 / Full release notes</summary>",
        "",
        body,
        "",
        "</details>",
    ])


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
    return release_page(tag, version, body)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("Usage: release-metadata.py TAG")
    print(release_notes(sys.argv[1], Path("app/build.gradle.kts").read_text(encoding="utf-8"),
                        Path("CHANGELOG.md").read_text(encoding="utf-8")))
