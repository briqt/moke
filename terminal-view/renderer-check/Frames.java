import android.graphics.Canvas;
import com.termux.terminal.TerminalOutput;
import com.termux.view.TerminalRenderer;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Identical input for the two isolated renderers. Only drawing is timed. */
public final class Frames extends TerminalOutput implements Runnable {
    public void write(byte[] b, int from, int count) {}
    public void onBell() {}
    public void onColorsChanged() {}
    public void onCopyTextToClipboard(String s) {}
    public void onPasteTextFromClipboard() {}
    public void titleChanged(String a, String b) {}

    final class Frame {
        final Adapter adapter;
        final String name;
        int top, first = -1, last = -1, start = -1, end = -1;
        float fraction;
        int[] spans;
        Frame(String name, Adapter adapter) { this.name = name; this.adapter = adapter; }
        void draw() { adapter.draw(renderer, canvas, this); }
    }

    private final TerminalRenderer renderer = new TerminalRenderer(16, null, 1.125f, 0);
    private final Canvas canvas;
    private final List<Frame> frames = new ArrayList<>();

    private Frame add(String name, String text) {
        Adapter a = new Adapter(this, 20, 4);
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        a.engine.append(data, data.length);
        var f = new Frame(name, a);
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
        f.adapter.search("hit");
        add("wide-tail", "界界"+esc+"1;2H");
        add("borrow-space", "\ue123 "+esc+"3;9m\ue123 "+esc+"0m\ue123"+esc+"31m ");
        add("borrow-cursor", "\ue123 "+esc+"1;2H");
        f = add("borrow-hidden", "\ue123 "+esc+"1;2H");
        f.adapter.engine.setCursorBlinkingEnabled(true);
        f.adapter.engine.setCursorBlinkState(false);
        f = add("borrow-overlays", "\ue123 \ue123 \ue123 ");
        f.spans = new int[]{0,1,1,0,4,4};
        f.adapter.search(" ");
        add("palette-first", esc+"31mabc\033]4;1;#123456\007"+esc+"?5h");
        f = add("fraction", "0\r\n1\r\n2\r\n3\r\n4\r\n5");
        f.top = -2; f.fraction = .375f;
        add("styles", esc+"1;4;5;9mabc"+esc+"8mdef"+esc+"0mA\u0301界😀");
        StringBuilder graphics = new StringBuilder();
        for (int cp = 0x2500; cp <= 0x259f; cp++) graphics.appendCodePoint(cp);
        for (int cp = 0xe0b0; cp <= 0xe0b7; cp++) graphics.appendCodePoint(cp);
        for (int i=0; i<graphics.length(); i+=64)
            add("graphics-"+i, graphics.substring(i,Math.min(i+64,graphics.length()))+"███╬╬─");
    }

    private void replay(String name, List<String> ops) {
        Adapter a = null;
        for (String line : ops) {
            String[] p = line.split(" ");
            switch (p[0]) {
                case "size" -> a = new Adapter(this,Integer.parseInt(p[1]),Integer.parseInt(p[2]));
                case "data" -> {
                    byte[] b = HexFormat.of().parseHex(p[1]);
                    a.engine.append(b,b.length);
                }
                case "resize" -> {
                    a.engine.setResizeAnchor(Integer.parseInt(p[4]),Integer.parseInt(p[3]));
                    a.engine.resize(Integer.parseInt(p[1]),Integer.parseInt(p[2]),8,16);
                    a.engine.takeResizeAnchor();
                }
                case "reset" -> a.engine.reset();
                case "history", "copy", "link", "input", "show", "find" -> { }
                default -> throw new IllegalArgumentException(p[0]);
            }
        }
        String last = ops.get(ops.size()-1);
        if (last.startsWith("find ")) a.search(new String(HexFormat.of().parseHex(last.substring(5)), StandardCharsets.UTF_8));
        frames.add(new Frame(name,a));
    }
    public static Runnable load(String dir) throws IOException { return new Frames(dir,null); }
    public int size() { return frames.size(); }
    public long checksum() { return canvas.checksum; }
    @Override public void run() {
        for (int i = 0; i < frames.size(); i++) frames.get(i).draw();
    }
    public static void main(String[] args) throws IOException {
        try (PrintWriter out = new PrintWriter(args[1],StandardCharsets.UTF_8)) {
            Frames suite = new Frames(args[0],out);
            for (Frame f : suite.frames) {
                out.println("# "+f.name);
                f.draw();
            }
            if (out.checkError()) throw new IOException(args[1]);
            System.out.println("Frames: "+suite.size());
        }
    }
}
