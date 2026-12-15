// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

package com.termux.terminal;

import android.view.KeyEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class Replay extends TerminalOutput {
    private static final HexFormat HEX = HexFormat.of();
    private static final java.lang.reflect.Field PENDING;
    static {
        try {
            PENDING = TerminalEmulator.class.getDeclaredField("mAboutToAutoWrap");
            PENDING.setAccessible(true);
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }
    private static String hex(String s) { return HEX.formatHex(s.getBytes(StandardCharsets.UTF_8)); }
    private final boolean dump;
    private int block, sequence;
    private long bytes, ns, resize, lifecycle, export;
    private TerminalEmulator term;
    private record Effect(String name, Object value, String body) {
        String format() {
            if (value instanceof byte[] data) return name + " " + HEX.formatHex(data);
            if (body != null) return name + " " + (value == null ? "-" : hex((String)value)) + " " + hex(body);
            return value == null ? name : name + " " + hex((String)value);
        }
    }
    private final List<Effect> effects = new ArrayList<>();

    Replay(boolean dump) { this.dump = dump; }
    @Override public void write(byte[] data, int off, int len) { effects.add(new Effect("reply",Arrays.copyOfRange(data,off,off+len),null)); }
    @Override public void titleChanged(String oldValue, String value) { effects.add(new Effect("title",value,null)); }
    @Override public void onRemoteCopyTextToClipboard(String text) { effects.add(new Effect("clipboard",text,null)); }
    @Override public void onDirectoryChanged(String s) { effects.add(new Effect("directory",s,null)); }
    @Override public void onNotification(String title, String body) { effects.add(new Effect("notify",title,body)); }
    @Override public void onBell() { effects.add(new Effect("bell",null,null)); }
    @Override public void onCopyTextToClipboard(String s) { throw new AssertionError(); }
    @Override public void onPasteTextFromClipboard() { throw new AssertionError(); }
    @Override public void onColorsChanged() {}

    private void flush() {
        if (dump) for (Effect e : effects) System.out.println("E " + block + " " + (++sequence) + " " + e.format());
        effects.clear();
    }
    private static byte[] palette(TerminalColors colors) {
        byte[] bytes = new byte[259 * 3];
        int i = 0;
        for (int rgb : colors.mCurrentColors) {
            bytes[i++] = (byte)(rgb >> 16);
            bytes[i++] = (byte)(rgb >> 8);
            bytes[i++] = (byte)rgb;
        }
        return bytes;
    }
    private static int color(int n) {
        return n < 0 ? 0x1000000 | (n & 0xffffff) : (n >= 256 ? -1 : n);
    }
    private void show() throws Exception {
        TerminalBuffer b = term.getScreen();
        System.out.println("B " + block);
        System.out.printf("S %d %d %d %b %d %d %b %d %b %b %b %b %b %b %b %s%n",
            term.mColumns,term.mRows,b.getActiveTranscriptRows(),term.isAlternateBufferActive(),
            term.getCursorCol(),term.getCursorRow(),term.isCursorEnabled(),term.getCursorStyle(),
            PENDING.getBoolean(term),term.isCursorKeysApplicationMode(),term.isKeypadApplicationMode(),
            term.isMouseTrackingActive(),term.isAlternateScrollEnabled(),term.isBracketedPasteMode(),
            term.isReverseVideo(),HEX.formatHex(palette(term.mColors)));
        for (int y = -b.getActiveTranscriptRows(); y < term.mRows; y++) {
            TerminalRow row = b.mLines[b.externalToInternalRow(y)];
            StringBuilder s = new StringBuilder("R " + y + " " + (row != null && row.mLineWrap));
            int index = 0;
            boolean tail = false;
            for (int x = 0; x < term.mColumns; x++) {
                int width = 1;
                String glyph = " ";
                if (tail) { width = 0; tail = false; }
                else if (row != null && index < row.getSpaceUsed()) {
                    int at = index, used = row.getSpaceUsed();
                    int cp = Character.codePointAt(row.mText, index, used);
                    width = Math.max(1, WcWidth.width(cp));
                    index += Character.charCount(cp);
                    while (index < used && WcWidth.width(row.mText, index) <= 0)
                        index += Character.charCount(Character.codePointAt(row.mText, index, used));
                    glyph = new String(row.mText, at, index-at);
                    tail = width == 2;
                    if (x == term.mColumns-1 && row.mLineWrap && row.mWideCharSkippedLastCol) width = 3;
                }
                long style = row == null ? TextStyle.NORMAL : row.getStyle(x);
                s.append(' ').append(hex(glyph)).append(':').append(width)
                    .append(':').append(color(TextStyle.decodeForeColor(style)))
                    .append(':').append(color(TextStyle.decodeBackColor(style)))
                    .append(':').append(TextStyle.decodeEffect(style) & 511);
            }
            System.out.println(s);
        }
    }

    private void input() {
        int[] keys = {KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MOVE_HOME,
                      KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL};
        for (int i=0; i<keys.length; i++) {
            String value = KeyHandler.getCode(keys[i], i==1 ? KeyHandler.KEYMOD_SHIFT : 0,
                term.isCursorKeysApplicationMode(),term.isKeypadApplicationMode());
            System.out.println("I " + hex(value));
        }
        for (int i=0; i<3; i++) {
            byte[] value = term.isMouseTrackingActive()
                ? term.encodeMouseEvent(i==2 ? TerminalEmulator.MOUSE_WHEELUP_BUTTON : 0,3,2,i!=1) : new byte[0];
            System.out.println("I " + HEX.formatHex(value));
        }
    }

    private record Op(String kind, byte[] data, int[] pos) {
        static Op parse(String line) {
            String[] p = line.split(" ");
            if (p[0].equals("data") || p[0].equals("find")) return new Op(p[0],HEX.parseHex(p[1]),null);
            return new Op(p[0], null, Arrays.stream(p).skip(1).mapToInt(Integer::parseInt).toArray());
        }
    }
    private record Trace(String name, List<Op> ops) {}
    private void run(Trace trace) throws Exception {
        if (dump) System.out.println("T " + trace.name);
        block = sequence = 0;
        long generation = 0;
        for (Op op : trace.ops) {
            int[] a = op.pos;
            switch(op.kind) {
                case "size" -> {
                    long start = System.nanoTime();
                    term = new TerminalEmulator(this,a[0],a[1],8,16,2000,null);
                    lifecycle += System.nanoTime() - start;
                    generation = term.getScreen().getHistoryGeneration();
                }
                case "data" -> {
                    block++;
                    long start = System.nanoTime();
                    term.append(op.data, op.data.length);
                    ns += System.nanoTime() - start;
                    bytes += op.data.length;
                    flush();
                }
                case "reset" -> { term.reset(); effects.add(new Effect("reset",null,null)); flush(); }
                case "resize" -> {
                    long start = System.nanoTime();
                    term.setResizeAnchor(a[3],a[2]);
                    term.resize(a[0],a[1],8,16);
                    int[] point = term.takeResizeAnchor();
                    resize += System.nanoTime() - start;
                    flush();
                    if (dump) System.out.println("A " + (point == null ? "-" : point[0]+" "+point[1]));
                }
                case "history" -> {
                    if (!dump) continue;
                    TerminalBuffer buffer = term.getScreen();
                    long epoch = term.getScreenEpoch() + buffer.getHistoryGeneration() - generation;
                    System.out.println("H " + block + " " + buffer.getActiveTranscriptRows() + " " + epoch + " " + buffer.getHistoryShift());
                }
                case "show" -> { if (dump) { long start = System.nanoTime(); show(); export += System.nanoTime()-start; } }
                case "find" -> {
                    if (!dump) continue;
                    var result = TerminalBufferSearch.search(term.getScreen(),new String(op.data,StandardCharsets.UTF_8));
                    StringBuilder s = new StringBuilder("F");
                    for (var m : result.matches) {
                        s.append(" ");
                        for (var span : m.spans) s.append(span.row).append(',').append(span.startCol).append(',').append(span.endCol).append('/');
                    }
                    System.out.println(s);
                }
                case "copy" -> { if (dump) System.out.println("C " + hex(term.getSelectedText(a[0],a[1],a[2],a[3]))); }
                case "link" -> { if (dump) System.out.println("U -"); }
                case "input" -> { if (dump) input(); }
                default -> throw new IllegalArgumentException(op.kind);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        if (args[0].equals("palette")) { Files.write(Path.of(args[1]),palette(new TerminalColors())); return; }
        long read = System.nanoTime();
        List<Trace> traces = new ArrayList<>();
        for (int i=1;i<args.length;i++) {
            Path path = Path.of(args[i]);
            traces.add(new Trace(path.getFileName().toString(),Files.readAllLines(path).stream().map(Op::parse).toList()));
        }
        long preload = System.nanoTime() - read;
        Replay replay = new Replay(args[0].equals("dump"));
        if (replay.dump) { for (Trace t:traces) replay.run(t); System.err.println("export_ns " + replay.export); return; }
        for (int n=0;n<80;n++) for (Trace t:traces) replay.run(t);
        replay.ns = replay.bytes = replay.lifecycle = replay.resize = 0;
        long start=System.nanoTime();
        for (int n=0;n<250;n++) for (Trace t:traces) replay.run(t);
        System.out.println(replay.bytes+" "+replay.ns+" "+(System.nanoTime()-start)+" "+preload+" "+replay.resize+" "+replay.lifecycle);
    }
}
