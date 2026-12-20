"""Build the two static archives offline from pinned release files."""
import argparse
import base64
from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
LOCK = json.loads((HERE / "inputs.lock.json").read_text())
CACHE = Path(os.environ.get("MOKE_VT_ROOT", HERE.parents[1] / "build/vt-inputs")).resolve()
HOST = {("Darwin", "arm64"): "aarch64-macos",
        ("Linux", "x86_64"): "x86_64-linux-gnu"}.get((platform.system(), platform.machine()))
if not HOST:
    sys.exit("Expected macOS arm64 or Linux x86_64")
MINI, ZIG = (LOCK[k] | LOCK[k][HOST] for k in ("minisign", "zig"))
VT = LOCK["vt"]
SIMD = next(p for p in LOCK["packages"] if p["name"] == "simdutf")
OVERRIDE = SIMD["override"]


def isolation():
    if HOST == "aarch64-macos":
        return ["sandbox-exec", "-p", "(version 1)(allow default)(deny network*)"
                "(allow network* (local unix-socket)(remote unix-socket))"]
    # Some container runtimes and Ubuntu AppArmor profiles disable user namespaces.
    command = ["unshare", "--user", "--map-root-user", "--net"]
    if shutil.which("unshare") and subprocess.run([*command, "true"], stderr=subprocess.DEVNULL).returncode == 0:
        print("Native build network: isolated", flush=True)
        return command
    print("No user namespaces. Zig --system enforces local packages only. "
          "For network isolation use a network-disabled container.", file=sys.stderr)
    return []


def require(ok, what):
    if not ok:
        raise SystemExit(f"Verification failed: {what}")


def verify(path, expected):
    require(hashlib.sha256(path.read_bytes()).hexdigest() == expected, path)
    return path


def inputs():
    for tool in (MINI, ZIG):
        yield tool["version"], tool["url"], tool["sha256"], True
    for name, digest in VT["files"].items():
        yield VT["version"], VT["base_url"] + name, digest, True
    for url, digest in LOCK["notices"].items():
        yield VT["version"], url, digest, False
    # GitHub publishes SHA-256 digests for the zip and both individual files.
    yield OVERRIDE["version"], OVERRIDE["url"], OVERRIDE["sha256"], False


def snapshot(work, download):
    # Authenticate and extract the same private copies, even on a shared cache hit.
    for version, url, digest, signed in inputs():
        suffixes = ("", ".minisig") if signed else ("",)
        for suffix in suffixes:
            name = Path(url).name + suffix
            cached = CACHE / version / name
            if download and not cached.exists():
                cached.parent.mkdir(parents=True, exist_ok=True)
                with tempfile.TemporaryDirectory(dir=cached.parent) as tmp:
                    path = Path(tmp) / name
                    subprocess.run(["curl", "-q", "--proto", "=https", "-fsSL", "--retry", "3",
                                    "-o", path, url + suffix], check=True)
                    if not suffix:
                        verify(path, digest)
                    path.replace(cached)
            require(cached.is_file(), f"{cached} (run python3 scripts/vt/native.py fetch)")
            shutil.copyfile(cached, work / name)
            if not suffix:
                verify(work / name, digest)


def authenticate(work):
    archive = work / Path(MINI["url"]).name
    verifier = work / "minisign"
    if archive.suffix == ".zip":
        with zipfile.ZipFile(archive) as z:
            verifier.write_bytes(z.read("minisign"))
    else:
        with tarfile.open(archive) as t:
            verifier.write_bytes(t.extractfile("minisign-linux/x86_64/minisign").read())
    verify(verifier, MINI["binary_sha256"]).chmod(0o700)
    for entry in (MINI, ZIG, VT):
        files = entry["files"] if entry is VT else [Path(entry["url"]).name]
        for name in files:
            subprocess.run([verifier, "-Vm", work / name, "-P", entry["key"]], check=True)

    sums = dict(line.split()[::-1] for line in (work / "SHA256SUMS").read_text().splitlines())
    for name, digest in VT["files"].items():
        if name != "SHA256SUMS":
            require(sums.get(name) == digest, name)
    with tarfile.open(work / f"libghostty-vt-{VT['version']}.tar.gz") as archive:
        require(archive.pax_headers.get("comment") == VT["commit"], "source commit")


def install_simdutf(work, vendor):
    # Keep the upstream build recipe. Both license files match the fixed release.
    for name, digest in OVERRIDE["licenses"].items():
        verify(vendor / name, digest)
    with zipfile.ZipFile(work / Path(OVERRIDE["url"]).name) as archive:
        for name in ("simdutf.cpp", "simdutf.h"):
            (vendor / name).write_bytes(archive.read(name))
            verify(vendor / name, OVERRIDE["files"][name])
    require(f'#define SIMDUTF_VERSION "{OVERRIDE["version"]}"' in
            (vendor / "simdutf.h").read_text().splitlines(), "simdutf version")
    print("simdutf", OVERRIDE["version"], OVERRIDE["commit"], flush=True)


def prepare(work, offline):
    # Always extract verified archives. Never reuse writable source or compiler trees.
    for entry in (ZIG, VT):
        names = VT["files"] if entry is VT else [Path(ZIG["url"]).name]
        for name in names:
            if name != "SHA256SUMS":
                subprocess.run(["tar", "-xf", work / name, "-C", work], check=True)
    zig = verify(work / Path(ZIG["url"]).name.removesuffix(".tar.xz") / "zig", ZIG["binary_sha256"])
    src = work / f"libghostty-vt-{VT['version']}"
    deps = src.with_name(src.name + "-deps")
    packages = json.loads((src / "deps/libghostty-vt-third-party.json").read_text())["third_party"]
    require(packages == [{k: v for k, v in p.items() if k not in ("archive_sha256", "override")}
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
        actual = subprocess.check_output([*offline, zig, "fetch", path], cwd=work, text=True)
        require(actual.strip() == path.name, path.name)
        print(path.name, flush=True)
    # Keep the optional prerelease codec out of the system package directory.
    dirs["wuffs"].rename(work / "unused")
    verify(dirs["uucode"] / "ucd/extracted/DerivedGeneralCategory.txt",
           LOCK["unicode_categories"]["sha256"])
    install_simdutf(work, src / SIMD["path"])
    return zig, src, deps, dirs


def notices(work, src, dirs):
    simd = src / SIMD["path"]
    zig = work / Path(ZIG["url"]).name.removesuffix(".tar.xz")
    header = (simd / "simdutf.h").read_text()
    start = header.index("/* From\nhttps://github.com/endorno/")
    extra = header[start:header.index("*/", start) + 2]
    sections = {
        "libghostty-vt " + VT["version"] + " (modified, see scripts/vt)": [src / "LICENSE"],
        "Zig " + ZIG["version"] + " runtime and musl": [
            zig / "LICENSE", zig / "lib/libc/musl/COPYRIGHT"],
        "Highway": [dirs["highway"] / "LICENSE-BSD3"],
        "translate_c": [dirs["translate_c"] / "LICENSE"],
        "uucode and Björn Höhrmann": [dirs["uucode"] / "LICENSE.md", work / "LICENSE_Bjoern_Hoehrmann"],
        "Unicode-3.0: uucode and the VTF1 symbol table derived from Unicode "
        + LOCK["unicode_categories"]["version"] + " DerivedGeneralCategory.txt (© 2026 Unicode®, Inc.)": [work / "LICENSE_unicode"],
        "base64ct": [verify(HERE / "base64ct-MIT.txt", LOCK["base64ct_mit_sha256"])],
        "aro (build tool)": [dirs["aro"] / "LICENSE", dirs["aro"] / "LICENSE-UNICODE"],
        "simdutf " + OVERRIDE["version"] + " and included code": [simd / "LICENSE-MIT", simd / "LICENSE-APACHE"],
    }
    parts = [part for name, paths in sections.items()
             for part in ["== " + name + " ==", *(p.read_text() for p in paths)]]
    return "\n\n".join(parts + [extra]) + "\n"


def build(work, output, host_only=False, *, android_only=False):
    # Do not let ambient Zig overrides select a different standard library or runner.
    for key in list(os.environ):
        if key.startswith("ZIG_"):
            del os.environ[key]
    offline = isolation()
    patches = [verify(HERE / p["file"], p["sha256"]).read_bytes() for p in LOCK["patches"]]
    os.environ["ZIG_GLOBAL_CACHE_DIR"] = str(work / "fetch")
    os.environ["ZIG_LOCAL_CACHE_DIR"] = str(work / "cache")
    os.environ["GIT_CEILING_DIRECTORIES"] = str(work)
    zig, src, deps, dirs = prepare(work, offline)
    subprocess.run(["git", "apply", "--no-index", "--whitespace=error", "-"], cwd=src,
                   input=b"".join(patches), check=True)
    for patch in LOCK["patches"]:
        for name, digest in patch["outputs"].items():
            verify(src / name, digest)
    os.environ["ZIG_GLOBAL_CACHE_DIR"] = str(work / "global")
    output.mkdir(parents=True)
    (output / "NOTICES.txt").write_text(notices(work, src, dirs))
    verify(output / "NOTICES.txt", LOCK["notices_sha256"])
    shutil.copytree(src / "include/ghostty", output / "include/ghostty")
    targets = [] if android_only else [("host", HOST)]
    if not host_only:
        targets.append(("android", "aarch64-linux-android.30"))
    for name, target in targets:
        prefix = work / name
        subprocess.run([*offline, zig, "build", "--system", deps, "--prefix", prefix,
                        "-Demit-lib-vt", "-Dvt-features=-kitty-graphics", "-Dsimd=true",
                        "-Dtarget=" + target, "-Dcpu=baseline", "-Doptimize=ReleaseFast",
                        "-Dstrip=true", "-j1", "--summary", "all"], cwd=src, check=True)
        dest = output / name
        dest.mkdir()
        shutil.copyfile(prefix / "lib/libghostty-vt.a", dest / "libghostty-vt.a")


@contextmanager
def build_directory(work):
    # Keep the same lock inode across builds, including during stale-tree cleanup.
    work.parent.mkdir(parents=True, exist_ok=True)
    lock = work.with_suffix(".pid")
    fd = os.open(lock, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "r+", encoding="ascii") as owner:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            sys.exit(f"Another build owns {work}")
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, lock)
        if work.exists():
            pid = owner.read().strip() if info.st_size < 32 else ""
            if not pid.isdecimal() or not 0 < int(pid) <= 0x7fffffff:
                sys.exit(f"Cannot identify the owner of {work}. Check it manually.")
            try:
                os.kill(int(pid), 0)
            except ProcessLookupError:
                shutil.rmtree(work)
            except PermissionError:
                sys.exit(f"Cannot check process {pid} for {work}")
            else:
                sys.exit(f"Process {pid} still owns {work}")

        owner.seek(0)
        owner.truncate()
        owner.write(f"{os.getpid()}\n")
        owner.flush()
        work.mkdir(mode=0o700)
        try:
            yield
        finally:
            shutil.rmtree(work)
            owner.truncate(0)


def native_digest(root, key):
    digest = hashlib.sha256(key.encode())
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), path)
        if path.is_file():
            digest.update(b"\0" + str(path.relative_to(root)).encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    verify(root / "NOTICES.txt", LOCK["notices_sha256"])
    return digest.hexdigest()


def build_native(output, host_only, cache_key, *, android_only=False):
    if android_only:
        require(not host_only and cache_key is None, "Android rebuild requires fresh inputs")
    # Only CI opts into the exact-key archive cache. Never reuse a compiler tree.
    cache = HERE.parents[1] / "build/ci-vt"
    native = cache / "native"
    stamp = cache / "sha256"
    if cache_key and cache.exists():
        require(not cache.is_symlink() and not native.is_symlink(), cache)
        require(stamp.read_text() == native_digest(native, cache_key), "native cache")
        shutil.copytree(native, output)
        return

    work = HERE.parents[1] / "build/vt-work"
    with build_directory(work):
        snapshot(work, False)
        authenticate(work)
        build(work, output, host_only, android_only=android_only)
    if cache_key and not host_only:
        shutil.copytree(output, native)
        stamp.write_text(native_digest(native, cache_key))


if __name__ == "__main__":
    if sys.argv[1:] == ["fetch"]:
        with tempfile.TemporaryDirectory() as tmp:
            snapshot(Path(tmp), True)
            authenticate(Path(tmp))
    else:
        parser = argparse.ArgumentParser()
        parser.add_argument("command", choices=["build", "build-host", "build-android"])
        parser.add_argument("output", type=Path)
        parser.add_argument("--ci-cache", metavar="KEY")
        args = parser.parse_args()
        build_native(args.output.resolve(), args.command == "build-host", args.ci_cache,
                     android_only=args.command == "build-android")
