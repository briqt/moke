#!/usr/bin/env bash
# 校验所有随包 Android 原生 ELF 二进制（*.so）均满足 16 KB (0x4000) PT_LOAD 段对齐与页内同余，
# 防止混入旧版 4 KB (0x1000) 原生库在 16 KB 内存页设备 / targetSdk 36+ 系统上引发启动或加载崩溃。
#
# 用法：
#   bash scripts/verify-elf-alignment.sh check       # 校验工作区 staged 原生产物（preBuild 门禁）
#   bash scripts/verify-elf-alignment.sh apk <path>  # 校验最终 APK 内全部 lib/**/*.so
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-check}"

python3 - "$REPO_ROOT" "$MODE" "${2:-}" <<'PY'
import os, pathlib, struct, sys, zipfile

repo_root = pathlib.Path(sys.argv[1])
mode = sys.argv[2]
arg = sys.argv[3]

PAGE_SIZE = 16384  # 16 KB (0x4000)
PT_LOAD = 1

def verify_elf_bytes(label: str, data: bytes) -> int:
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise ValueError(f"{label}: invalid ELF magic")
    ei_class = data[4]
    ei_data = data[5]
    endian = "<" if ei_data == 1 else (">" if ei_data == 2 else None)
    if endian is None:
        raise ValueError(f"{label}: unsupported ELF endianness {ei_data}")

    loads = []
    if ei_class == 2:  # ELF64
        e_phoff, = struct.unpack_from(f"{endian}Q", data, 32)
        e_phentsize, e_phnum = struct.unpack_from(f"{endian}HH", data, 54)
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            if off + 56 > len(data):
                raise ValueError(f"{label}: truncated ELF64 program header #{i}")
            p_type, p_flags, p_offset, p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = struct.unpack_from(
                f"{endian}IIQQQQQQ", data, off
            )
            if p_type == PT_LOAD:
                loads.append((i, p_offset, p_vaddr, p_align))
    elif ei_class == 1:  # ELF32
        e_phoff, = struct.unpack_from(f"{endian}I", data, 28)
        e_phentsize, e_phnum = struct.unpack_from(f"{endian}HH", data, 42)
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            if off + 32 > len(data):
                raise ValueError(f"{label}: truncated ELF32 program header #{i}")
            p_type, p_offset, p_vaddr, _p_paddr, _p_filesz, _p_memsz, _p_flags, p_align = struct.unpack_from(
                f"{endian}IIIIIIII", data, off
            )
            if p_type == PT_LOAD:
                loads.append((i, p_offset, p_vaddr, p_align))
    else:
        raise ValueError(f"{label}: unsupported ELF class {ei_class}")

    if not loads:
        raise ValueError(f"{label}: no PT_LOAD segments found")

    for idx, p_offset, p_vaddr, p_align in loads:
        if p_align < PAGE_SIZE or (p_align % PAGE_SIZE) != 0:
            raise ValueError(
                f"{label}: PT_LOAD[{idx}] p_align=0x{p_align:x} (< 0x{PAGE_SIZE:x} / 16 KB)"
            )
        if (p_vaddr - p_offset) % PAGE_SIZE != 0:
            raise ValueError(
                f"{label}: PT_LOAD[{idx}] (p_vaddr=0x{p_vaddr:x} - p_offset=0x{p_offset:x}) not congruent modulo 16 KB"
            )
    return len(loads)

checked = []
errors = []

if mode == "check":
    rust_jni = repo_root / "app/libs/rust-core/jniLibs"
    if not rust_jni.is_dir():
        errors.append("missing app/libs/rust-core/jniLibs (run bash scripts/build-rust-core.sh)")
    else:
        for so in sorted(rust_jni.rglob("*.so")):
            try:
                verify_elf_bytes(str(so.relative_to(repo_root)), so.read_bytes())
                checked.append(str(so.relative_to(repo_root)))
            except ValueError as e:
                errors.append(str(e))

    aar = repo_root / "app/libs/netbridge.aar"
    if not aar.is_file():
        errors.append("missing app/libs/netbridge.aar (run bash scripts/build-netbridge.sh)")
    else:
        with zipfile.ZipFile(aar) as z:
            so_entries = [n for n in sorted(z.namelist()) if n.endswith(".so")]
            if not so_entries:
                errors.append("app/libs/netbridge.aar contains no .so entries")
            for n in so_entries:
                label = f"app/libs/netbridge.aar!/{n}"
                try:
                    verify_elf_bytes(label, z.read(n))
                    checked.append(label)
                except ValueError as e:
                    errors.append(str(e))

    app_jni = repo_root / "app/src/main/jniLibs"
    if app_jni.is_dir():
        for so in sorted(app_jni.rglob("*.so")):
            if so.name == "libtermux.so":
                errors.append(f"{so.relative_to(repo_root)}: obsolete libtermux.so must not be present")
                continue
            if so.name == "libmosh-client.so":
                continue  # 旧构建遗留，打包时排除；apk 模式会确认它不在包内
            try:
                verify_elf_bytes(str(so.relative_to(repo_root)), so.read_bytes())
                checked.append(str(so.relative_to(repo_root)))
            except ValueError as e:
                errors.append(str(e))

elif mode == "apk":
    if not arg or not os.path.isfile(arg):
        print(f"elf-alignment: APK file not found: {arg}", file=sys.stderr)
        sys.exit(1)
    with zipfile.ZipFile(arg) as z:
        so_entries = [n for n in sorted(z.namelist()) if n.startswith("lib/") and n.endswith(".so")]
        if not so_entries:
            errors.append(f"{arg}: APK contains no lib/**/*.so entries")
        for n in so_entries:
            if n.endswith(("/libtermux.so", "/libmosh-client.so")):
                errors.append(f"{arg}!/{n}: obsolete library must not be packaged")
                continue
            label = f"{os.path.basename(arg)}!/{n}"
            try:
                verify_elf_bytes(label, z.read(n))
                checked.append(label)
            except ValueError as e:
                errors.append(str(e))
else:
    print("Usage: verify-elf-alignment.sh [check | apk <path.apk>]", file=sys.stderr)
    sys.exit(1)

if errors:
    for err in errors:
        print(f"elf-alignment ERROR: {err}", file=sys.stderr)
    sys.exit(1)

print(f"elf-alignment: verified {len(checked)} ELF binary(ies) are 16 KB page-aligned.")
PY
