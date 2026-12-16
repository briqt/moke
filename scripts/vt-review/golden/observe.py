# SPDX-License-Identifier: GPL-3.0-or-later
"""Observe an instrumented host archive in an isolated copy of the terminal crate."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]


def insert(src, marker, new):
    text = src.read_text()
    if text.count(marker) != 1:
        raise ValueError(marker)
    src.write_text(text.replace(marker, new))


with tempfile.TemporaryDirectory() as tmp:
    crate = Path(tmp) / "moke-vt"
    shutil.copytree(ROOT / "core/crates/moke-vt", crate, ignore=shutil.ignore_patterns("target", "native"))
    shutil.copyfile(ROOT / "core/rust-toolchain.toml", crate / "rust-toolchain.toml")
    src = crate / "src"
    insert(src / "bridge.c", "Vt *vt_new(", """
extern void moke_vt_set_observer(GhosttyTerminal, void *, void (*)(void *, uint8_t, uint16_t, uint32_t));
static void observed(void *data, uint8_t op, uint16_t id, uint32_t value) {
    Vt *v = data;
    uint8_t bytes[] = {op, id, id >> 8, value, value >> 8, value >> 16, value >> 24};
    if (v->sink) v->emit(v->sink, 5, bytes, sizeof(bytes));
}

Vt *vt_new(""")
    insert(src / "bridge.c", "    return v;\n}", """    moke_vt_set_observer(v->term, v, observed);
    return v;
}""")
    insert(src / "lib.rs", "pub enum Effect {", "pub enum Effect {\n    Observed(u8, u16, u32),")
    insert(src / "native.rs", "        3 => Effect::Reset,", """        3 => Effect::Reset,
        5 if bytes.len() == 7 => Effect::Observed(bytes[0], u16::from_le_bytes([bytes[1],bytes[2]]),
            u32::from_le_bytes([bytes[3],bytes[4],bytes[5],bytes[6]])),""")
    # Synthetic cases never evict history. Record coordinates *at* OSC completion;
    # terminal depth equals cumulative shift only in this bounded fixture.
    insert(src / "lib.rs", "let (_, screen) = native.screen()?;", """let (depth, screen) = native.screen()?;
                        let point = native.view()?;
                        if let Effect::Directory(uri) = &mut effects[start] {
                            *uri = format!("{}:{}:{}:{}:{}", screen as u8, point.y, point.x, depth, uri);
                        }""")
    shutil.copyfile(HERE / "events.tsv", src / "events.tsv")
    shutil.copyfile(HERE / "observe.rs", src / "observe.rs")
    with (src / "lib.rs").open("a") as f:
        f.write("\n#[cfg(test)] mod observe;\n")
    subprocess.run(["cargo", "test", "--lib", "--offline", "--locked", "observe::", "--", "--nocapture"],
                   cwd=crate, check=True, env={**os.environ, "CARGO_TARGET_DIR": str(crate / "target")})
