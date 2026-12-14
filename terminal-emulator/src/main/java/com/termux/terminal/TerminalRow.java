package com.termux.terminal;

import java.util.Arrays;

/**
 * A row in a terminal, composed of a fixed number of cells.
 * <p>
 * The text in the row is stored in a char[] array, {@link #mText}, for quick access during rendering.
 */
public final class TerminalRow {

    private static final float SPARE_CAPACITY_FACTOR = 1.5f;

    /**
     * Max combining characters that can exist in a column, that are separate from the base character
     * itself. Any additional combining characters will be ignored and not added to the column.
     *
     * There does not seem to be limit in unicode standard for max number of combination characters
     * that can be combined but such characters are primarily under 10.
     *
     * "Section 3.6 Combination" of unicode standard contains combining characters info.
     * - https://www.unicode.org/versions/Unicode15.0.0/ch03.pdf
     * - https://en.wikipedia.org/wiki/Combining_character#Unicode_ranges
     * - https://stackoverflow.com/questions/71237212/what-is-the-maximum-number-of-unicode-combined-characters-that-may-be-needed-to
     *
     * UAX15-D3 Stream-Safe Text Format limits to max 30 combining characters.
     * > The value of 30 is chosen to be significantly beyond what is required for any linguistic or technical usage.
     * > While it would have been feasible to chose a smaller number, this value provides a very wide margin,
     * > yet is well within the buffer size limits of practical implementations.
     * - https://unicode.org/reports/tr15/#Stream_Safe_Text_Format
     * - https://stackoverflow.com/a/11983435/14686958
     *
     * We choose the value 15 because it should be enough for terminal based applications and keep
     * the memory usage low for a terminal row, won't affect performance or cause terminal to
     * lag or hang, and will keep malicious applications from causing harm. The value can be
     * increased if ever needed for legitimate applications.
     */
    private static final int MAX_COMBINING_CHARACTERS_PER_COLUMN = 15;

    /** The number of columns in this terminal row. */
    private final int mColumns;
    /** The text filling this terminal row. */
    public char[] mText;
    /** The number of java chars used in {@link #mText}. */
    private short mSpaceUsed;
    /** If this row has been line wrapped due to text output at the end of line. */
    boolean mLineWrap;
    /** If line wrap occurred because a width-2 character could not fit in the single last column. */
    boolean mWideCharSkippedLastCol;
    /** Left and right margin columns at which DECLRMM horizontal-margin autowrap occurred on this row, or -1. */
    int mMarginWrapLeftCol = -1;
    int mMarginWrapRightCol = -1;
    /** True iff DECLRMM horizontal-margin autowrap skipped an unwritten trailing blank at {@code mMarginWrapRightCol - 1}. */
    boolean mMarginWrapSkippedLastCol;
    /** The style bits of each cell in the row. See {@link TextStyle}. */
    final long[] mStyle;
    /** If this row might contain chars with width != 1, used for deactivating fast path */
    boolean mHasNonOneWidthOrSurrogateChars;

    /** Construct a blank row (containing only whitespace, ' ') with a specified style. */
    public TerminalRow(int columns, long style) {
        mColumns = columns;
        mText = new char[(int) (SPARE_CAPACITY_FACTOR * columns)];
        mStyle = new long[columns];
        clear(style);
    }

    /** Copy the entire row contents, per-column styles, and wrap metadata directly without setChar re-interpretation. */
    public void copyFrom(TerminalRow source) {
        if (this == source) return;
        if (mColumns != source.mColumns) {
            throw new IllegalArgumentException(
                "TerminalRow.copyFrom(): mColumns=" + mColumns + ", source.mColumns=" + source.mColumns);
        }
        int used = source.mSpaceUsed;
        if (mText.length < used) {
            mText = new char[Math.max(source.mText.length, used)];
        }
        System.arraycopy(source.mText, 0, mText, 0, used);
        mSpaceUsed = source.mSpaceUsed;
        System.arraycopy(source.mStyle, 0, mStyle, 0, mColumns);
        mHasNonOneWidthOrSurrogateChars = source.mHasNonOneWidthOrSurrogateChars;
        mLineWrap = source.mLineWrap;
        mWideCharSkippedLastCol = source.mWideCharSkippedLastCol;
        mMarginWrapLeftCol = source.mMarginWrapLeftCol;
        mMarginWrapRightCol = source.mMarginWrapRightCol;
        mMarginWrapSkippedLastCol = source.mMarginWrapSkippedLastCol;
    }

    /** True iff {@code col} is a standalone width-1 ASCII space with no combining characters. */
    public boolean isColSingleBlank(int col) {
        if (col < 0 || col >= mColumns) return false;
        if (!mHasNonOneWidthOrSurrogateChars) {
            return mText[col] == ' ';
        }
        if (col > 0 && wideDisplayCharacterStartingAt(col - 1)) return false;
        if (wideDisplayCharacterStartingAt(col)) return false;
        int start = findStartOfColumn(col);
        int end = (col + 1 < mColumns) ? findStartOfColumn(col + 1) : getSpaceUsed();
        return end - start == 1 && mText[start] == ' ';
    }

    /** True iff the last column is a standalone width-1 ASCII space with no combining characters. */
    public boolean isLastColSingleBlank() {
        return isColSingleBlank(mColumns - 1);
    }

    /** NOTE: The sourceX2 is exclusive. */
    public void copyInterval(TerminalRow line, int sourceX1, int sourceX2, int destinationX) {
        if (sourceX1 >= sourceX2) return;
        mHasNonOneWidthOrSurrogateChars |= line.mHasNonOneWidthOrSurrogateChars;
        final int x1 = line.findStartOfColumn(sourceX1);
        final int x2 = line.findStartOfColumn(sourceX2);
        boolean startingFromSecondHalfOfWideChar = (sourceX1 > 0 && line.wideDisplayCharacterStartingAt(sourceX1 - 1));
        boolean endingAtFirstHalfOfWideChar = (sourceX2 < line.mColumns && line.wideDisplayCharacterStartingAt(sourceX2 - 1));
        final long trailingSplitStyle = endingAtFirstHalfOfWideChar ? line.getStyle(sourceX2 - 1) : 0;
        final char[] sourceChars = (this == line) ? Arrays.copyOf(line.mText, line.mText.length) : line.mText;
        final long[] sourceStyles = (this == line) ? Arrays.copyOf(line.mStyle, line.mStyle.length) : line.mStyle;
        int latestNonCombiningWidth = 0;
        boolean skipCombiningForSplitWideChar = false;
        for (int i = x1; i < x2; i++) {
            char sourceChar = sourceChars[i];
            int codePoint = Character.isHighSurrogate(sourceChar) ? Character.toCodePoint(sourceChar, sourceChars[++i]) : sourceChar;
            if (startingFromSecondHalfOfWideChar) {
                // Just treat copying second half of wide char as copying whitespace, skipping its combining marks.
                codePoint = ' ';
                startingFromSecondHalfOfWideChar = false;
                skipCombiningForSplitWideChar = true;
            } else {
                int rawW = WcWidth.width(codePoint);
                if (rawW <= 0 && skipCombiningForSplitWideChar) {
                    continue;
                }
                if (rawW > 0) {
                    skipCombiningForSplitWideChar = false;
                }
            }
            int w = WcWidth.width(codePoint);
            if (w > 0) {
                destinationX += latestNonCombiningWidth;
                sourceX1 += latestNonCombiningWidth;
                latestNonCombiningWidth = w;
            }
            setChar(destinationX, codePoint, sourceStyles[sourceX1]);
            if (w == 2 && destinationX + 1 < mStyle.length && sourceX1 + 1 < sourceStyles.length) {
                mStyle[destinationX + 1] = sourceStyles[sourceX1 + 1];
            }
        }
        if (endingAtFirstHalfOfWideChar) {
            setChar(destinationX + latestNonCombiningWidth, ' ', trailingSplitStyle);
        }
    }

    static final int ERASE_BREAK_PHYSICAL_WRAP = 1;
    static final int ERASE_BREAK_MARGIN_WRAP = 2;

    /**
     * Erases or fills {@code [colStart, colEnd)} in O(mColumns) time, handling wide-glyph splitting,
     * selective protection ({@link TextStyle#CHARACTER_ATTRIBUTE_PROTECTED}), per-column visual
     * attribute preservation ({@code keepVisualAttributes}), and wrap-boundary invalidation.
     *
     * @return bitmask of {@link #ERASE_BREAK_PHYSICAL_WRAP} and {@link #ERASE_BREAK_MARGIN_WRAP}.
     */
    int eraseOrFillRange(
        int colStart,
        int colEnd,
        int fillCodePoint,
        long fillStyle,
        boolean selective,
        boolean keepVisualAttributes
    ) {
        if (mColumns <= 0) return 0;
        int start = Math.max(0, colStart);
        int end = Math.min(mColumns, colEnd);
        if (start >= end) return 0;

        final boolean wasWrapped = mLineWrap;
        final boolean wasDeadLastCol = wasWrapped && mColumns >= 2 && mWideCharSkippedLastCol;
        final int wrapBoundaryCol = wasDeadLastCol ? (mColumns - 2) : (mColumns - 1);
        final boolean hasMarginWrap = mMarginWrapRightCol > 0 && mMarginWrapRightCol > mMarginWrapLeftCol;
        final boolean wasDeadMarginCol = hasMarginWrap
            && (mMarginWrapRightCol - mMarginWrapLeftCol >= 2)
            && mMarginWrapSkippedLastCol;
        final int marginDeadCol = wasDeadMarginCol ? (mMarginWrapRightCol - 1) : -1;
        final int marginBoundaryCol = hasMarginWrap
            ? (wasDeadMarginCol ? (mMarginWrapRightCol - 2) : (mMarginWrapRightCol - 1))
            : -1;
        final int fillWidth = WcWidth.width(fillCodePoint);
        int flags = 0;

        if (fillWidth == 1 && fillCodePoint < Character.MIN_SUPPLEMENTARY_CODE_POINT) {
            final char fillCh = (char) fillCodePoint;
            if (!mHasNonOneWidthOrSurrogateChars) {
                for (int col = start; col < end; col++) {
                    if (selective && ((wasDeadLastCol && col == mColumns - 1) || (wasDeadMarginCol && col == marginDeadCol))) {
                        continue;
                    }
                    if (selective && (TextStyle.decodeEffect(mStyle[col]) & TextStyle.CHARACTER_ATTRIBUTE_PROTECTED) != 0) {
                        continue;
                    }
                    mText[col] = fillCh;
                    if (!keepVisualAttributes) mStyle[col] = fillStyle;
                    if (col == mColumns - 1) mWideCharSkippedLastCol = false;
                    if (wasWrapped && (col == wrapBoundaryCol || (!selective && col == mColumns - 1))) {
                        flags |= ERASE_BREAK_PHYSICAL_WRAP;
                    }
                    if (hasMarginWrap && (col == marginBoundaryCol || (!selective && col == mMarginWrapRightCol - 1))) {
                        flags |= ERASE_BREAK_MARGIN_WRAP;
                    }
                }
            } else {
                char[] dst = new char[mSpaceUsed + mColumns];
                int dstLen = 0;
                boolean stillComplex = false;
                int idx = 0;
                int col = 0;
                while (idx < mSpaceUsed && col < mColumns) {
                    final int glyphCharStart = idx;
                    char first = mText[idx++];
                    int cp = (Character.isHighSurrogate(first) && idx < mSpaceUsed)
                        ? Character.toCodePoint(first, mText[idx++])
                        : first;
                    int w = WcWidth.width(cp);
                    if (w <= 0) {
                        // Defensive: copy stray leading zero-width unit if ever present.
                        if (dstLen + (idx - glyphCharStart) > dst.length) {
                            dst = Arrays.copyOf(dst, dst.length + mColumns);
                        }
                        System.arraycopy(mText, glyphCharStart, dst, dstLen, idx - glyphCharStart);
                        dstLen += (idx - glyphCharStart);
                        stillComplex = true;
                        continue;
                    }
                    while (idx < mSpaceUsed) {
                        char next = mText[idx];
                        if (Character.isHighSurrogate(next) && idx + 1 < mSpaceUsed) {
                            int nextCp = Character.toCodePoint(next, mText[idx + 1]);
                            if (WcWidth.width(nextCp) <= 0) {
                                idx += 2;
                                continue;
                            }
                        } else if (WcWidth.width(next) <= 0) {
                            idx++;
                            continue;
                        }
                        break;
                    }
                    final int glyphCharEnd = idx;
                    final int glyphCharLen = glyphCharEnd - glyphCharStart;
                    final int gStart = col;
                    final int gEnd = Math.min(mColumns, col + w);

                    boolean skipDeadCell = selective
                        && ((wasDeadLastCol && gStart == mColumns - 1) || (wasDeadMarginCol && gStart == marginDeadCol));
                    boolean outsideRange = (gEnd <= start || gStart >= end);
                    boolean glyphProtected = false;
                    if (!skipDeadCell && !outsideRange && selective) {
                        for (int c = gStart; c < gEnd; c++) {
                            if ((TextStyle.decodeEffect(mStyle[c]) & TextStyle.CHARACTER_ATTRIBUTE_PROTECTED) != 0) {
                                glyphProtected = true;
                                break;
                            }
                        }
                    }

                    if (skipDeadCell || outsideRange || glyphProtected) {
                        if (dstLen + glyphCharLen > dst.length) {
                            dst = Arrays.copyOf(dst, dst.length + glyphCharLen + mColumns);
                        }
                        System.arraycopy(mText, glyphCharStart, dst, dstLen, glyphCharLen);
                        dstLen += glyphCharLen;
                        if (w != 1 || glyphCharLen != 1) {
                            stillComplex = true;
                        }
                    } else {
                        if (dstLen + (gEnd - gStart) > dst.length) {
                            dst = Arrays.copyOf(dst, dst.length + mColumns);
                        }
                        for (int c = gStart; c < gEnd; c++) {
                            dst[dstLen++] = (c >= start && c < end) ? fillCh : ' ';
                            if (!keepVisualAttributes) {
                                mStyle[c] = fillStyle;
                            }
                            if (c == mColumns - 1 || (c == mColumns - 2 && w == 2)) {
                                mWideCharSkippedLastCol = false;
                            }
                            if (wasWrapped && (c == wrapBoundaryCol || (!selective && c == mColumns - 1))) {
                                flags |= ERASE_BREAK_PHYSICAL_WRAP;
                            }
                            if (hasMarginWrap && (c == marginBoundaryCol || (!selective && c == mMarginWrapRightCol - 1))) {
                                flags |= ERASE_BREAK_MARGIN_WRAP;
                            }
                        }
                    }
                    col = gEnd;
                }
                while (col < mColumns) {
                    if (dstLen + 1 > dst.length) dst = Arrays.copyOf(dst, dst.length + mColumns);
                    dst[dstLen++] = ' ';
                    col++;
                }
                final int defaultCap = (int) (1.5f * mColumns);
                if (mText.length > 2 * mColumns && dstLen <= defaultCap) {
                    mText = Arrays.copyOf(dst, Math.max(dstLen, defaultCap));
                } else if (dstLen <= mText.length) {
                    System.arraycopy(dst, 0, mText, 0, dstLen);
                } else {
                    mText = Arrays.copyOf(dst, dstLen);
                }
                mSpaceUsed = (short) dstLen;
                mHasNonOneWidthOrSurrogateChars = stillComplex;
            }
        } else {
            // Fallback for non-BMP or non-single-width fill code points.
            long[] savedStyles = keepVisualAttributes ? Arrays.copyOf(mStyle, mColumns) : null;
            for (int col = start; col < end; col++) {
                if (selective && ((wasDeadLastCol && col == mColumns - 1) || (wasDeadMarginCol && col == marginDeadCol))) {
                    continue;
                }
                if (selective && (TextStyle.decodeEffect(mStyle[col]) & TextStyle.CHARACTER_ATTRIBUTE_PROTECTED) != 0) {
                    continue;
                }
                long targetStyle = keepVisualAttributes ? savedStyles[col] : fillStyle;
                setChar(col, fillCodePoint, targetStyle);
                if (wasWrapped && (col == wrapBoundaryCol || (!selective && col == mColumns - 1))) {
                    flags |= ERASE_BREAK_PHYSICAL_WRAP;
                }
                if (hasMarginWrap && (col == marginBoundaryCol || (!selective && col == mMarginWrapRightCol - 1))) {
                    flags |= ERASE_BREAK_MARGIN_WRAP;
                }
            }
            if (savedStyles != null) {
                System.arraycopy(savedStyles, 0, mStyle, 0, mColumns);
            }
        }

        if ((flags & ERASE_BREAK_MARGIN_WRAP) != 0) {
            mMarginWrapLeftCol = -1;
            mMarginWrapRightCol = -1;
            mMarginWrapSkippedLastCol = false;
        }
        return flags;
    }

    public int getSpaceUsed() {
        return mSpaceUsed;
    }

    /** Note that the column may end of second half of wide character. */
    public int findStartOfColumn(int column) {
        if (column <= 0) return 0;
        if (column >= mColumns) return getSpaceUsed();

        int currentColumn = 0;
        int currentCharIndex = 0;
        while (currentCharIndex < mSpaceUsed) {
            int newCharIndex = currentCharIndex;
            char c = mText[newCharIndex++];
            boolean isHigh = Character.isHighSurrogate(c);
            int codePoint = (isHigh && newCharIndex < mSpaceUsed) ? Character.toCodePoint(c, mText[newCharIndex++]) : c;
            int wcwidth = WcWidth.width(codePoint);
            if (wcwidth > 0) {
                currentColumn += wcwidth;
                if (currentColumn == column) {
                    while (newCharIndex < mSpaceUsed) {
                        // Skip combining chars.
                        if (Character.isHighSurrogate(mText[newCharIndex])) {
                            if (newCharIndex + 1 < mSpaceUsed
                                    && WcWidth.width(Character.toCodePoint(mText[newCharIndex], mText[newCharIndex + 1])) <= 0) {
                                newCharIndex += 2;
                            } else {
                                break;
                            }
                        } else if (WcWidth.width(mText[newCharIndex]) <= 0) {
                            newCharIndex++;
                        } else {
                            break;
                        }
                    }
                    return newCharIndex;
                } else if (currentColumn > column) {
                    // Wide column going past end.
                    return currentCharIndex;
                }
            }
            currentCharIndex = newCharIndex;
        }
        return mSpaceUsed;
    }

    boolean wideDisplayCharacterStartingAt(int column) {
        if (!mHasNonOneWidthOrSurrogateChars) return false;
        for (int currentCharIndex = 0, currentColumn = 0; currentCharIndex < mSpaceUsed; ) {
            char c = mText[currentCharIndex++];
            int codePoint = Character.isHighSurrogate(c) ? Character.toCodePoint(c, mText[currentCharIndex++]) : c;
            int wcwidth = WcWidth.width(codePoint);
            if (wcwidth > 0) {
                if (currentColumn == column && wcwidth == 2) return true;
                currentColumn += wcwidth;
                if (currentColumn > column) return false;
            }
        }
        return false;
    }

    public void clear(long style) {
        Arrays.fill(mText, ' ');
        Arrays.fill(mStyle, style);
        mSpaceUsed = (short) mColumns;
        mHasNonOneWidthOrSurrogateChars = false;
        mLineWrap = false;
        mWideCharSkippedLastCol = false;
        mMarginWrapLeftCol = -1;
        mMarginWrapRightCol = -1;
        mMarginWrapSkippedLastCol = false;
    }

    // https://github.com/steven676/Android-Terminal-Emulator/commit/9a47042620bec87617f0b4f5d50568535668fe26
    public void setChar(int columnToSet, int codePoint, long style) {
        if (columnToSet  < 0 || columnToSet >= mStyle.length)
            throw new IllegalArgumentException("TerminalRow.setChar(): columnToSet=" + columnToSet + ", codePoint=" + codePoint + ", style=" + style);

        final int newCodePointDisplayWidth = WcWidth.width(codePoint);
        if (columnToSet == mColumns - 1 || (columnToSet == mColumns - 2 && newCodePointDisplayWidth == 2)) {
            mWideCharSkippedLastCol = false;
        }
        if (mMarginWrapRightCol > 0 && newCodePointDisplayWidth > 0) {
            int marginBoundary = (mMarginWrapSkippedLastCol && mMarginWrapRightCol - mMarginWrapLeftCol >= 2)
                ? (mMarginWrapRightCol - 2)
                : (mMarginWrapRightCol - 1);
            if ((columnToSet <= marginBoundary && columnToSet + newCodePointDisplayWidth > marginBoundary)
                || (columnToSet <= mMarginWrapRightCol - 1 && columnToSet + newCodePointDisplayWidth >= mMarginWrapRightCol)) {
                mMarginWrapLeftCol = -1;
                mMarginWrapRightCol = -1;
                mMarginWrapSkippedLastCol = false;
            }
        }
        if (newCodePointDisplayWidth > 0) {
            mStyle[columnToSet] = style;
            if (newCodePointDisplayWidth == 2 && columnToSet + 1 < mStyle.length) {
                mStyle[columnToSet + 1] = style;
            }
        }

        // Fast path when we don't have any chars with width != 1
        if (!mHasNonOneWidthOrSurrogateChars) {
            if (codePoint >= Character.MIN_SUPPLEMENTARY_CODE_POINT || newCodePointDisplayWidth != 1) {
                mHasNonOneWidthOrSurrogateChars = true;
            } else {
                mText[columnToSet] = (char) codePoint;
                return;
            }
        }

        final boolean newIsCombining = newCodePointDisplayWidth <= 0;

        boolean wasExtraColForWideChar = (columnToSet > 0) && wideDisplayCharacterStartingAt(columnToSet - 1);

        if (newIsCombining) {
            // When standing at second half of wide character and inserting combining:
            if (wasExtraColForWideChar) columnToSet--;
        } else {
            // Check if we are overwriting the second half of a wide character starting at the previous column:
            if (wasExtraColForWideChar) setChar(columnToSet - 1, ' ', style);
            // Check if we are overwriting the first half of a wide character starting at the next column:
            boolean overwritingWideCharInNextColumn = newCodePointDisplayWidth == 2 && wideDisplayCharacterStartingAt(columnToSet + 1);
            if (overwritingWideCharInNextColumn) setChar(columnToSet + 1, ' ', style);
        }

        char[] text = mText;
        final int oldStartOfColumnIndex = findStartOfColumn(columnToSet);
        final int oldCodePointDisplayWidth = WcWidth.width(text, oldStartOfColumnIndex);

        // Get the number of elements in the mText array this column uses now
        int oldCharactersUsedForColumn;
        if (columnToSet + oldCodePointDisplayWidth < mColumns) {
            int oldEndOfColumnIndex = findStartOfColumn(columnToSet + oldCodePointDisplayWidth);
            oldCharactersUsedForColumn = oldEndOfColumnIndex - oldStartOfColumnIndex;
        } else {
            // Last character.
            oldCharactersUsedForColumn = mSpaceUsed - oldStartOfColumnIndex;
        }

        // If MAX_COMBINING_CHARACTERS_PER_COLUMN already exist in column, then ignore adding additional combining characters.
        if (newIsCombining) {
            int combiningCharsCount = WcWidth.zeroWidthCharsCount(mText, oldStartOfColumnIndex, oldStartOfColumnIndex + oldCharactersUsedForColumn);
            if (combiningCharsCount >= MAX_COMBINING_CHARACTERS_PER_COLUMN)
                return;
        }

        // Find how many chars this column will need
        int newCharactersUsedForColumn = Character.charCount(codePoint);
        if (newIsCombining) {
            // Combining characters are added to the contents of the column instead of overwriting them, so that they
            // modify the existing contents.
            // FIXME: Unassigned characters also get width=0.
            newCharactersUsedForColumn += oldCharactersUsedForColumn;
        }

        int oldNextColumnIndex = oldStartOfColumnIndex + oldCharactersUsedForColumn;
        int newNextColumnIndex = oldStartOfColumnIndex + newCharactersUsedForColumn;

        final int javaCharDifference = newCharactersUsedForColumn - oldCharactersUsedForColumn;
        if (javaCharDifference > 0) {
            // Shift the rest of the line right.
            int oldCharactersAfterColumn = mSpaceUsed - oldNextColumnIndex;
            if (mSpaceUsed + javaCharDifference > text.length) {
                // We need to grow the array
                char[] newText = new char[text.length + mColumns];
                System.arraycopy(text, 0, newText, 0, oldNextColumnIndex);
                System.arraycopy(text, oldNextColumnIndex, newText, newNextColumnIndex, oldCharactersAfterColumn);
                mText = text = newText;
            } else {
                System.arraycopy(text, oldNextColumnIndex, text, newNextColumnIndex, oldCharactersAfterColumn);
            }
        } else if (javaCharDifference < 0) {
            // Shift the rest of the line left.
            System.arraycopy(text, oldNextColumnIndex, text, newNextColumnIndex, mSpaceUsed - oldNextColumnIndex);
        }
        mSpaceUsed += javaCharDifference;

        // Store char. A combining character is stored at the end of the existing contents so that it modifies them:
        //noinspection ResultOfMethodCallIgnored - since we already now how many java chars is used.
        Character.toChars(codePoint, text, oldStartOfColumnIndex + (newIsCombining ? oldCharactersUsedForColumn : 0));

        if (oldCodePointDisplayWidth == 2 && newCodePointDisplayWidth == 1) {
            // Replace second half of wide char with a space. Which mean that we actually add a ' ' java character.
            if (mSpaceUsed + 1 > text.length) {
                char[] newText = new char[text.length + mColumns];
                System.arraycopy(text, 0, newText, 0, newNextColumnIndex);
                System.arraycopy(text, newNextColumnIndex, newText, newNextColumnIndex + 1, mSpaceUsed - newNextColumnIndex);
                mText = text = newText;
            } else {
                System.arraycopy(text, newNextColumnIndex, text, newNextColumnIndex + 1, mSpaceUsed - newNextColumnIndex);
            }
            text[newNextColumnIndex] = ' ';
            if (columnToSet + 1 < mStyle.length) {
                mStyle[columnToSet + 1] = style;
            }
            if (mMarginWrapRightCol > 0) {
                int marginBoundary = (mMarginWrapSkippedLastCol && mMarginWrapRightCol - mMarginWrapLeftCol >= 2)
                    ? (mMarginWrapRightCol - 2)
                    : (mMarginWrapRightCol - 1);
                if ((columnToSet <= marginBoundary && columnToSet + 2 > marginBoundary)
                    || (columnToSet <= mMarginWrapRightCol - 1 && columnToSet + 2 >= mMarginWrapRightCol)) {
                    mMarginWrapLeftCol = -1;
                    mMarginWrapRightCol = -1;
                    mMarginWrapSkippedLastCol = false;
                }
            }

            ++mSpaceUsed;
        } else if (oldCodePointDisplayWidth == 1 && newCodePointDisplayWidth == 2) {
            if (columnToSet == mColumns - 1) {
                throw new IllegalArgumentException("Cannot put wide character in last column");
            } else if (columnToSet == mColumns - 2) {
                // Truncate the line to the second part of this wide char:
                mSpaceUsed = (short) newNextColumnIndex;
            } else {
                // Overwrite the contents of the next column, removing both its base char and any trailing combining marks.
                // Due to the check earlier in this method we know that we are not overwriting a wide char.
                int newNextNextColumnIndex = newNextColumnIndex + (Character.isHighSurrogate(mText[newNextColumnIndex]) ? 2 : 1);
                while (newNextNextColumnIndex < mSpaceUsed) {
                    char nextCh = mText[newNextNextColumnIndex];
                    if (Character.isHighSurrogate(nextCh) && newNextNextColumnIndex + 1 < mSpaceUsed) {
                        if (WcWidth.width(Character.toCodePoint(nextCh, mText[newNextNextColumnIndex + 1])) <= 0) {
                            newNextNextColumnIndex += 2;
                            continue;
                        }
                    } else if (WcWidth.width(nextCh) <= 0) {
                        newNextNextColumnIndex++;
                        continue;
                    }
                    break;
                }
                int nextLen = newNextNextColumnIndex - newNextColumnIndex;

                // Shift the array leftwards.
                System.arraycopy(text, newNextNextColumnIndex, text, newNextColumnIndex, mSpaceUsed - newNextNextColumnIndex);
                mSpaceUsed -= nextLen;
            }
        }
    }

    boolean isBlank() {
        for (int charIndex = 0, charLen = getSpaceUsed(); charIndex < charLen; charIndex++)
            if (mText[charIndex] != ' ') return false;
        return true;
    }

    public final long getStyle(int column) {
        return mStyle[column];
    }

}
