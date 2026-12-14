package com.termux.terminal;

import java.util.Arrays;

/**
 * A circular buffer of {@link TerminalRow}:s which keeps notes about what is visible on a logical screen and the scroll
 * history.
 * <p>
 * See {@link #externalToInternalRow(int)} for how to map from logical screen rows to array indices.
 */
public final class TerminalBuffer {

    TerminalRow[] mLines;
    /** The length of {@link #mLines}. */
    int mTotalRows;
    /** The number of rows and columns visible on the screen. */
    int mScreenRows, mColumns;
    /** The number of rows kept in history. */
    private int mActiveTranscriptRows = 0;
    /** The index in the circular buffer where the visible screen starts. */
    private int mScreenFirstRow = 0;
    /** Cumulative forward movement of the ring origin, even while history is at capacity. */
    private long mHistoryShift;
    /** Invalidates coordinates after clearing, resetting, or resizing the buffer. */
    private long mHistoryGeneration;

    public long getHistoryShift() {
        return mHistoryShift;
    }

    public long getHistoryGeneration() {
        return mHistoryGeneration;
    }

    void invalidateHistory() {
        mHistoryGeneration++;
    }

    /**
     * Create a transcript screen.
     *
     * @param columns    the width of the screen in characters.
     * @param totalRows  the height of the entire text area, in rows of text.
     * @param screenRows the height of just the screen, not including the transcript that holds lines that have scrolled off
     *                   the top of the screen.
     */
    public TerminalBuffer(int columns, int totalRows, int screenRows) {
        mColumns = columns;
        mTotalRows = totalRows;
        mScreenRows = screenRows;
        mLines = new TerminalRow[totalRows];

        blockSet(0, 0, columns, screenRows, ' ', TextStyle.NORMAL);
    }

    public String getTranscriptText() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows).trim();
    }

    public String getTranscriptTextWithoutJoinedLines() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows, false).trim();
    }

    public String getTranscriptTextWithFullLinesJoined() {
        return getSelectedText(0, -getActiveTranscriptRows(), mColumns, mScreenRows, true, true).trim();
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2) {
        return getSelectedText(selX1, selY1, selX2, selY2, true);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines) {
        return getSelectedText(selX1, selY1, selX2, selY2, joinBackLines, false);
    }

    public String getSelectedText(int selX1, int selY1, int selX2, int selY2, boolean joinBackLines, boolean joinFullLines) {
        final StringBuilder builder = new StringBuilder();
        final int columns = mColumns;
        if (columns <= 0 || mScreenRows <= 0) return "";

        if (selY1 < -getActiveTranscriptRows()) selY1 = -getActiveTranscriptRows();
        if (selY2 >= mScreenRows) selY2 = mScreenRows - 1;
        if (selY1 > selY2) return "";

        for (int row = selY1; row <= selY2; row++) {
            TerminalRow lineObject = mLines[externalToInternalRow(row)];
            boolean rowLineWrap = getLineWrap(row);
            int effectiveColumns = (rowLineWrap && lineObject.mWideCharSkippedLastCol)
                ? Math.max(0, columns - 1)
                : columns;
            int x1 = (row == selY1) ? selX1 : 0;
            if (x1 < 0) x1 = 0;
            else if (x1 > effectiveColumns) x1 = effectiveColumns;
            int x2;
            if (row == selY2) {
                x2 = (selX2 < 0) ? 0 : (selX2 >= effectiveColumns ? effectiveColumns : selX2 + 1);
            } else {
                x2 = effectiveColumns;
            }
            int x1Index;
            int x2Index;
            if (x1 < x2) {
                x1Index = lineObject.findStartOfColumn(x1);
                x2Index = (x2 < columns) ? lineObject.findStartOfColumn(x2) : lineObject.getSpaceUsed();
                if (x2 < effectiveColumns && x2Index == lineObject.findStartOfColumn(x2 - 1)) {
                    // Inclusive end column landed on the first half of a wide character.
                    x2Index = lineObject.findStartOfColumn(x2 + 1);
                }
            } else {
                x1Index = x2Index = 0;
            }
            char[] line = lineObject.mText;
            int lastPrintingCharIndex = -1;
            int i;
            if (rowLineWrap && x1 < x2 && x2 == effectiveColumns) {
                // If the line was wrapped, we shouldn't lose trailing space:
                lastPrintingCharIndex = x2Index - 1;
            } else {
                for (i = x1Index; i < x2Index; ++i) {
                    char c = line[i];
                    if (c != ' ') lastPrintingCharIndex = i;
                }
            }

            int len = lastPrintingCharIndex - x1Index + 1;
            if (lastPrintingCharIndex != -1 && len > 0)
                builder.append(line, x1Index, len);

            boolean lineFillsWidth = x1 < x2 && x2 == effectiveColumns && lastPrintingCharIndex == x2Index - 1;
            if ((!joinBackLines || !rowLineWrap) && (!joinFullLines || !lineFillsWidth)
                && row < selY2 && row < mScreenRows - 1) builder.append('\n');
        }
        return builder.toString();
    }

    private boolean rowJoinsNextForWordLookup(int row) {
        if (mColumns <= 0 || row < -getActiveTranscriptRows() || row >= mScreenRows - 1) return false;
        if (getLineWrap(row)) return true;
        TerminalRow r = mLines[externalToInternalRow(row)];
        if (r == null) return false;
        int used = r.getSpaceUsed();
        return used > 0 && r.mText[used - 1] != ' ';
    }

    public String getWordAtLocation(int x, int y) {
        final int minRow = -getActiveTranscriptRows();
        if (x < 0 || x >= mColumns || y < minRow || y >= mScreenRows) return "";
        TerminalRow targetRow = mLines[externalToInternalRow(y)];
        if (targetRow == null) return "";
        int targetEffectiveCols = (getLineWrap(y) && targetRow.mWideCharSkippedLastCol)
            ? Math.max(0, mColumns - 1)
            : mColumns;
        if (x >= targetEffectiveCols) return "";

        // Set y1 and y2 to the lines where the wrapped line starts and ends.
        // I.e. if a line that is wrapped to 3 lines starts at line 4, and this
        // is called with y=5, then y1 would be set to 4 and y2 would be set to 6.
        int y1 = y;
        int y2 = y;
        while (y1 > minRow && rowJoinsNextForWordLookup(y1 - 1)) {
            y1--;
        }
        while (y2 + 1 < mScreenRows && rowJoinsNextForWordLookup(y2)) {
            y2++;
        }

        // Get the text for the whole wrapped line
        String text = getSelectedText(0, y1, mColumns, y2, true, true);
        // Compute exact UTF-16 offset of column x on row y within text
        int textOffset = 0;
        for (int r = y1; r < y; r++) {
            TerminalRow rLine = mLines[externalToInternalRow(r)];
            int rEffectiveCols = (getLineWrap(r) && rLine.mWideCharSkippedLastCol)
                ? Math.max(0, mColumns - 1)
                : mColumns;
            textOffset += (rEffectiveCols < mColumns)
                ? rLine.findStartOfColumn(rEffectiveCols)
                : rLine.getSpaceUsed();
        }
        textOffset += targetRow.findStartOfColumn(x);

        if (textOffset >= text.length()) {
          // The click was to the right of the last word on the line, so
          // there's no word to return
          return "";
        }

        // Set x1 and x2 to the indices of the last space before x and the
        // first space after x in text respectively
        int x1 = text.lastIndexOf(' ', textOffset);
        int x2 = text.indexOf(' ', textOffset);
        if (x2 == -1) {
            x2 = text.length();
        }

        if (x1 == x2) {
          // The click was on a space, so there's no word to return
          return "";
        }
        return text.substring(x1 + 1, x2);
    }

    public int getActiveTranscriptRows() {
        return mActiveTranscriptRows;
    }

    public int getActiveRows() {
        return mActiveTranscriptRows + mScreenRows;
    }

    /**
     * Convert a row value from the public external coordinate system to our internal private coordinate system.
     *
     * <pre>
     * - External coordinate system: -mActiveTranscriptRows to mScreenRows-1, with the screen being 0..mScreenRows-1.
     * - Internal coordinate system: the mScreenRows lines starting at mScreenFirstRow comprise the screen, while the
     *   mActiveTranscriptRows lines ending at mScreenFirstRow-1 form the transcript (as a circular buffer).
     *
     * External ↔ Internal:
     *
     * [ ...                            ]     [ ...                                     ]
     * [ -mActiveTranscriptRows         ]     [ mScreenFirstRow - mActiveTranscriptRows ]
     * [ ...                            ]     [ ...                                     ]
     * [ 0 (visible screen starts here) ]  ↔  [ mScreenFirstRow                         ]
     * [ ...                            ]     [ ...                                     ]
     * [ mScreenRows-1                  ]     [ mScreenFirstRow + mScreenRows-1         ]
     * </pre>
     *
     * @param externalRow a row in the external coordinate system.
     * @return The row corresponding to the input argument in the private coordinate system.
     */
    public int externalToInternalRow(int externalRow) {
        if (externalRow < -mActiveTranscriptRows || externalRow > mScreenRows)
            throw new IllegalArgumentException("extRow=" + externalRow + ", mScreenRows=" + mScreenRows + ", mActiveTranscriptRows=" + mActiveTranscriptRows);
        final int internalRow = mScreenFirstRow + externalRow;
        return (internalRow < 0) ? (mTotalRows + internalRow) : (internalRow % mTotalRows);
    }

    public void setLineWrap(int row) {
        TerminalRow r = mLines[externalToInternalRow(row)];
        r.mLineWrap = true;
        r.mWideCharSkippedLastCol = false;
    }

    public void markWideCharSkippedLastCol(int row) {
        mLines[externalToInternalRow(row)].mWideCharSkippedLastCol = true;
    }

    public boolean getLineWrap(int row) {
        return mLines[externalToInternalRow(row)].mLineWrap;
    }

    public void clearLineWrap(int row) {
        TerminalRow r = mLines[externalToInternalRow(row)];
        r.mLineWrap = false;
        r.mWideCharSkippedLastCol = false;
    }

    public void setMarginWrap(int row, int leftMargin, int rightMargin, boolean skippedLastCol) {
        TerminalRow r = allocateFullLineIfNecessary(externalToInternalRow(row));
        r.mMarginWrapLeftCol = leftMargin;
        r.mMarginWrapRightCol = rightMargin;
        r.mMarginWrapSkippedLastCol = skippedLastCol;
    }

    public void clearMarginWrap(int row) {
        TerminalRow r = mLines[externalToInternalRow(row)];
        if (r != null) {
            r.mMarginWrapLeftCol = -1;
            r.mMarginWrapRightCol = -1;
            r.mMarginWrapSkippedLastCol = false;
        }
    }

    public void clearAllMarginWraps() {
        for (TerminalRow r : mLines) {
            if (r != null) {
                r.mMarginWrapLeftCol = -1;
                r.mMarginWrapRightCol = -1;
                r.mMarginWrapSkippedLastCol = false;
            }
        }
    }

    public boolean hasMarginWrap(int row, int leftMargin, int rightMargin) {
        if (rightMargin <= leftMargin || rightMargin <= 0) return false;
        TerminalRow r = mLines[externalToInternalRow(row)];
        return r != null && r.mMarginWrapLeftCol == leftMargin && r.mMarginWrapRightCol == rightMargin;
    }

    /**
     * Copies a horizontal-margin column slice {@code [leftMargin, rightMargin)} vertically from
     * {@code sy..sy+h-1} to {@code dy..dy+h-1} in overlap-safe row order, preserving intra-region
     * horizontal-margin autowrap flags that {@link TerminalRow#setChar} would otherwise clear.
     */
    public void copyMarginRegion(int leftMargin, int rightMargin, int sy, int h, int dy) {
        if (h <= 0 || leftMargin >= rightMargin) return;
        if (leftMargin < 0 || rightMargin > mColumns || sy < 0 || sy + h > mScreenRows || dy < 0 || dy + h > mScreenRows) {
            throw new IllegalArgumentException();
        }
        if (sy == dy) return;
        boolean copyingUp = sy > dy;
        for (int i = 0; i < h; i++) {
            int offset = copyingUp ? i : (h - 1 - i);
            int srcRow = sy + offset;
            int dstRow = dy + offset;
            TerminalRow source = allocateFullLineIfNecessary(externalToInternalRow(srcRow));
            boolean wrapped = hasMarginWrap(srcRow, leftMargin, rightMargin);
            boolean skipped = wrapped && source.mMarginWrapSkippedLastCol;
            TerminalRow dest = allocateFullLineIfNecessary(externalToInternalRow(dstRow));
            if (dest.mLineWrap) {
                int destWrapBoundary = (mColumns >= 2 && dest.mWideCharSkippedLastCol) ? (mColumns - 2) : (mColumns - 1);
                int actualDestStart = (leftMargin > 0 && dest.wideDisplayCharacterStartingAt(leftMargin - 1))
                    ? (leftMargin - 1)
                    : leftMargin;
                int actualDestEnd = (rightMargin < mColumns && rightMargin > 0 && dest.wideDisplayCharacterStartingAt(rightMargin - 1))
                    ? (rightMargin + 1)
                    : rightMargin;
                if ((actualDestStart <= destWrapBoundary && destWrapBoundary < actualDestEnd) || actualDestEnd == mColumns) {
                    clearLineWrap(dstRow);
                }
            }
            dest.copyInterval(source, leftMargin, rightMargin, leftMargin);
            if (wrapped) {
                dest.mMarginWrapLeftCol = leftMargin;
                dest.mMarginWrapRightCol = rightMargin;
                dest.mMarginWrapSkippedLastCol = skipped;
            } else {
                dest.mMarginWrapLeftCol = -1;
                dest.mMarginWrapRightCol = -1;
                dest.mMarginWrapSkippedLastCol = false;
            }
        }
    }

    public void eraseOrFillRowRange(
        int row,
        int colStart,
        int colEnd,
        int fillCodePoint,
        long fillStyle,
        boolean selective,
        boolean keepVisualAttributes
    ) {
        if (row < 0 || row >= mScreenRows || mColumns <= 0) return;
        TerminalRow r = allocateFullLineIfNecessary(externalToInternalRow(row));
        int flags = r.eraseOrFillRange(colStart, colEnd, fillCodePoint, fillStyle, selective, keepVisualAttributes);
        if ((flags & TerminalRow.ERASE_BREAK_PHYSICAL_WRAP) != 0) {
            clearLineWrap(row);
        }
    }

    public boolean hasWideCharSkippedLastCol(int row) {
        TerminalRow r = mLines[externalToInternalRow(row)];
        return r != null && r.mLineWrap && r.mWideCharSkippedLastCol;
    }

    public boolean isColSingleBlank(int row, int col) {
        TerminalRow r = mLines[externalToInternalRow(row)];
        return r == null ? (col >= 0 && col < mColumns) : r.isColSingleBlank(col);
    }

    public boolean isLastColSingleBlank(int row) {
        TerminalRow r = mLines[externalToInternalRow(row)];
        return r == null || r.isLastColSingleBlank();
    }

    /** Resize, mapping the {column, row} cursor through any reflow. */
    public void resize(int newColumns, int newRows, int newTotalRows, int[] cursor, long currentStyle, boolean altScreen) {
        resize(newColumns, newRows, newTotalRows, cursor, currentStyle, altScreen, null);
    }

    /**
     * Also map an optional {column, row} cell, including history and blank cells. A lost cell becomes {-1, -1}.
     * Only existing cells are copied: an anchor cannot keep content that falls outside the new history capacity.
     */
    public void resize(int newColumns, int newRows, int newTotalRows, int[] cursor, long currentStyle, boolean altScreen,
                       int[] anchor) {
        if (anchor != null && (anchor[0] < 0 || anchor[0] >= mColumns
            || anchor[1] < -mActiveTranscriptRows || anchor[1] >= mScreenRows)) anchor[0] = anchor[1] = -1;
        boolean hasAnchor = anchor != null && anchor[0] >= 0;
        if (newColumns != mColumns || newRows != mScreenRows || newTotalRows != mTotalRows) invalidateHistory();

        if (newColumns == mColumns && newRows <= mTotalRows) {
            // Fast resize where just the rows changed.
            int shiftDownOfTopRow = mScreenRows - newRows;
            if (shiftDownOfTopRow > 0 && shiftDownOfTopRow < mScreenRows) {
                // Keep blank rows containing the cursor or anchor, just like nonblank rows.
                for (int i = mScreenRows - 1; i > 0; i--) {
                    if (cursor[1] >= i || (hasAnchor && anchor[1] >= i)) break;
                    int r = externalToInternalRow(i);
                    if (mLines[r] == null || mLines[r].isBlank()) {
                        if (--shiftDownOfTopRow == 0) break;
                    }
                }
            } else if (shiftDownOfTopRow < 0) {
                // Only move screen up if there is transcript to show.
                int actualShift = Math.max(shiftDownOfTopRow, -mActiveTranscriptRows);
                if (shiftDownOfTopRow != actualShift) {
                    for (int i = 0; i < actualShift - shiftDownOfTopRow; i++)
                        allocateFullLineIfNecessary((mScreenFirstRow + mScreenRows + i) % mTotalRows).clear(currentStyle);
                    shiftDownOfTopRow = actualShift;
                }
            }
            mScreenFirstRow = (mScreenFirstRow + shiftDownOfTopRow + mTotalRows) % mTotalRows;
            if (shiftDownOfTopRow > 0) mHistoryShift += shiftDownOfTopRow;
            mActiveTranscriptRows = altScreen ? 0 : Math.min(newTotalRows - newRows,
                Math.max(0, mActiveTranscriptRows + shiftDownOfTopRow));
            if (newTotalRows != mTotalRows) {
                // Alternate-screen height changes also resize its ring. Preserve the retained rows in logical order.
                TerminalRow[] newLines = new TerminalRow[newTotalRows];
                for (int row = -mActiveTranscriptRows; row < newRows; row++)
                    newLines[row + mActiveTranscriptRows] = mLines[(mScreenFirstRow + row + mTotalRows) % mTotalRows];
                mLines = newLines;
                mScreenFirstRow = mActiveTranscriptRows;
            }
            mTotalRows = newTotalRows;
            cursor[1] -= shiftDownOfTopRow;
            if (hasAnchor) anchor[1] -= shiftDownOfTopRow;
            mScreenRows = newRows;
        } else {
            TerminalRow[] oldLines = mLines;
            mLines = new TerminalRow[newTotalRows];
            for (int i = 0; i < newTotalRows; i++) mLines[i] = new TerminalRow(newColumns, currentStyle);

            final int oldActiveTranscriptRows = mActiveTranscriptRows;
            final int oldScreenFirstRow = mScreenFirstRow;
            final int oldScreenRows = mScreenRows;
            final int oldTotalRows = mTotalRows;
            final int oldColumns = mColumns;
            mTotalRows = newTotalRows;
            mScreenRows = newRows;
            mActiveTranscriptRows = mScreenFirstRow = 0;
            mColumns = newColumns;

            final int oldCursorRow = cursor[1], oldCursorColumn = cursor[0];
            final int oldAnchorRow = hasAnchor ? anchor[1] : 0, oldAnchorColumn = hasAnchor ? anchor[0] : -1;
            int newCursorColumn = -1, newAnchorColumn = -1;
            long newCursorRow = -1, newAnchorRow = -1;
            final long shiftBeforeReflow = mHistoryShift;
            int currentOutputExternalRow = 0, currentOutputExternalColumn = 0;
            int skippedBlankLines = 0;
            boolean previousLineWrapped = false;

            for (int externalOldRow = -oldActiveTranscriptRows; externalOldRow < oldScreenRows; externalOldRow++) {
                int internalOldRow = (oldScreenFirstRow + externalOldRow + oldTotalRows) % oldTotalRows;
                TerminalRow oldLine = oldLines[internalOldRow];
                boolean cursorAtThisRow = externalOldRow == oldCursorRow;
                boolean anchorAtThisRow = hasAnchor && externalOldRow == oldAnchorRow;
                boolean continuesWrappedLine = previousLineWrapped;
                previousLineWrapped = oldLine != null && oldLine.mLineWrap;
                if (oldLine == null || (oldLine.isBlank() && !cursorAtThisRow && !anchorAtThisRow
                    && !continuesWrappedLine && !oldLine.mLineWrap)) {
                    skippedBlankLines++;
                    continue;
                }
                // Preserve interior blank rows; discard only unneeded trailing blank rows.
                for (int i = 0; i < skippedBlankLines; i++) {
                    if (currentOutputExternalRow == mScreenRows - 1) scrollDownOneLine(0, mScreenRows, currentStyle);
                    else currentOutputExternalRow++;
                    currentOutputExternalColumn = 0;
                }
                skippedBlankLines = 0;

                int lastNonSpaceIndex = 0;
                for (int i = 0; i < oldLine.getSpaceUsed(); i++)
                    if (oldLine.mText[i] != ' ') lastNonSpaceIndex = i + 1;
                int requiredColumn = Math.max(cursorAtThisRow ? oldCursorColumn : -1, anchorAtThisRow ? oldAnchorColumn : -1);
                int currentOldCol = 0;
                long styleAtCol = 0;
                for (int i = 0; i < oldLine.getSpaceUsed(); i++) {
                    char c = oldLine.mText[i];
                    int codePoint = Character.isHighSurrogate(c) ? Character.toCodePoint(c, oldLine.mText[++i]) : c;
                    int displayWidth = WcWidth.width(codePoint);
                    // Skip the unwritten trailing cell left when a width-2 glyph wrapped at oldColumns - 1.
                    if (displayWidth > 0 && oldLine.mLineWrap && oldLine.mWideCharSkippedLastCol && currentOldCol >= oldColumns - 1) {
                        long outputRow = currentOutputExternalRow + mHistoryShift - shiftBeforeReflow;
                        if (cursorAtThisRow && oldCursorColumn >= currentOldCol) {
                            newCursorColumn = currentOutputExternalColumn;
                            newCursorRow = outputRow;
                        }
                        if (anchorAtThisRow && oldAnchorColumn >= currentOldCol) {
                            newAnchorColumn = currentOutputExternalColumn;
                            newAnchorRow = outputRow;
                        }
                        break;
                    }
                    // Retain trailing blanks through marked cells and all combining chars of the last copied cell.
                    if (displayWidth > 0 && !oldLine.mLineWrap && i >= lastNonSpaceIndex
                        && currentOldCol > requiredColumn) break;
                    if (displayWidth > 0) styleAtCol = oldLine.getStyle(currentOldCol);

                    if (currentOutputExternalColumn + displayWidth > mColumns) {
                        setLineWrap(currentOutputExternalRow);
                        if (currentOutputExternalColumn < mColumns) {
                            markWideCharSkippedLastCol(currentOutputExternalRow);
                        }
                        if (currentOutputExternalRow == mScreenRows - 1) scrollDownOneLine(0, mScreenRows, currentStyle);
                        else currentOutputExternalRow++;
                        currentOutputExternalColumn = 0;
                    }
                    int offsetDueToCombiningChar = displayWidth <= 0 && currentOutputExternalColumn > 0 ? 1 : 0;
                    setChar(currentOutputExternalColumn - offsetDueToCombiningChar, currentOutputExternalRow, codePoint, styleAtCol);

                    if (displayWidth > 0) {
                        long outputRow = currentOutputExternalRow + mHistoryShift - shiftBeforeReflow;
                        if (cursorAtThisRow && oldCursorColumn >= currentOldCol && oldCursorColumn < currentOldCol + displayWidth) {
                            newCursorColumn = currentOutputExternalColumn + oldCursorColumn - currentOldCol;
                            newCursorRow = outputRow;
                        }
                        if (anchorAtThisRow && oldAnchorColumn >= currentOldCol && oldAnchorColumn < currentOldCol + displayWidth) {
                            newAnchorColumn = currentOutputExternalColumn + oldAnchorColumn - currentOldCol;
                            newAnchorRow = outputRow;
                        }
                        currentOldCol += displayWidth;
                        currentOutputExternalColumn += displayWidth;
                    }
                }
                if (externalOldRow != oldScreenRows - 1 && !oldLine.mLineWrap) {
                    if (currentOutputExternalRow == mScreenRows - 1) scrollDownOneLine(0, mScreenRows, currentStyle);
                    else currentOutputExternalRow++;
                    currentOutputExternalColumn = 0;
                }
            }
            long reflowShift = mHistoryShift - shiftBeforeReflow;
            cursor[0] = newCursorColumn;
            cursor[1] = (int) (newCursorRow - reflowShift);
            if (hasAnchor) {
                anchor[0] = newAnchorColumn;
                anchor[1] = (int) (newAnchorRow - reflowShift);
            }
        }

        if (anchor != null && (anchor[0] < 0 || anchor[1] < -mActiveTranscriptRows || anchor[1] >= mScreenRows))
            anchor[0] = anchor[1] = -1;
        if (cursor[0] < 0 || cursor[1] < 0) cursor[0] = cursor[1] = 0;
    }

    /**
     * Block copy lines and associated metadata from one location to another in the circular buffer, taking wraparound
     * into account.
     *
     * @param srcInternal The first line to be copied.
     * @param len         The number of lines to be copied.
     */
    private void blockCopyLinesDown(int srcInternal, int len) {
        if (len == 0) return;
        int totalRows = mTotalRows;

        int start = len - 1;
        // Save away line to be overwritten:
        TerminalRow lineToBeOverWritten = mLines[(srcInternal + start + 1) % totalRows];
        // Do the copy from bottom to top.
        for (int i = start; i >= 0; --i)
            mLines[(srcInternal + i + 1) % totalRows] = mLines[(srcInternal + i) % totalRows];
        // Put back overwritten line, now above the block:
        mLines[(srcInternal) % totalRows] = lineToBeOverWritten;
    }

    /**
     * Scroll the screen down one line. To scroll the whole screen of a 24 line screen, the arguments would be (0, 24).
     *
     * @param topMargin    First line that is scrolled.
     * @param bottomMargin One line after the last line that is scrolled.
     * @param style        the style for the newly exposed line.
     */
    public void scrollDownOneLine(int topMargin, int bottomMargin, long style) {
        if (topMargin > bottomMargin - 1 || topMargin < 0 || bottomMargin > mScreenRows)
            throw new IllegalArgumentException("topMargin=" + topMargin + ", bottomMargin=" + bottomMargin + ", mScreenRows=" + mScreenRows);

        // Copy the fixed topMargin lines one line down so that they remain on screen in same position:
        blockCopyLinesDown(mScreenFirstRow, topMargin);
        // Copy the fixed mScreenRows-bottomMargin lines one line down so that they remain on screen in same
        // position:
        blockCopyLinesDown(externalToInternalRow(bottomMargin), mScreenRows - bottomMargin);

        // Update the screen location in the ring buffer:
        mScreenFirstRow = (mScreenFirstRow + 1) % mTotalRows;
        mHistoryShift++;
        // Note that the history has grown if not already full:
        if (mActiveTranscriptRows < mTotalRows - mScreenRows) mActiveTranscriptRows++;

        // Blank the newly revealed line above the bottom margin:
        int blankRow = externalToInternalRow(bottomMargin - 1);
        if (mLines[blankRow] == null) {
            mLines[blankRow] = new TerminalRow(mColumns, style);
        } else {
            mLines[blankRow].clear(style);
        }
    }

    /**
     * Block copy characters from one position in the screen to another. The two positions can overlap. All characters
     * of the source and destination must be within the bounds of the screen, or else an InvalidParameterException will
     * be thrown.
     *
     * @param sx source X coordinate
     * @param sy source Y coordinate
     * @param w  width
     * @param h  height
     * @param dx destination X coordinate
     * @param dy destination Y coordinate
     */
    public void blockCopy(int sx, int sy, int w, int h, int dx, int dy) {
        if (w == 0) return;
        if (sx < 0 || sx + w > mColumns || sy < 0 || sy + h > mScreenRows || dx < 0 || dx + w > mColumns || dy < 0 || dy + h > mScreenRows)
            throw new IllegalArgumentException();
        boolean copyingUp = sy > dy;
        for (int y = 0; y < h; y++) {
            int y2 = copyingUp ? y : (h - (y + 1));
            TerminalRow sourceRow = allocateFullLineIfNecessary(externalToInternalRow(sy + y2));
            allocateFullLineIfNecessary(externalToInternalRow(dy + y2)).copyInterval(sourceRow, sx, sx + w, dx);
        }
    }

    /** Full-width vertical row move preserving intra-block line-wrap metadata and per-column styles. */
    public void moveRows(int sy, int h, int dy) {
        if (h < 0 || sy < 0 || sy + h > mScreenRows || dy < 0 || dy + h > mScreenRows) {
            throw new IllegalArgumentException(
                "Illegal arguments! moveRows(" + sy + ", " + h + ", " + dy + ", " + mScreenRows + ")");
        }
        if (h == 0 || sy == dy) return;
        boolean copyingUp = sy > dy;
        for (int y = 0; y < h; y++) {
            int y2 = copyingUp ? y : (h - (y + 1));
            TerminalRow sourceRow = allocateFullLineIfNecessary(externalToInternalRow(sy + y2));
            allocateFullLineIfNecessary(externalToInternalRow(dy + y2)).copyFrom(sourceRow);
        }
    }

    /**
     * Block set characters. All characters must be within the bounds of the screen, or else and
     * InvalidParemeterException will be thrown. Typically this is called with a "val" argument of 32 to clear a block
     * of characters.
     */
    public void blockSet(int sx, int sy, int w, int h, int val, long style) {
        if (sx < 0 || sx + w > mColumns || sy < 0 || sy + h > mScreenRows) {
            throw new IllegalArgumentException(
                "Illegal arguments! blockSet(" + sx + ", " + sy + ", " + w + ", " + h + ", " + val + ", " + mColumns + ", " + mScreenRows + ")");
        }
        if (w <= 0 || h <= 0) return;
        for (int y = 0; y < h; y++) {
            eraseOrFillRowRange(sy + y, sx, sx + w, val, style, false, false);
        }
    }

    public TerminalRow allocateFullLineIfNecessary(int row) {
        return (mLines[row] == null) ? (mLines[row] = new TerminalRow(mColumns, 0)) : mLines[row];
    }

    public void setChar(int column, int row, int codePoint, long style) {
        if (row  < 0 || row >= mScreenRows || column < 0 || column >= mColumns)
            throw new IllegalArgumentException("TerminalBuffer.setChar(): row=" + row + ", column=" + column + ", mScreenRows=" + mScreenRows + ", mColumns=" + mColumns);
        row = externalToInternalRow(row);
        allocateFullLineIfNecessary(row).setChar(column, codePoint, style);
    }

    public long getStyleAt(int externalRow, int column) {
        return allocateFullLineIfNecessary(externalToInternalRow(externalRow)).getStyle(column);
    }

    /** Support for http://vt100.net/docs/vt510-rm/DECCARA and http://vt100.net/docs/vt510-rm/DECCARA */
    public void setOrClearEffect(int bits, boolean setOrClear, boolean reverse, boolean rectangular, int leftMargin, int rightMargin, int top, int left,
                                 int bottom, int right) {
        for (int y = top; y < bottom; y++) {
            TerminalRow line = mLines[externalToInternalRow(y)];
            int startOfLine = (rectangular || y == top) ? left : leftMargin;
            int endOfLine = (rectangular || y + 1 == bottom) ? right : rightMargin;
            for (int x = startOfLine; x < endOfLine; x++) {
                long currentStyle = line.getStyle(x);
                int foreColor = TextStyle.decodeForeColor(currentStyle);
                int backColor = TextStyle.decodeBackColor(currentStyle);
                int effect = TextStyle.decodeEffect(currentStyle);
                if (reverse) {
                    // Clear out the bits to reverse and add them back in reversed:
                    effect = (effect & ~bits) | (bits & ~effect);
                } else if (setOrClear) {
                    effect |= bits;
                } else {
                    effect &= ~bits;
                }
                line.mStyle[x] = TextStyle.encode(foreColor, backColor, effect);
            }
        }
    }

    public void clearTranscript() {
        invalidateHistory();
        if (mScreenFirstRow < mActiveTranscriptRows) {
            Arrays.fill(mLines, mTotalRows + mScreenFirstRow - mActiveTranscriptRows, mTotalRows, null);
            Arrays.fill(mLines, 0, mScreenFirstRow, null);
        } else {
            Arrays.fill(mLines, mScreenFirstRow - mActiveTranscriptRows, mScreenFirstRow, null);
        }
        mActiveTranscriptRows = 0;
    }

}
