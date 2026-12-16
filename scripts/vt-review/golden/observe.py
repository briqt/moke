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
    insert(src / "bridge.c", "static void reset(", """
extern void moke_vt_set_observer(GhosttyTerminal, void *, void (*)(void *, uint8_t, uint16_t, uint32_t));
extern uint32_t moke_vt_input_snapshot(GhosttyTerminal);
uint32_t vt_probe_input_state(Vt *v) { return moke_vt_input_snapshot(v->term); }
static void observed(void *data, uint8_t op, uint16_t id, uint32_t value) {
    Vt *v = data;
    const uint32_t state = vt_probe_input_state(v);
    uint8_t bytes[] = {op, id, id >> 8, value, value >> 8, value >> 16, value >> 24,
                       state, state >> 8, state >> 16, state >> 24};
    if (!v->sink) return;
    v->emit(v->sink, 5, bytes, sizeof(bytes));
    if (op == 3 || op == 6 || op == 7) {
        GhosttyColorRgb colors[259];
        if (ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE, colors) ||
            ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_FOREGROUND, colors+256) ||
            ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_BACKGROUND, colors+257) ||
            ghostty_terminal_get(v->term, GHOSTTY_TERMINAL_DATA_COLOR_CURSOR, colors+258)) abort();
        v->emit(v->sink, 6, (const uint8_t *)colors, sizeof(colors));
    }
}

static void reset(""")
    insert(src / "bridge.c", "if (v->sink) v->emit(v->sink, 3, NULL, 0);",
           "observed(v, 7, 0, 0); if (v->sink) v->emit(v->sink, 3, NULL, 0);")
    insert(src / "native.rs", "impl Native {", """impl Native {
    pub fn probe_state(&self) -> u32 {
        unsafe extern "C" { fn vt_probe_input_state(v: Handle) -> u32; }
        unsafe { vt_probe_input_state(self.handle.as_ptr()) }
    }""")
    insert(src / "bridge.c", "    return v;\n}", """    moke_vt_set_observer(v->term, v, observed);
    return v;
}""")
    insert(src / "lib.rs", "pub enum Effect {", "pub enum Effect {\n    Observed(u8, u16, u32, u32),\n    Colors(Vec<u8>),")
    insert(src / "native.rs", "        3 => Effect::Reset,", """        3 => Effect::Reset,
        6 => Effect::Colors(bytes.to_vec()),\n        5 if bytes.len() == 11 => Effect::Observed(bytes[0], u16::from_le_bytes([bytes[1],bytes[2]]),
            u32::from_le_bytes([bytes[3],bytes[4],bytes[5],bytes[6]]),\n            u32::from_le_bytes([bytes[7],bytes[8],bytes[9],bytes[10]])),""")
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
    result = subprocess.run(["cargo", "test", "--lib", "--offline", "--locked", "observe::", "--", "--nocapture"],
                   cwd=crate, text=True, stdout=subprocess.PIPE, env={**os.environ, "CARGO_TARGET_DIR": str(crate / "target")})
    print(result.stdout, end="")
    result.check_returncode()
    expected = [line.split("\t", 1)[0] for line in (HERE / "events.tsv").read_text().splitlines()[1:]]
    ran = [line.split(":", 1)[0] for line in result.stdout.splitlines() if line.endswith("32 partitions passed")]
    if not expected or len(set(expected)) != len(expected) or expected != ran:
        raise SystemExit(f"Expected {len(expected)} unique cases, ran {len(ran)}")
