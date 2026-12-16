# SPDX-License-Identifier: GPL-3.0-or-later
"""Read the pre-interface Java/Kotlin encoders into portable fixtures. Compare by default."""
from pathlib import Path
import os
import re
import subprocess
import sys
import tarfile
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
# Freeze point before input encoding moved from TerminalView/TerminalSession to LegacyEngine.
BASELINE = "ee4f3f8126c935a26101856df5beff930306cf42"
EMU = Path("terminal-emulator/src/main/java/com/termux/terminal")
VIEW = Path("terminal-view/src/main/java/com/termux/view/TerminalView.java")
APP = Path("app/src/main/java/com/briqt/moke/terminal")
SDK = Path(os.environ["ANDROID_HOME"]) / "platforms/android-37.2/android.jar"


def replace(text, key, value):
    if text.count(key) != 1:
        raise ValueError("Source changed at " + key)
    return text.replace(key, value)


def extract(src, start, end):
    i = src.index(start)
    return src[i:src.index(end, i)]


def baseline_sources(tmp):
    src = tmp / "baseline"
    archive = tmp / "baseline.tar"
    subprocess.run(["git", "archive", "--format=tar", "-o", archive, BASELINE,
                    EMU, VIEW, APP / "KeySeq.kt", APP / "Modifiers.kt", "gradle/libs.versions.toml"],
                   cwd=ROOT, check=True)
    with tarfile.open(archive) as files:
        files.extractall(src, filter="data")
    return src


def compile_java(tmp, baseline):
    emu = baseline / EMU
    for name in ("NonNull", "Nullable"):
        (tmp / (name + ".java")).write_text(f"package androidx.annotation; public @interface {name} {{}}")
    methods = "".join(f"public static int {k}(String t, String m) {{return 0;}}" for k in "ewidv")
    (tmp / "Log.java").write_text("package android.util; public class Log {" + methods + "}")
    # Extract the post-IME mapping and UTF-8 writer verbatim. No Activity, Handler or device.
    view = (baseline / VIEW).read_text()
    transform = extract(view[view.index("public void inputCodePoint("):],
                        "        if (controlDown) {", "            mokePrepareForUserInput();")
    writer = extract((emu / "TerminalSession.java").read_text(),
                     "    public void writeCodePoint(", "    public TerminalEmulator getEmulator(")
    keys = re.findall(r"case (KEYCODE_\w+):", (emu / "KeyHandler.java").read_text())
    assert len(keys) == len(set(keys)) and len(keys) > 40
    local = extract(view, "public boolean handleKeyCodeAction(", "       return false;")
    pages = re.findall(r"case KeyEvent.KEYCODE_(\w+):", local)
    if pages != ["PAGE_UP", "PAGE_DOWN"] or "if (shiftDown)" not in local:
        raise ValueError("Recheck local key routing")
    key_names = ",".join('"' + k.removeprefix("KEYCODE_") + '"' for k in keys)
    (tmp / "TerminalSession.java").write_text("""
package com.termux.terminal;
import static android.view.KeyEvent.*;
class TerminalSession {
    static final int[] KEYS = {""" + ",".join(keys) + """};
    static final String[] NAMES = {""" + key_names + """};
    static final int KEY_EVENT_SOURCE_SOFT_KEYBOARD = 0;
    final byte[] mUtf8InputBuffer = new byte[5];
    byte[] result;
    void write(byte[] b, int off, int n) { result = java.util.Arrays.copyOfRange(b, off, off+n); }
    byte[] character(int eventSource, int codePoint, boolean controlDown, boolean altDown) {
""" + transform + """
            writeCodePoint(altDown, codePoint);
        }
        return result;
    }
""" + writer + "}")
    # Read-only taps in a throwaway copy. Observe execution, including transient changes
    # between parameters of one CSI. Keep the real bit updates, callbacks and reset order.
    src = (emu / "TerminalEmulator.java").read_text()
    marker = "                        if (b == 's') {"
    src = replace(src, marker, """                        Freeze.note((b == 's' ? "save:" : "restore:") + externalBit);
""" + marker)
    src = replace(src, "public final class TerminalEmulator {",
                  "public final class TerminalEmulator { boolean observed(int id) { return isDecsetInternalBitSet(mapDecSetBitToInternalBit(id)); }")
    for key, extra in [
        ("if (((previousFlags ^ mCurrentDecSetFlags) & INPUT_MODE_FLAGS) != 0) mInputModeGeneration++;",
         "Freeze.mode(this, previousFlags, mCurrentDecSetFlags, internalBit);"),
        ("mScreen = newScreen;", 'Freeze.note("screen:" + (setting ? 1 : 0));'),

        ("if (b == 'p') { // Soft terminal reset (DECSTR, http://vt100.net/docs/vt510-rm/DECSTR).",
         'Freeze.note("soft");'),
        ("case 'c': // RIS - Reset to Initial State (http://vt100.net/docs/vt510-rm/RIS).",
         'Freeze.note("hard");'),
        ("// Save cursor (ANSI.SYS), available only when DECLRMM is disabled.", 'Freeze.note("saveCursor");'),
        ("case 'u': // Restore cursor (ANSI.SYS).", 'Freeze.note("restoreCursor");'),
        ("case 1048: // Set: Save cursor as in DECSC. Reset: Restore cursor as in DECRC.",
         'Freeze.note(setting ? "saveCursor" : "restoreCursor");'),
        ("case '7': // DECSC save cursor - http://www.vt100.net/docs/vt510-rm/DECSC", 'Freeze.note("saveCursor");'),
        ("case '8': // DECRC restore cursor - http://www.vt100.net/docs/vt510-rm/DECRC", 'Freeze.note("restoreCursor");'),
    ]:
        src = replace(src, key, key + "\n            " + extra)
    (tmp / "TerminalEmulator.java").write_text(src)
    files = "KeyHandler Logger TerminalBuffer TerminalBufferSearch TerminalColorScheme TerminalColors TerminalOutput TerminalRow TerminalSessionClient TerminalTextSnapshot TextStyle WcWidth".split()
    subprocess.run(["javac", "-encoding", "UTF-8", "-cp", SDK, "-d", tmp, *tmp.glob("*.java"),
                    *(emu / (f + ".java") for f in files), HERE / "Freeze.java"], check=True)


def run(tmp):
    baseline = baseline_sources(tmp)
    compile_java(tmp, baseline)
    subprocess.run(["java", "-cp", tmp, "com.termux.terminal.Freeze", tmp], check=True)
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"

    def jar(group, name, version):
        paths = list((cache / group / name / version).glob(f"*/{name}-{version}.jar"))
        if len(paths) != 1:
            raise ValueError(f"Expected one cached {name} {version}, found {paths}")
        return paths[0]

    version = re.search(r'^kotlin = "([^"]+)"', (baseline / "gradle/libs.versions.toml").read_text(), re.M)[1]
    std = jar("org.jetbrains.kotlin", "kotlin-stdlib", version)
    cp = [std, jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", version),
          jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
          jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.9.0"),
          jar("org.jetbrains", "annotations", "13.0")]
    subprocess.run(["java", "-cp", os.pathsep.join(map(str, cp)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-cp", std, "-d", tmp, baseline / APP / "Modifiers.kt",
                    baseline / APP / "KeySeq.kt", HERE / "Extra.kt"], check=True)
    with (tmp / "extra.tsv").open("wb") as out:
        subprocess.run(["java", "-cp", f"{tmp}{os.pathsep}{std}", "ExtraKt"], stdout=out, check=True)
    for name in ("events.tsv", "extra.tsv", "inputs.tsv", "links.tsv"):
        path = tmp / name
        dest = HERE / name
        if sys.argv[1:] == ["--write"]:
            dest.write_bytes(path.read_bytes())
        if path.read_bytes() != dest.read_bytes():
            raise SystemExit(f"Changed fixture: {dest.name}")
        print(path.name, len(path.read_text().splitlines()) - 1)
    if not sys.argv[1:]:
        symbols = subprocess.check_output([sys.executable, HERE / "symbols.py"])
        if symbols != (ROOT / "core/crates/moke-vt/src/engine/symbols.rs").read_bytes():
            raise SystemExit("Changed symbol table")
        print("symbols.rs matches")


if __name__ == "__main__":
    if sys.argv[1:] == ["--cell-glyph"]:
        # The replay's independent box-drawing table moved during the same refactor.
        glyph = VIEW.with_name("CellGlyph.java")
        subprocess.run(["git", "show", f"{BASELINE}:{glyph.as_posix()}"], cwd=ROOT, check=True)
        sys.exit(0)
    if sys.argv[1:] not in ([], ["--write"]):
        raise SystemExit("Usage: freeze.py [--write | --cell-glyph]")
    with tempfile.TemporaryDirectory() as work:
        run(Path(work))
