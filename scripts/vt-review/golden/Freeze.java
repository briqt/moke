// SPDX-License-Identifier: GPL-3.0-or-later
package com.termux.terminal;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class Freeze extends TerminalOutput {
    private static final HexFormat HEX = HexFormat.of();
    private static final String CSI = "\033[?", OSC = "\033]", ST = "\033\\";
    private static final List<String> events = new ArrayList<>();
    private static TerminalEmulator term;
    private static int[] colors;
    private static boolean resetting;

    static String hex(byte[] b) { return b == null ? "-" : b.length == 0 ? "_" : HEX.formatHex(b); }
    static String hex(String s) { return hex(s == null ? null : s.getBytes(UTF_8)); }
    static void note(String event) {
        if (term == null) return;
        if (event.equals("soft") || event.equals("hard")) resetting = true;
        events.add(event);
    }

    static void mode(TerminalEmulator source, int before, int after, int bit) {
        if (source != term || resetting || before == after) return;
        int[] ids = {1, 5, 6, 7, 25, 66, 1000, 1002, 1004, 1006, 2004, 69, 1007};
        for (int id : ids) {
            if (TerminalEmulator.mapDecSetBitToInternalBit(id) == bit) {
                note("mode:" + id + ":" + ((after & bit) == 0 ? 0 : 1));
                return;
            }
        }
        throw new AssertionError(bit);
    }

    @Override public void write(byte[] data, int off, int len) {
        note("reply:" + HEX.formatHex(data, off, off + len));
    }
    @Override public void titleChanged(String old, String value) { note("title:" + hex(value)); }
    @Override public void onCopyTextToClipboard(String value) { throw new AssertionError(); }
    @Override public void onPasteTextFromClipboard() { throw new AssertionError(); }
    @Override public void onBell() { note("bell"); }
    @Override public void onDirectoryChanged(String uri) {
        note("dir:" + (term.isAlternateBufferActive() ? 1 : 0) + ":" + term.getCursorRow()
            + ":" + term.getCursorCol() + ":" + term.getScreen().getHistoryShift() + ":" + hex(uri));
    }
    @Override public void onColorsChanged() {
        if (term == null) return;
        StringBuilder changes = new StringBuilder("color");
        int[] now = term.mColors.mCurrentColors;
        for (int i = 0; i < now.length; i++) if (colors[i] != now[i])
            changes.append(':').append(i).append('=').append(Integer.toHexString(now[i]));
        resetting = false;
        note(changes.toString());
        colors = now.clone();
    }

    static void init(int cols, int rows) {
        term = null;
        events.clear();
        term = new TerminalEmulator(new Freeze(), cols, rows, 8, 16, 2000, null);
        colors = term.mColors.mCurrentColors.clone();
    }

    static String replay(String data, boolean primary, int seed) {
        init(16, 4);
        term.setMokeIgnoreAltScreen(primary);
        long start = term.getInputModeGeneration();
        int random = seed;
        byte[] bytes = data.getBytes(UTF_8);
        for (int i = 0; i < bytes.length;) {
            random = random * 1664525 + 1013904223;
            int step = seed == 0 ? bytes.length : seed == 1 ? 1 : (random >>> 24) % 9 + 1;
            int end = Math.min(i + step, bytes.length);
            term.append(Arrays.copyOfRange(bytes, i, end), end - i);
            i = end;
        }
        var state = new java.util.StringJoiner(",");
        for (int id : new int[]{1,66,1004,1007,2004,5,25,1049,6,7,69}) {
            boolean enabled = id == 1049 ? term.isAlternateBufferActive() : term.observed(id);
            state.add(enabled ? "1" : "0");
        }
        state.add(term.observed(1002) ? "1002" : term.observed(1000) ? "1000" : "0");
        state.add(term.observed(1006) ? "1006" : "0");
        return (term.getInputModeGeneration() - start) + "\t" + String.join(",", events) + "\t" + state;
    }

    static void stream(PrintWriter out, String name, String data) {
        boolean primary = name.equals("mosh");
        String expected = replay(data, primary, 0);
        for (int seed = 1; seed <= 33; seed++)
            if (!expected.equals(replay(data, primary, seed))) throw new AssertionError(name + "/" + seed);
        out.println(name + "\t" + (primary ? 1 : 0) + "\t" + hex(data) + "\t" + expected);
    }

    static void streams(PrintWriter out) {
        out.println("#name\tprimaryOnly\tutf8Hex\tinputGenerationDelta\tevents\tfinalState");
        stream(out, "roundtrip", CSI+"1h"+CSI+"1h\007"+CSI+"1l"+CSI+"1l");
        stream(out, "multiple", CSI+"1;66;1004;1006;1007;2004h"+CSI+"2004;1007;1006;1004;66;1l");
        stream(out, "mouse", CSI+"1000;1002h"+CSI+"1003h"+CSI+"1003l"+CSI+"1000h"+CSI+"1000l");
        stream(out, "saved", CSI+"1;66h"+CSI+"1;66s"+CSI+"1;66l"+CSI+"1;66r");
        stream(out, "keypad", "\033=\033>\0337ab\0338\033[6n");
        stream(out, "ansiCursor", "x\033[sabc\033[u\033[6n");
        stream(out, "decCursor", "x"+CSI+"1048habc"+CSI+"1048l\033[6n");
        stream(out, "altDirectory", CSI+"1049hxy"+OSC+"7;file:///a"+ST+CSI+"1049l"+OSC+"7;file:///b"+ST);
        stream(out, "screens", CSI+"47h"+CSI+"47l"+CSI+"1047h"+CSI+"1047l"+CSI+"1049h"+CSI+"1049l");
        stream(out, "mosh", CSI+"1049;1h"+CSI+"47;1003h"+CSI+"1047l"+CSI+"1049;1;1003l");
        stream(out, "display", CSI+"5;25l"+CSI+"5;25h"+CSI+"5l");
        stream(out, "soft", CSI+"1;66h\033[!p\033[6n");
        stream(out, "hard", CSI+"1;66hxy\033c\033[6n");
        stream(out, "palette", OSC+"4;1;#112233;1;#445566;2;#abcdef\007"+OSC+"104;1;2"+ST);
        stream(out, "dynamic", OSC+"10;#112233\007"+OSC+"11;#445566"+ST+OSC+"12;#abcdef\007"
            +OSC+"110\007"+OSC+"111\007"+OSC+"112\007");
        stream(out, "directory", "a\r\nb\r\nc\r\nxy"+OSC+"7;file:///demo\007\r\nz"+OSC+"7;file:///文"+ST);
        stream(out, "crossDisable", CSI+"1002h"+CSI+"1000l");
        stream(out, "altRis", CSI+"1049h\033c");
        stream(out, "softBits", CSI+"1;66;1004;1007;2004;5;6;69;1002;1006h"+CSI+"7;25l\033[!p");
        stream(out, "hardBits", CSI+"1;66;1004;1007;2004;5;6;69;1002;1006h"+CSI+"7;25l\033c");
        stream(out, "displayOnly", CSI+"12l"+CSI+"12h"+CSI+"2026h"+CSI+"2026l");
        stream(out, "utfMouse", CSI+"1002;1005h");
        stream(out, "urxvtMouse", CSI+"1003;1015h");
        stream(out, "sgrMouse", CSI+"1000;1006;1004;1007h");
        stream(out, "unrecognizedSave", CSI+"9999s"+CSI+"9999r");
        stream(out, "repeatColor", OSC+"4;1;#112233;1;#112233\007"+OSC+"104\007");
        stream(out, "resetColors", OSC+"4;1;#112233;2;#abcdef\007"+OSC+"104\007"+OSC+"104\007");
        stream(out, "mixed", CSI+"1h"+OSC+"2;demo\007"+OSC+"7;file:///a"+ST+"\007"+CSI+"1l\033[6n");
    }

    // Only the label is observable on the old grid. The last two fields are
    // policy expectations and deliberately do not come from the old engine.
    static void link(PrintWriter out, String name, String input, String state, String target) {
        init(32, 4);
        byte[] bytes = input.getBytes(UTF_8);
        term.append(bytes, bytes.length);
        out.println(name + "\t" + hex(bytes) + "\t" + hex(term.getSelectedText(0,0,31,0))
            + "\t" + state + "\t" + hex(target));
    }

    static void links(PrintWriter out) {
        out.println("#name\tutf8Hex\tjavaLabelHex\tpolicyState\ttargetHex");
        String url = "https://example.org/a";
        String start = OSC+"8;;"+url+ST, end = OSC+"8;;"+ST;
        link(out, "label", start+"文档"+end, "complete", url);
        link(out, "plain", "plain", "none", null);
        link(out, "closed", start+end+"plain", "none", null);
        link(out, "replaced", start+"old"+end+"\rnew", "none", null);
        link(out, "unsupported", OSC+"8;;file:///tmp/a\007name"+end, "complete", "file:///tmp/a");
        link(out, "invalid", start+OSC+"8;;bad\u0001target"+ST+"label"+end, "unavailable", null);
        link(out, "limit", start+OSC+"8;;https://example.org/"+"a".repeat(8192)+ST+"link"+end,
            "unavailable", null);
    }

    static void inputs(PrintWriter out) {
        out.println("#kind\tparameters...\toutputHex...");
        for (int i = 0; i < TerminalSession.KEYS.length; i++) for (int mode = 0; mode < 4; mode++) {
            int key = TerminalSession.KEYS[i];
            String name = TerminalSession.NAMES[i];
            out.print("key\t" + key + "\t" + name + "\t" + mode);
            for (int mod = 0; mod < 16; mod++) {
                boolean local = (mod & 2) != 0 && (name.equals("PAGE_UP") || name.equals("PAGE_DOWN"));
                String result = name.equals("BACK") ? "platform" : local ? "local" :
                    hex(KeyHandler.getCode(key, mod << 28, (mode & 1) != 0, (mode & 2) != 0));
                out.print("\t" + result);
            }
            out.println();
        }
        for (int cp : java.util.stream.IntStream.concat(java.util.stream.IntStream.range(32,127),
                java.util.stream.IntStream.of(0, 13, 127, 0x2dc, 0x2cb, 0x2c6, 0x754c, 0x1f600)).toArray()) {
            out.print("char\t" + cp);
            for (int m = 0; m < 8; m++)
                out.print("\t" + hex(new TerminalSession().character(m >> 2, cp, (m & 1) != 0, (m & 2) != 0)));
            out.println();
        }
        for (int tracking : new int[]{0,1000,1002,1003}) for (int sgr = 0; sgr < 2; sgr++) {
            init(240, 240);
            byte[] setup = ((tracking == 0 ? "" : CSI+tracking+"h") + (sgr == 1 ? CSI+"1006h" : "")).getBytes(UTF_8);
            term.append(setup, setup.length);
            for (int[] point : new int[][]{{0,-1},{1,1},{3,2},{223,223},{224,1},{1,224},{999,999}}) {
                out.print("mouse\t"+tracking+"\t"+sgr+"\t"+point[0]+"\t"+point[1]);
                for (int button : new int[]{0,32,64,65}) for (boolean down : new boolean[]{true,false})
                    out.print("\t"+hex(term.encodeMouseEvent(button,point[0],point[1],down)));
                out.println();
            }
        }
        for (String text : new String[]{"","a\nb\r\nc\rd","\033[201~\u0080\u009b\u009f","界😀\t\000", "a\r\r\nb"}) {
            init(16,4);
            String plain = term.formatPaste(text);
            byte[] setup = (CSI+"2004h").getBytes(UTF_8);
            term.append(setup, setup.length);
            out.println("paste\t"+hex(text)+"\t"+hex(plain)+"\t"+hex(term.formatPaste(text)));
        }
    }

    public static void main(String[] args) throws IOException {
        Path out = Path.of(args[0]);
        try (var eventsOut = new PrintWriter(out.resolve("events.tsv").toFile(), UTF_8);
             var linkOut = new PrintWriter(out.resolve("links.tsv").toFile(), UTF_8);
             var inputOut = new PrintWriter(out.resolve("inputs.tsv").toFile(), UTF_8)) {
            streams(eventsOut);
            inputs(inputOut);
            links(linkOut);
            if (linkOut.checkError() || eventsOut.checkError() || inputOut.checkError()) throw new IOException("fixture write");
        }
    }
}
