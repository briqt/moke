package android.graphics;

public class Path {
    public enum Direction { CW }
    private final StringBuilder path = new StringBuilder();
    int n;
    public void reset() { n = 0; path.setLength(0); }
    public boolean isEmpty() { return n == 0; }
    public void addRect(float x, float y, float r, float b, Direction dir) {
        n++;
        if (Canvas.recording) path.append(" R "+x+" "+y+" "+r+" "+b+" "+dir);
    }
    public void moveTo(float x, float y) { n++; if (Canvas.recording) path.append(" M "+x+" "+y); }
    public void lineTo(float x, float y) { n++; if (Canvas.recording) path.append(" L "+x+" "+y); }
    public void quadTo(float x, float y, float a, float b) {
        n++;
        if (Canvas.recording) path.append(" Q "+x+" "+y+" "+a+" "+b);
    }
    public void cubicTo(float x, float y, float a, float b, float c, float d) {
        n++;
        if (Canvas.recording) path.append(" C "+x+" "+y+" "+a+" "+b+" "+c+" "+d);
    }
    public void close() { n++; if (Canvas.recording) path.append(" Z"); }
    @Override public String toString() { return path.toString(); }
}
