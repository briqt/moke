package android.graphics;

/** Stable advances for aligned, overhanging, combining and non-grid text. */
public class Paint {
    public enum Style { FILL }
    public static final int ANTI_ALIAS_FLAG = 1;
    int color;
    boolean bold, aa;
    float skew, size, spacing;
    public Paint() {}
    public Paint(int flags) { aa = flags != 0; }
    public void setAntiAlias(boolean value) { aa = value; }
    public void setStyle(Style value) {}
    public void setTypeface(Typeface value) {}
    public void setTextSize(float value) { size = value; }
    public void setLetterSpacing(float value) { spacing = value; }
    public void setFakeBoldText(boolean value) { bold = value; }
    public void setTextSkewX(float value) { skew = value; }
    public void setAlpha(int alpha) { color = (alpha << 24) | (color & 0xffffff); }
    public void setColor(int value) { color = value; }
    public float getFontSpacing() { return size; }
    public float ascent() { return -size * .75f; }
    public float measureText(String text) { return text.length() * size * (.5f + spacing); }
    public float measureText(char[] text, int start, int count) {
        float advance = 0;
        for (int i = start; i < start + count; i++) {
            char c = text[i];
            if (c == '\u0301' || Character.isLowSurrogate(c)) continue;
            // Grid advances with overhanging italic ink exercise symbol isolation.
            advance += c < 128 || (skew != 0 && "éжλ".indexOf(c) >= 0) ? 8 : c == '界' ? 16 : c == '\ue123' ? 8 : 11.5f;
        }
        return advance;
    }
    public void getTextBounds(char[] text, int start, int count, Rect out) {
        out.set(skew == 0 ? 0 : -1, -11, text[start] == '\ue123' ? 16 :
            (int) Math.ceil(measureText(text, start, count)) + (bold ? 1 : 0), 4);
    }
    public float getUnderlinePosition() { return 1.5f; }
    public boolean hasGlyph(String text) { return false; }
    public float getUnderlineThickness() { return 1.25f; }
    public float getStrikeThruPosition() { return -4; }
    public float getStrikeThruThickness() { return .75f; }
    @Override public String toString() { return color+" "+bold+" "+aa+" "+skew+" "+size; }
}
