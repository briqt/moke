"""Build the two static archives offline from pinned release files."""
import base64
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile

LOCK = json.loads(Path(__file__).with_name("inputs.lock.json").read_text())
ROOT = Path(os.environ["MOKE_VT_ROOT"]).resolve()
OUTPUT = Path(sys.argv[1]).resolve()
MINI, ZIG, VT = (LOCK[k] for k in ("minisign", "zig", "vt"))
# Allow local build workers to communicate over Unix sockets only.
OFFLINE = ["sandbox-exec", "-p", "(version 1)(allow default)(deny network*)"
           "(allow network* (local unix-socket)(remote unix-socket))"]


def require(ok, what):
    if not ok:
        raise SystemExit(f"Verification failed: {what}")


def verify(path, expected):
    require(hashlib.sha256(path.read_bytes()).hexdigest() == expected, path)
    return path


def authenticate():
    tool = ROOT / MINI["version"]
    verifier = verify(tool / "minisign", MINI["binary_sha256"])
    for entry in (MINI, ZIG, VT):
        folder = ROOT / entry["version"]
        files = entry["files"] if entry is VT else {Path(entry["url"]).name: entry["sha256"]}
        for name, digest in files.items():
            path = verify(folder / name, digest)
            subprocess.run([verifier, "-Vm", path, "-P", entry["key"]], check=True)

    release = ROOT / VT["version"]
    for url, digest in LOCK["notices"].items():
        verify(release / Path(url).name, digest)
    sums = dict(line.split()[::-1] for line in (release / "SHA256SUMS").read_text().splitlines())
    for name, digest in VT["files"].items():
        if name != "SHA256SUMS":
            require(sums.get(name) == digest, name)
    with tarfile.open(release / f"libghostty-vt-{VT['version']}.tar.gz") as archive:
        require(archive.pax_headers.get("comment") == VT["commit"], "source commit")


def prepare(work):
    # Always extract verified archives. Never reuse writable source or compiler trees.
    for entry in (ZIG, VT):
        names = VT["files"] if entry is VT else [Path(ZIG["url"]).name]
        for name in names:
            if name != "SHA256SUMS":
                subprocess.run(["tar", "-xf", ROOT / entry["version"] / name, "-C", work], check=True)
    zig = verify(work / Path(ZIG["url"]).name.removesuffix(".tar.xz") / "zig", ZIG["binary_sha256"])
    src = work / f"libghostty-vt-{VT['version']}"
    deps = src.with_name(src.name + "-deps")
    packages = json.loads((src / "deps/libghostty-vt-third-party.json").read_text())["third_party"]
    require(packages == [{k: v for k, v in p.items() if k != "archive_sha256"}
                         for p in LOCK["packages"]], "dependency and license manifest")
    archives = json.loads((src / "deps/packages.json").read_text())
    for package in LOCK["packages"]:
        if "archive_sha256" in package:
            entry = archives[package["hash"]]
            digest = base64.b64encode(bytes.fromhex(package["archive_sha256"])).decode("ascii")
            require(entry["url"] == package["url"] and entry["hash"] == "sha256-" + digest,
                    package["name"] + " archive metadata")
    dirs = {p["name"]: deps / p["hash"] for p in packages if "hash" in p}
    require(set(dirs.values()) == set(deps.iterdir()), "offline package set")
    for path in dirs.values():
        actual = subprocess.check_output([*OFFLINE, zig, "fetch", path], cwd=work, text=True)
        require(actual.strip() == path.name, path.name)
        print(path.name, flush=True)
    # Keep the optional prerelease codec out of the system package directory.
    dirs["wuffs"].rename(work / "unused")
    return zig, src, deps, dirs


def notices(zig, src, dirs):
    simd = src / "pkg/simdutf/vendor"
    paths = [src / "LICENSE", zig.parent / "LICENSE", zig.parent / "lib/libc/musl/COPYRIGHT",
             dirs["aro"] / "LICENSE", dirs["aro"] / "LICENSE-UNICODE",
             dirs["highway"] / "LICENSE-BSD3", dirs["translate_c"] / "LICENSE",
             dirs["uucode"] / "LICENSE.md", simd / "LICENSE-MIT", simd / "LICENSE-APACHE"]
    paths.extend(ROOT / VT["version"] / Path(url).name for url in LOCK["notices"])
    header = (simd / "simdutf.h").read_text()
    start = header.index("/* From\nhttps://github.com/endorno/")
    extra = header[start:header.index("*/", start) + 2]
    text = "\n\n".join([p.read_text() for p in paths] + [extra])
    (OUTPUT / "NOTICES.txt").write_text(text)


def build():
    require((platform.system(), platform.machine()) == ("Darwin", "arm64"), "host")
    ndk = Path(os.environ["ANDROID_NDK_HOME"])
    require("Pkg.Revision = 30.0.16248370" in (ndk / "source.properties").read_text().splitlines(), "NDK")
    authenticate()
    patches = []
    for patch in LOCK["patches"]:
        changes = Path(__file__).with_name(patch["file"]).read_bytes()
        require(hashlib.sha256(changes).hexdigest() == patch["sha256"], patch["file"])
        patches.append(changes)
    OUTPUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir="/tmp", prefix="vt-") as tmp:
        work = Path(tmp).resolve()
        os.environ["ZIG_GLOBAL_CACHE_DIR"] = str(work / "fetch")
        os.environ["ZIG_LOCAL_CACHE_DIR"] = str(work / "cache")
        zig, src, deps, dirs = prepare(work)
        subprocess.run(["git", "apply", "--whitespace=error", "-"], cwd=src,
                       input=b"".join(patches), check=True)
        for patch in LOCK["patches"]:
            for name, digest in patch["outputs"].items():
                verify(src / name, digest)
        os.environ["ZIG_GLOBAL_CACHE_DIR"] = str(work / "global")
        notices(zig, src, dirs)
        shutil.copytree(src / "include/ghostty", OUTPUT / "include/ghostty")
        for name, target in (("host", "aarch64-macos"), ("android", "aarch64-linux-android.30")):
            prefix = work / name
            subprocess.run([*OFFLINE, zig, "build", "--system", deps, "--prefix", prefix,
                            "-Demit-lib-vt", "-Dvt-features=-kitty-graphics", "-Dsimd=true",
                            "-Dtarget=" + target, "-Dcpu=baseline", "-Doptimize=ReleaseFast",
                            "-Dstrip=true", "-j1", "--summary", "all", "--verbose"], cwd=src, check=True)
            dest = OUTPUT / name
            dest.mkdir(exist_ok=True)
            shutil.copyfile(prefix / "lib/libghostty-vt.a", dest / "libghostty-vt.a")


if __name__ == "__main__":
    build()
