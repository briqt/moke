// SPDX-License-Identifier: GPL-3.0-or-later
package com.termux.terminal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Replay inputs.tsv through the current Java engine, without source extraction. */
public final class LegacyInputs extends TerminalOutput {
    private static final HexFormat HEX = HexFormat.of();

    public void write(byte[] data, int off, int len) { throw new AssertionError(); }
    public void titleChanged(String old, String value) { throw new AssertionError(); }
    public void onCopyTextToClipboard(String value) { throw new AssertionError(); }
    public void onPasteTextFromClipboard() { throw new AssertionError(); }
    public void onBell() { throw new AssertionError(); }
    public void onColorsChanged() {}

    private static String hex(byte[] bytes) {
        return bytes == null ? "-" : bytes.length == 0 ? "_" : HEX.formatHex(bytes);
    }

    private static LegacyEngine engine(String modes) {
        var engine = new LegacyEngine(new LegacyInputs(), 240, 240, 8, 16, 2000, null);
        byte[] data = modes.getBytes(UTF_8);
        engine.append(data, data.length);
        return engine;
    }

    public static void main(String[] args) throws Exception {
        var keys = new LegacyEngine[] {engine(""), engine("\033[?1h"), engine("\033="), engine("\033[?1h\033=")};
        var bracketed = engine("\033[?2004h");
        byte[] buffer = new byte[5];
        int characters = 0;
        for (String line : Files.readAllLines(Path.of(args[0]), UTF_8)) {
            String[] f = line.split("\t", -1);
            switch (f[0]) {
                case "#kind" -> {}
                case "char" -> {
                    int cp = Integer.parseInt(f[1]);
                    for (int m = 0; m < 8; m++) {
                        int n = LegacyEngine.encodeUnbound(cp, (m & 4) != 0, (m & 1) != 0, (m & 2) != 0, buffer);
                        f[2 + m] = n == 0 ? "_" : HEX.formatHex(buffer, 0, n);
                        characters++;
                    }
                }
                case "key" -> {
                    var terminal = keys[Integer.parseInt(f[3])];
                    for (int m = 0; m < 16; m++) {
                        // Back and shifted page keys are dispatched before encodeKey.
                        if (f[2].equals("BACK")) f[4 + m] = "platform";
                        else if ((m & 2) != 0 && (f[2].equals("PAGE_UP") || f[2].equals("PAGE_DOWN"))) f[4 + m] = "local";
                        else {
                            String code = terminal.encodeKey(Integer.parseInt(f[1]), m << 28);
                            f[4 + m] = hex(code == null ? null : code.getBytes(UTF_8));
                        }
                    }
                }
                case "mouse" -> {
                    var terminal = engine((f[1].equals("0") ? "" : "\033[?" + f[1] + "h")
                            + (f[2].equals("1") ? "\033[?1006h" : ""));
                    int i = 5;
                    for (int button : new int[]{0, 32, 64, 65}) for (boolean down : new boolean[]{true, false})
                        f[i++] = hex(terminal.encodeMouseEvent(button, Integer.parseInt(f[3]), Integer.parseInt(f[4]), down));
                }
                case "paste" -> {
                    String text = f[1].equals("_") ? "" : new String(HEX.parseHex(f[1]), UTF_8);
                    f[2] = hex(keys[0].formatPaste(text).getBytes(UTF_8));
                    f[3] = hex(bracketed.formatPaste(text).getBytes(UTF_8));
                }
                default -> throw new AssertionError(f[0]);
            }
            System.out.println(String.join("\t", f));
        }
        if (characters != 824) throw new AssertionError("Unexpected character count: " + characters);
    }
}
