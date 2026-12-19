import android.graphics.Canvas;
import com.termux.terminal.TerminalColors;
import com.termux.view.TerminalRenderer;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Replay the same synthetic inputs across renderer revisions. The engine's frame example
 * draws each terminal; this host renders the frames it wrote.
 */
public final class Frames {
    final class Frame {
        final String name;
        /** The script that opens this terminal and brings it to the state to draw. */
        final StringBuilder script = new StringBuilder();
        int top, first = -1, last = -1, start = -1, end = -1;
        float fraction;
        int[] spans;
        boolean phase = true;
        Frame(String name, int columns, int rows) {
            this.name = name;
            script.append("frame ").append(columns).append(' ').append(rows).append('\n');
        }
        void step(String line) { script.append(line).append('\n'); }
        void data(byte[] data) { step("data " + HexFormat.of().formatHex(data)); }
        void search(String query) { step("find " + HexFormat.of().formatHex(query.getBytes(StandardCharsets.UTF_8))); }
        int q16() { return top == 0 ? 0 : Math.max(0, Math.min(65535, (int) (fraction * 65536))); }
        String draw() {
            StringBuilder out = new StringBuilder(script);
            out.append("view ").append(top).append(' ').append(q16()).append('\n');
            if (start >= 0) {
                out.append("select ").append(first).append(' ').append(last).append(' ')
                    .append(start).append(' ').append(end).append('\n');
            } else if (spans != null) {
                out.append("tap");
                for (int v : spans) out.append(' ').append(v);
                out.append('\n');
            }
            return out.append("draw\n").toString();
        }
    }

    private final TerminalRenderer renderer = new TerminalRenderer(16, null, 1.125f, 0);
    private final Canvas canvas;
    private final List<Frame> frames = new ArrayList<>();

    private Frame add(String name, String text) {
        var f = new Frame(name, 20, 4);
        f.data(text.getBytes(StandardCharsets.UTF_8));
        frames.add(f);
        return f;
    }

    private Frames(String dir, PrintWriter out) throws IOException {
        canvas = new Canvas(out);
        try (var paths = Files.list(Path.of(dir))) {
            for (var path : paths.filter(p -> p.toString().endsWith(".trace")).sorted().toList()) {
                List<String> ops = Files.readAllLines(path);
                for (int n = 0; n < ops.size(); n++) {
                    if (ops.get(n).equals("show") || ops.get(n).startsWith("find "))
                        replay(path.getFileName()+":"+n, ops.subList(0,n+1));
                }
            }
        }
        String esc = "\033[";
        Frame f = add("reverse-selection", esc+"?5h"+esc+"7;1;31mabc"+esc+"0mdef");
        f.first = f.last = 0; f.start = 1; f.end = 4;
        f = add("dim-focus", esc+"2;34mhit hit"+esc+"1;2H");
        f.search("hit");
        add("wide-tail", "界界"+esc+"1;2H");
        add("borrow-space", "\ue123 "+esc+"3;9m\ue123 "+esc+"0m\ue123"+esc+"31m ");
        add("borrow-cursor", "\ue123 "+esc+"1;2H");
        f = add("borrow-hidden", "\ue123 "+esc+"1;2H");
        // Blinking enabled, in the phase that hides the cursor.
        f.phase = false;
        f = add("borrow-overlays", "\ue123 \ue123 \ue123 ");
        f.spans = new int[]{0,1,1,0,4,4};
        f.search(" ");
        add("palette-first", esc+"31mabc\033]4;1;#123456\007"+esc+"?5h");
        f = add("fraction", "0\r\n1\r\n2\r\n3\r\n4\r\n5");
        f.top = -2; f.fraction = .375f;
        add("styles", esc+"1;4;5;9mabc"+esc+"8mdef"+esc+"0mA\u0301界😀");
        if (Boolean.getBoolean("extended")) {
            add("x-italic-letters-symbol", esc+"3méжλ\ue123X"+esc+"0m");
            add("x-underline-cursor", esc+"4 qabc"+esc+"1;2H");
            add("x-bar-cursor", esc+"6 q\ue123 x"+esc+"1;1H");
            add("x-bar-cursor-adj", esc+"6 q\ue123 x"+esc+"1;2H");
            add("x-reverse-block-inverse", esc+"?5h"+esc+"7mab"+esc+"0mcd"+esc+"1;1H");
            f = add("x-focus-selection", esc+"2mhit hit"+esc+"1;5H");
            f.search("hit"); f.first = f.last = 0; f.start = 0; f.end = 5;
            add("x-clusters", "e\u0301x\ud83d\udc68\u200d\ud83d\udc69 \u2764\ufe0f \u2603\ufe0f a\u200db");
            add("x-wide-eol", "0123456789012345678\u754c" + "z");
            add("x-symbol-combining", "\u2605\u0301 \u2605 \u2500\u0301\u2500\u2500");
            add("x-bright-blink", esc+"5;32mab"+esc+"1;33mcd"+esc+"2;1;34mef");
            add("x-cursor-off", esc+"?25l\ue123 "+esc+"1;1H");
            add("x-erase-simple", "\u754c\u0301"+esc+"2K"+esc+"1;1Hab\u2605 ");
            add("x-neighbor-styles", "\ue123"+esc+"44m "+esc+"0m\ue123"+esc+"7m "+esc+"0m\ue123"+esc+"4m "+esc+"0m\ue123"+esc+"39;49m ");
            add("x-zw-only", "a\u200b \u2605\u200d ");
        }
        add("patterns", "⣿⠀🬀𜴀░▒▓");
        StringBuilder graphics = new StringBuilder();
        for (int cp = 0x2500; cp <= 0x259f; cp++) graphics.appendCodePoint(cp);
        for (int cp = 0xe0b0; cp <= 0xe0bf; cp++) graphics.appendCodePoint(cp);
        for (int i=0; i<graphics.length(); i+=64)
            add("graphics-"+i, graphics.substring(i,Math.min(i+64,graphics.length()))+"███╬╬─");
    }

    private void replay(String name, List<String> ops) {
        Frame f = null;
        for (String line : ops) {
            String[] p = line.split(" ");
            switch (p[0]) {
                case "size" -> f = new Frame(name, Integer.parseInt(p[1]), Integer.parseInt(p[2]));
                case "data" -> f.data(HexFormat.of().parseHex(p[1]));
                // Columns, rows, then the anchor's column and row.
                case "resize" -> f.step("resize " + p[1] + " " + p[2] + " " + p[3] + " " + p[4]);
                case "reset" -> f.step("reset");
                case "history", "copy", "link", "input", "show", "find" -> { }
                default -> throw new IllegalArgumentException(p[0]);
            }
        }
        String last = ops.get(ops.size()-1);
        if (last.startsWith("find ")) f.step(last);
        frames.add(f);
    }

    /** Has the frame example draw every terminal, then renders its frames in order. */
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of(args[1]).toAbsolutePath().getParent(), "frames");
        try (PrintWriter out = new PrintWriter(args[1],StandardCharsets.UTF_8)) {
            Frames suite = new Frames(args[0],out);
            StringBuilder script = new StringBuilder("palette");
            for (int color : TerminalColors.COLOR_SCHEME.mDefaultColors) script.append(' ').append(color);
            script.append('\n');
            for (Frame f : suite.frames) script.append(f.draw());
            Path file = dir.resolve("frames.script");
            Files.writeString(file, script);
            Process example = new ProcessBuilder(System.getProperty("frames"), file.toString(), dir.toString())
                .inheritIO().start();
            if (example.waitFor() != 0) throw new IOException("Frame example failed");
            for (int i = 0; i < suite.frames.size(); i++) {
                Frame f = suite.frames.get(i);
                out.println("# "+f.name);
                new Adapter().draw(suite.renderer, suite.canvas, dir.resolve(i + ".vtf1"), f.top, f.q16(), f.phase);
            }
            if (out.checkError()) throw new IOException(args[1]);
            System.out.println("Frames: "+suite.frames.size());
        } finally {
            try (var files = Files.list(dir)) {
                for (Path p : files.toList()) Files.delete(p);
            }
            Files.delete(dir);
        }
    }
}
