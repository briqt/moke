package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.util.SparseArray;

import com.termux.terminal.DrawSource;
import com.termux.terminal.LegacyGlyph;

/** Renders a terminal using one grid for backgrounds, graphics, text and interaction. */
public final class TerminalRenderer implements DrawSource.Sink {
    final int mTextSize;
    final Typeface mTypeface;
    private final Paint mTextPaint = new Paint();
    private final Paint mBackgroundPaint = new Paint(0);
    final float mFontWidth;
    final int mFontLineSpacing;
    private final int mFontAscent;
    final int mFontLineSpacingAndAscent;
    private final float mBaselineShift;
    private final TerminalGraphics mGraphics;
    private final int lightStroke;
    private GlyphPainter glyphPainter;
    private final SparseArray<Boolean> flags = new SparseArray<>();

    /** Optional host adapter for scalar graphics. All native preparation precedes both passes. */
    public interface GlyphPainter {
        void prepare(DrawSource source, Canvas canvas, float width, int height, int light);
        boolean draw(Canvas canvas, DrawSource.Run run, float top, int color);
        default boolean combineFlags() { return true; }
    }
    private final Rect mTextBounds = new Rect();
    private final Rect mClipBounds = new Rect();
    private final float[] asciiMeasures = new float[127];
    private final int[] asciiLeft = new int[127];
    private final int[] asciiRight = new int[127];
    private final int[] asciiTop = new int[127];
    private final int[] asciiBottom = new int[127];
    private static final int METRIC_CACHE_LIMIT = 1024;
    private final SparseArray<GlyphMetrics> mGlyphMetrics = new SparseArray<>();
    private int mFontEffect = -1;

    private static final class GlyphMetrics {
        final float advance;
        final int left, top, right, bottom;
        GlyphMetrics(float advance, Rect bounds) {
            this.advance = advance;
            left = bounds.left;
            top = bounds.top;
            right = bounds.right;
            bottom = bounds.bottom;
        }
    }
    private Canvas canvas;
    private DrawSource frame;
    private float bottom;
    private boolean backgrounds, cursorVisible;

    public TerminalRenderer(int textSize, Typeface typeface) {
        this(textSize, typeface, 1f, 0f);
    }

    /** Spacing keeps the existing grid semantics; glyphs themselves are not stretched. */
    public TerminalRenderer(int textSize, Typeface typeface, float lineSpacingMul, float letterSpacingEm) {
        mTextSize = textSize;
        mTypeface = typeface;
        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);
        mTextPaint.setLetterSpacing(letterSpacingEm);
        float naturalSpacing = mTextPaint.getFontSpacing();
        mFontLineSpacing = (int) Math.ceil(naturalSpacing * lineSpacingMul);
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mTextPaint.measureText("X");
        mBaselineShift = GlyphLayout.baselineShift((int) Math.ceil(naturalSpacing), mFontLineSpacing);
        mGraphics = new TerminalGraphics(mFontWidth, mFontLineSpacing);
        lightStroke = Math.max(1, (int) Math.ceil(mTextPaint.getUnderlineThickness()));

        // Letter spacing belongs to the grid; each glyph keeps its natural metrics.
        mTextPaint.setLetterSpacing(0f);
        char[] sample = new char[1];
        for (int i = 0; i < asciiMeasures.length; i++) {
            sample[0] = (char) i;
            asciiMeasures[i] = mTextPaint.measureText(sample, 0, 1);
            mTextPaint.getTextBounds(sample, 0, 1, mTextBounds);
            asciiLeft[i] = mTextBounds.left;
            asciiRight[i] = mTextBounds.right;
            asciiTop[i] = mTextBounds.top;
            asciiBottom[i] = mTextBounds.bottom;
        }
    }

    /** Consumes one published frame and releases the borrowed row storage after both passes. */
    public void render(DrawSource source, Canvas target) {
        render(source, target, null);
    }

    public void render(DrawSource source, Canvas target, GlyphPainter painter) {
        try (source) {
            if (painter != null) painter.prepare(source, target, mFontWidth, mFontLineSpacing, lightStroke);
            glyphPainter = painter;
            renderFrame(source, target);
        } finally {
            glyphPainter = null;
        }
    }

    private void renderFrame(DrawSource source, Canvas target) {
        if (source.reverse()) target.drawColor(source.palette(256), PorterDuff.Mode.SRC);
        int save = target.save();
        try {
            canvas = target;
            frame = source;
            cursorVisible = source.cursorVisible();
            canvas.clipRect(0, mFontLineSpacingAndAscent, canvas.getWidth(), canvas.getHeight());
            canvas.translate(0, -source.fraction() * mFontLineSpacing);
            int end = source.firstRow() + source.rowCount();
            // Complete all backgrounds before any ink borrowed by a preceding cluster.
            for (int pass = 0; pass < 2; pass++) {
                backgrounds = pass == 0;
                bottom = mFontLineSpacingAndAscent;
                for (int row = source.firstRow(); row < end; row++) {
                    bottom += mFontLineSpacing;
                    source.row(row).visitRuns(backgrounds, cursorVisible, this);
                }
            }
        } finally {
            frame = null;
            canvas = null;
            target.restoreToCount(save);
        }
    }

    @Override public boolean gridAligned(char[] text, int start, int count, int columns, int flags) {
        applyFontStyle(flags);
        return gridAligned(measure(text, start, count), columns * mFontWidth);
    }

    @Override public void drawRun(DrawSource.Row row, DrawSource.Run run) {
        int startColumn = run.column(), columns = run.columns();
        float left = startColumn * mFontWidth;
        float right = (startColumn + columns) * mFontWidth;
        float top = bottom - mFontLineSpacing;
        if (backgrounds) {
            int background = run.background(cursorVisible);
            if (background != frame.palette(257)) {
                mBackgroundPaint.setColor(background);
                canvas.drawRect(left, top, right, bottom, mBackgroundPaint);
            }
            if (run.searchColor() != 0) {
                mBackgroundPaint.setColor(run.searchColor());
                canvas.drawRect(left, top, right, bottom, mBackgroundPaint);
            }
            if (cursorVisible && run.cursor() && frame.palette(258) != 0) {
                mBackgroundPaint.setColor(frame.palette(258));
                if (frame.cursorShape() == DrawSource.UNDERLINE) top = bottom - mFontLineSpacing / 4f;
                else if (frame.cursorShape() == DrawSource.BAR) right = left + (right - left) / 4f;
                canvas.drawRect(left, top, right, bottom, mBackgroundPaint);
            }
            return;
        }
        if ((run.flags() & DrawSource.INVISIBLE) != 0) return;
        applyFontStyle(run.flags());
        int color = run.foreground(cursorVisible);
        mTextPaint.setColor(color);
        float baseline = bottom - mFontLineSpacingAndAscent + mBaselineShift;
        char[] text = row.text();
        int startIndex = run.start(), end = run.end(), count = end - startIndex;
        if (run.glyphCodePoint() != 0) {
            // Bare renderers (including the transcript tool) have no application adapter.
            boolean painted = glyphPainter != null
                ? glyphPainter.draw(canvas, run, top, color)
                : mGraphics.drawRepeated(canvas, LegacyGlyph.primitive(run.glyphCodePoint()), left, top, color, columns);
            if (!painted) {
                // Optional separators keep their original symbol permissions when drawn as text.
                boolean borrow = (run.borrowMask() & (cursorVisible ? 2 : 1)) != 0;
                int units = Character.charCount(run.glyphCodePoint());
                for (int offset = 0; offset < columns; offset += run.glyphColumns()) {
                    drawGlyph(text, startIndex, units, startColumn + offset, run.glyphColumns(), baseline, borrow);
                }
            }
        } else if (run.flagPair()) {
            if (glyphPainter != null && glyphPainter.combineFlags() && hasFlag(text, startIndex)) {
                drawGlyph(text, startIndex, count, startColumn, 2, baseline, false);
            } else {
                int second = row.clusterEnd(startIndex);
                drawGlyph(text, startIndex, second - startIndex, startColumn, 1, baseline, false);
                drawGlyph(text, second, end - second, startColumn + 1, 1, baseline, false);
            }
        } else if (run.primitive() != DrawSource.TEXT) {
            mGraphics.drawRepeated(canvas, run.primitive(), left, top, color, columns);
        } else if (count > 0) {
            float advance = measure(text, startIndex, count);
            if (!run.isolatedSymbol() && gridAligned(advance, columns * mFontWidth)) {
                canvas.drawTextRun(text, startIndex, count, startIndex, count, left, baseline, false, mTextPaint);
            } else {
                int index = startIndex, column = startColumn;
                boolean borrow = (run.borrowMask() & (cursorVisible ? 2 : 1)) != 0;
                while (index < end) {
                    int width = row.clusterWidth(index);
                    int next = row.clusterEnd(index);
                    drawGlyph(text, index, next - index, column, width, baseline, borrow);
                    index = next;
                    column += width;
                }
            }
        }
        drawDecorations(canvas, left, right, baseline, run);
    }

    private boolean hasFlag(char[] text, int start) {
        // Both indicators are supplementary scalars in the same surrogate block.
        int key = (text[start + 1] << 16) | text[start + 3];
        Boolean supported = flags.get(key);
        if (supported == null) {
            supported = mTextPaint.hasGlyph(new String(text, start, 4));
            flags.put(key, supported);
        }
        return supported;
    }

    private void drawGlyph(char[] text, int index, int count, int column, int columns,
                           float baseline, boolean borrow) {
        float advance = measure(text, index, count);
        bounds(text, index, count);
        float span = columns * mFontWidth;
        float available = span;
        float inkWidth = Math.max(advance, mTextBounds.right) - Math.min(0, mTextBounds.left);
        if (inkWidth > span && borrow) available += mFontWidth;
        float scale = GlyphLayout.scale(advance, mTextBounds.left, mTextBounds.right, available);
        float offset = GlyphLayout.origin(advance, mTextBounds.left, mTextBounds.right, span, available, scale);
        float left = column * mFontWidth;
        int save = canvas.save();
        canvas.getClipBounds(mClipBounds);
        canvas.clipRect(left, mClipBounds.top, left + available, mClipBounds.bottom);
        canvas.translate(left + offset, baseline);
        canvas.scale(scale, scale);
        canvas.drawTextRun(text, index, count, index, count, 0, 0, false, mTextPaint);
        canvas.restoreToCount(save);
    }

    private boolean gridAligned(float advance, float span) {
        return Math.abs(advance - span) <= mFontWidth * 0.01f;
    }

    private float measure(char[] text, int start, int count) {
        if (count == 1 && text[start] < asciiMeasures.length && mFontEffect == 0)
            return asciiMeasures[text[start]];
        GlyphMetrics cached = metrics(text, start, count);
        return cached == null ? mTextPaint.measureText(text, start, count) : cached.advance;
    }

    private void bounds(char[] text, int start, int count) {
        if (count == 1 && text[start] < asciiMeasures.length && mFontEffect == 0) {
            int cp = text[start];
            mTextBounds.set(asciiLeft[cp], asciiTop[cp], asciiRight[cp], asciiBottom[cp]);
            return;
        }
        GlyphMetrics cached = metrics(text, start, count);
        if (cached == null) mTextPaint.getTextBounds(text, start, count, mTextBounds);
        else mTextBounds.set(cached.left, cached.top, cached.right, cached.bottom);
    }

    /** Per-renderer, style-aware cache; combining/contextual runs are measured as runs. */
    private GlyphMetrics metrics(char[] text, int start, int count) {
        int cp = Character.codePointAt(text, start, start + count);
        if (count != Character.charCount(cp)) return null;
        int key = (cp << 2) | mFontEffect;
        GlyphMetrics cached = mGlyphMetrics.get(key);
        if (cached == null && mGlyphMetrics.size() < METRIC_CACHE_LIMIT) {
            float advance = mTextPaint.measureText(text, start, count);
            mTextPaint.getTextBounds(text, start, count, mTextBounds);
            cached = new GlyphMetrics(advance, mTextBounds);
            mGlyphMetrics.put(key, cached);
        }
        return cached;
    }

    private void applyFontStyle(int flags) {
        int effect = flags & (DrawSource.BOLD | DrawSource.ITALIC);
        if (effect == mFontEffect) return;
        mFontEffect = effect;
        mTextPaint.setFakeBoldText((effect & DrawSource.BOLD) != 0);
        mTextPaint.setTextSkewX((effect & DrawSource.ITALIC) != 0 ? -0.35f : 0f);
    }

    private void drawDecorations(Canvas canvas, float left, float right, float baseline, DrawSource.Run run) {
        if (run.underline() != 0) {
            float y = baseline + mTextPaint.getUnderlinePosition();
            canvas.drawRect(left, y, right, y + Math.max(1f, mTextPaint.getUnderlineThickness()), mTextPaint);
        }
        if ((run.flags() & DrawSource.STRIKE) != 0) {
            float y = baseline + mTextPaint.getStrikeThruPosition();
            canvas.drawRect(left, y, right, y + Math.max(1f, mTextPaint.getStrikeThruThickness()), mTextPaint);
        }
    }

    public float getFontWidth() { return mFontWidth; }
    public int getFontLineSpacing() { return mFontLineSpacing; }
}
