"""Check published advisories against the reviewed native input set."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET

# Pass the API credential on stdin only for the advisory endpoint.
TOKEN = os.environ.pop("GITHUB_TOKEN", "")
HERE = Path(__file__).resolve().parent
lock = (HERE / "vt/inputs.lock.json").read_bytes()
review = json.loads((HERE / "vt-advisories.json").read_text())
if hashlib.sha256(lock).hexdigest() != review["lock_sha256"]:
    sys.exit("Review native input changes and refresh vt-advisories.json")

inputs = json.loads(lock)
# Check the source version compiled on every target, including local overrides.
packages = {p["name"]: p.get("override", p) for p in inputs["packages"]}
if tuple(map(int, packages["simdutf"]["version"].split("."))) < (9, 2, 1):
    sys.exit("simdutf must include the fixes for GHSA-pw55-7mm7-cvhh and GHSA-2hcf-vh97-g9vq")
packages.update({name: inputs[name] for name in ("vt", "minisign", "zig")})
if packages.keys() != review["repositories"].keys():
    sys.exit("Native advisory coverage differs from inputs.lock.json")


def get(url):
    args = ["curl", "-q", "--proto", "=https", "-fsS", "--retry", "3", "--max-time", "60"]
    if TOKEN and url.startswith("https://api.github.com/"):
        return subprocess.check_output([*args, "--header", "@-", url],
                                       input=f"Authorization: Bearer {TOKEN}\n".encode())
    return subprocess.check_output([*args, "-L", url])


pending = []
for name, repo in review["repositories"].items():
    package = packages[name]
    print(name, package["version"], package["commit"] or "vendored", repo, flush=True)
    page = 1
    while True:
        records = json.loads(get(f"https://api.github.com/repos/{repo}/security-advisories"
                                 f"?per_page=100&page={page}"))
        if not isinstance(records, list):
            sys.exit(f"Unexpected advisory response for {repo}")
        for record in records:
            key = record["ghsa_id"]
            if review["updated"].get(key) != record["updated_at"]:
                pending.append(record["html_url"])
            elif key in review["notes"]:
                print(key, review["notes"][key])
        if len(records) < 100:
            break
        page += 1

# Zig migrated from GitHub. Check its current news and package announcements too.
news = ET.fromstring(get("https://ziglang.org/news/index.xml")).findall("./channel/item")
if not news:
    sys.exit("Empty Zig news feed")
for item in news:
    if item.findtext("link") == review["zig_news"]:
        break
    pending.append(item.findtext("link"))

for repo in ("arocc", "translate-c"):
    tags = json.loads(get(f"https://codeberg.org/api/v1/repos/ziglang/{repo}/tags?limit=50"))
    if not isinstance(tags, list):
        sys.exit(f"Unexpected tag response for {repo}")
    for tag in tags:
        message = (tag["message"] or "").lower()
        if any(word in message for word in ("security", "vulnerability", "cve-", "ghsa-")):
            pending.append(f"https://codeberg.org/ziglang/{repo}/src/tag/{tag['name']}")

if pending:
    sys.exit("Native advisory review required\n" + "\n".join(pending))
print("No unreviewed upstream advisories in the monitored feeds.")
