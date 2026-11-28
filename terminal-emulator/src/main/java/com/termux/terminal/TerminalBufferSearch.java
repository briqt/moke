package com.termux.terminal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

/**
 * Case-insensitive substring search across a {@link TerminalBuffer}'s scrollback and visible screen,
 * joining soft-wrapped physical rows into logical lines and mapping matches back to exact grid column
 * intervals (accounting for wide CJK glyphs, surrogate pairs, and combining characters).
 */
public final class TerminalBufferSearch {

    /** Maximum UTF-16 chars joined into a single logical line chunk to bound memory on newline-free streams. */
    private static final int MAX_LOGICAL_LINE_CHARS = 32_768;

    private TerminalBufferSearch() {}

    /** Contiguous highlighted cell interval {@code [startCol, endCol)} on one physical {@code row}. */
    public static final class Span {
        public final int row;
        public final int startCol;
        public final int endCol;

        public Span(int row, int startCol, int endCol) {
            this.row = row;
            this.startCol = startCol;
            this.endCol = endCol;
        }
    }

    /** A logical match, spanning one or more contiguous soft-wrapped physical rows. */
    public static final class Match {
        public final Span[] spans;

        public Match(Span[] spans) {
            this.spans = spans;
        }

        public int firstRow() {
            return spans[0].row;
        }

        public int firstCol() {
            return spans[0].startCol;
        }

        public int lastRow() {
            return spans[spans.length - 1].row;
        }
    }

    /** Immutable search snapshot tied to a buffer identity, {@code historyShift}, and {@code historyGeneration}. */
    public static final class Result {
        public static final Result EMPTY = new Result(null, "", new Match[0], 0L, 0L);

        public final TerminalBuffer buffer;
        public final String query;
        public final Match[] matches;
        public final long historyShift;
        public final long historyGeneration;

        public Result(TerminalBuffer buffer, String query, Match[] matches, long historyShift, long historyGeneration) {
            this.buffer = buffer;
            this.query = query;
            this.matches = matches;
            this.historyShift = historyShift;
            this.historyGeneration = historyGeneration;
        }

        public boolean isEmpty() {
            return matches.length == 0;
        }
    }

    public static Result search(TerminalBuffer buffer, String rawQuery) {
        if (buffer == null || rawQuery == null || rawQuery.isEmpty()) {
            return buffer == null
                ? Result.EMPTY
                : new Result(buffer, "", new Match[0], buffer.getHistoryShift(), buffer.getHistoryGeneration());
        }
        String needle = foldString(rawQuery);
        if (needle.isEmpty()) {
            return new Result(buffer, rawQuery, new Match[0], buffer.getHistoryShift(), buffer.getHistoryGeneration());
        }

        final int topRow = -buffer.getActiveTranscriptRows();
        final int bottomRow = buffer.mScreenRows - 1;
        final int cols = buffer.mColumns;

        StringBuilder folded = new StringBuilder(Math.max(128, cols * 2));
        int[] mapRow = new int[Math.max(128, cols * 2)];
        int[] mapStartCol = new int[mapRow.length];
        int[] mapEndCol = new int[mapRow.length];

        int[] clusterStartIdx = new int[cols];
        int[] clusterEndIdx = new int[cols];
        int[] clusterStartCol = new int[cols];
        int[] clusterEndCol = new int[cols];

        ArrayList<Match> matches = new ArrayList<>();
        ArrayList<Span> spanScratch = new ArrayList<>(4);

        int r = topRow;
        while (r <= bottomRow) {
            folded.setLength(0);
            int mappedLen = 0;

            while (r <= bottomRow) {
                TerminalRow rowObj = buffer.mLines[buffer.externalToInternalRow(r)];
                boolean wrapped = rowObj != null && rowObj.mLineWrap && r < bottomRow;
                if (rowObj != null) {
                    char[] text = rowObj.mText;
                    int used = rowObj.getSpaceUsed();
                    int maxCol = (wrapped && rowObj.mWideCharSkippedLastCol) ? Math.max(0, cols - 1) : cols;

                    int clusterCount = 0;
                    int col = 0;
                    int idx = 0;
                    while (col < maxCol && idx < used && clusterCount < cols) {
                        int cp = Character.codePointAt(text, idx, used);
                        int w = Math.max(1, WcWidth.width(cp));
                        int next = idx + Character.charCount(cp);
                        while (next < used && WcWidth.width(text, next) <= 0) {
                            next += Character.charCount(Character.codePointAt(text, next, used));
                        }
                        int endCol = Math.min(cols, col + w);
                        clusterStartIdx[clusterCount] = idx;
                        clusterEndIdx[clusterCount] = next;
                        clusterStartCol[clusterCount] = col;
                        clusterEndCol[clusterCount] = endCol;
                        clusterCount++;
                        col += w;
                        idx = next;
                    }

                    int effectiveClusters = clusterCount;
                    if (!wrapped) {
                        while (effectiveClusters > 0) {
                            int s = clusterStartIdx[effectiveClusters - 1];
                            int e = clusterEndIdx[effectiveClusters - 1];
                            if (e - s == 1 && text[s] == ' ') {
                                effectiveClusters--;
                            } else {
                                break;
                            }
                        }
                    }

                    for (int c = 0; c < effectiveClusters; c++) {
                        int s = clusterStartIdx[c];
                        int e = clusterEndIdx[c];
                        int cStart = clusterStartCol[c];
                        int cEnd = clusterEndCol[c];
                        int len = e - s;
                        int singleFolded = (len == 1) ? trySingleCharFold(text[s]) : -1;
                        if (singleFolded >= 0) {
                            if (mappedLen >= mapRow.length) {
                                int newCap = mapRow.length * 2;
                                mapRow = Arrays.copyOf(mapRow, newCap);
                                mapStartCol = Arrays.copyOf(mapStartCol, newCap);
                                mapEndCol = Arrays.copyOf(mapEndCol, newCap);
                            }
                            folded.append((char) singleFolded);
                            mapRow[mappedLen] = r;
                            mapStartCol[mappedLen] = cStart;
                            mapEndCol[mappedLen] = cEnd;
                            mappedLen++;
                        } else {
                            String clusterFolded = foldChars(text, s, len);
                            int fLen = clusterFolded.length();
                            if (mappedLen + fLen > mapRow.length) {
                                int newCap = Math.max(mapRow.length * 2, mappedLen + fLen);
                                mapRow = Arrays.copyOf(mapRow, newCap);
                                mapStartCol = Arrays.copyOf(mapStartCol, newCap);
                                mapEndCol = Arrays.copyOf(mapEndCol, newCap);
                            }
                            for (int k = 0; k < fLen; k++) {
                                folded.append(clusterFolded.charAt(k));
                                mapRow[mappedLen] = r;
                                mapStartCol[mappedLen] = cStart;
                                mapEndCol[mappedLen] = cEnd;
                                mappedLen++;
                            }
                        }
                    }
                }
                r++;
                if (!wrapped || mappedLen >= MAX_LOGICAL_LINE_CHARS) {
                    break;
                }
            }

            if (mappedLen >= needle.length()) {
                int from = 0;
                int nLen = needle.length();
                while (from <= mappedLen - nLen) {
                    int hit = indexOf(folded, mappedLen, needle, from);
                    if (hit < 0) break;
                    int hitEnd = hit + nLen;
                    spanScratch.clear();
                    int curRow = mapRow[hit];
                    int sCol = mapStartCol[hit];
                    int eCol = mapEndCol[hit];
                    for (int k = hit + 1; k < hitEnd; k++) {
                        int kr = mapRow[k];
                        if (kr == curRow) {
                            if (mapStartCol[k] < sCol) sCol = mapStartCol[k];
                            if (mapEndCol[k] > eCol) eCol = mapEndCol[k];
                        } else {
                            spanScratch.add(new Span(curRow, sCol, eCol));
                            curRow = kr;
                            sCol = mapStartCol[k];
                            eCol = mapEndCol[k];
                        }
                    }
                    spanScratch.add(new Span(curRow, sCol, eCol));
                    matches.add(new Match(spanScratch.toArray(new Span[0])));
                    from = hitEnd;
                }
            }
        }

        return new Result(
            buffer,
            rawQuery,
            matches.toArray(new Match[0]),
            buffer.getHistoryShift(),
            buffer.getHistoryGeneration()
        );
    }

    private static int indexOf(StringBuilder haystack, int haystackLen, String needle, int fromIndex) {
        final int nLen = needle.length();
        final char first = needle.charAt(0);
        final int max = haystackLen - nLen;
        for (int i = fromIndex; i <= max; i++) {
            if (haystack.charAt(i) != first) continue;
            int j = 1;
            while (j < nLen && haystack.charAt(i + j) == needle.charAt(j)) {
                j++;
            }
            if (j == nLen) return i;
        }
        return -1;
    }

    /**
     * Zero-allocation single-char case fold for BMP characters whose {@link Locale#ROOT} lowercase
     * representation is a single BMP char (covering ASCII, CJK, box-drawing, Cyrillic, etc.).
     * Returns {@code -1} for characters like {@code 'İ'} ({@code U+0130} -> {@code "i\u0307"}) that
     * expand under {@link String#toLowerCase(Locale)}.
     */
    private static int trySingleCharFold(char ch) {
        if (ch < 128) {
            return (ch >= 'A' && ch <= 'Z') ? (ch + 32) : ch;
        }
        if (ch == '\u0130') {
            return -1;
        }
        if (ch == '\u03A3' || ch == '\u03C2') {
            return '\u03C3';
        }
        int lowerCp = Character.toLowerCase((int) ch);
        return lowerCp < Character.MIN_SUPPLEMENTARY_CODE_POINT ? lowerCp : -1;
    }

    private static String normalizeFoldedGreekSigma(String lowered) {
        if (lowered.indexOf('\u03C2') < 0) return lowered;
        return lowered.replace('\u03C2', '\u03C3');
    }

    private static String foldString(String s) {
        boolean allAscii = true;
        for (int i = 0, n = s.length(); i < n; i++) {
            if (s.charAt(i) >= 128) {
                allAscii = false;
                break;
            }
        }
        if (allAscii) {
            StringBuilder sb = null;
            for (int i = 0, n = s.length(); i < n; i++) {
                char c = s.charAt(i);
                if (c >= 'A' && c <= 'Z') {
                    if (sb == null) {
                        sb = new StringBuilder(n);
                        sb.append(s, 0, i);
                    }
                    sb.append((char) (c + 32));
                } else if (sb != null) {
                    sb.append(c);
                }
            }
            return sb == null ? s : sb.toString();
        }
        return normalizeFoldedGreekSigma(s.toLowerCase(Locale.ROOT));
    }

    private static String foldChars(char[] text, int offset, int count) {
        return normalizeFoldedGreekSigma(new String(text, offset, count).toLowerCase(Locale.ROOT));
    }
}
