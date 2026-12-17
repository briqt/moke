package android.graphics;

import java.io.PrintWriter;
import java.util.HexFormat;

public class Canvas {
    static boolean recording;
    private final PrintWriter out;
    private int depth = 1;
    public long checksum;
    public Canvas(PrintWriter stream) { out = stream; recording = stream != null; }
    public boolean isHardwareAccelerated() { return false; }
    public void getMatrix(Matrix matrix) {}
    public int getWidth() { return 1280; }
    public int getHeight() { return 800; }
    public int save() { if (recording) out.println("save "+depth); return depth++; }
    public void restoreToCount(int i) {
        if (recording) out.println("restore "+i);
        if (i != --depth) throw new AssertionError();
    }
    public void clipRect(float a,float b,float c,float d) {
        if (recording) out.println("clip "+a+" "+b+" "+c+" "+d);
        checksum += Float.floatToRawIntBits(c - a);
    }
    public void translate(float x, float y) { if (recording) out.println("translate "+x+" "+y); }
    public void scale(float x, float y) {
        if (recording) out.println("scale "+x+" "+y);
        checksum += Float.floatToRawIntBits(x);
    }
    public void getClipBounds(Rect r) {
        r.set(0, 4, getWidth(), getHeight());
        if (recording) out.println("clipBounds");
    }
    public void drawColor(int color, PorterDuff.Mode mode) {
        if (recording) out.println("color "+color+" "+mode);
        checksum += color;
    }
    public void drawPath(Path path, Paint p) {
        if (recording) out.println("path "+p+path);
        checksum += p.color + path.n;
    }
    public void drawRect(float l,float t,float r,float b,Paint p) {
        if (recording) out.println("rect "+l+" "+t+" "+r+" "+b+" "+p);
        checksum += p.color + Float.floatToRawIntBits(r);
    }
    public void drawText(char[] text, int start, int count, float x, float y, Paint p) {
        if (recording) {
            out.print("text "+start+" "+count+" "+x+" "+y+" "+p+" ");
            for (int i = start; i < start + count; i++) out.print(HexFormat.of().toHexDigits(text[i]));
            out.println();
        }
        checksum += p.color + count + Float.floatToRawIntBits(x);
    }
    public void drawTextRun(char[] text,int start,int count,int from,int length,float x,float y,boolean rtl,Paint p) {
        if (recording) {
            out.print("textRun "+start+" "+count+" "+from+" "+length+" "+x+" "+y+" "+rtl+" "+p+" ");
            for (int i = from; i < from + length; i++) out.print(HexFormat.of().toHexDigits(text[i]));
            out.println();
        }
        checksum += p.color + count + text[start] + Float.floatToRawIntBits(x);
    }
}
