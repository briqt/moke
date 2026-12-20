package com.termux.view;

/** Pure geometry calculations for clearing the floating find bar without resizing the terminal. */
final class SearchOverlayShift {
    private SearchOverlayShift() {}

    /**
     * Whole-view vertical translation (pixels, >= 0) needed so a focused match in the installed frame
     * clears the floating find bar when the displayed viewport is already at the very top of history.
     *
     * @param searchOpen       whether the find bar is open with an active query
     * @param overlayPx        measured height in pixels covered from the top of the viewport
     * @param viewHeightPx     height of the terminal view in pixels
     * @param lineHeightPx     height of one terminal row in pixels
     * @param gridTopPx        top pixel of the first grid row inside the view
     * @param frameFirstRow    first row carried by the installed frame
     * @param frameRowCount    number of rows carried by the installed frame
     * @param frameFraction    fractional scroll offset of the installed frame
     * @param frameHistoryRows scrollback history depth of the installed frame
     * @param focusRow         first row of the focused match in the frame's coordinates,
     *                         or {@link Integer#MIN_VALUE} when none
     * @return non-negative pixel translationY to apply to the view
     */
    static float translationY(
        boolean searchOpen,
        int overlayPx,
        int viewHeightPx,
        int lineHeightPx,
        int gridTopPx,
        int frameFirstRow,
        int frameRowCount,
        float frameFraction,
        int frameHistoryRows,
        int focusRow
    ) {
        if (!searchOpen || overlayPx <= 0 || viewHeightPx <= 0 || lineHeightPx <= 0 || frameRowCount <= 0) {
            return 0f;
        }
        int history = Math.max(0, frameHistoryRows);
        if (frameFirstRow != -history || frameFraction != 0f) {
            return 0f;
        }
        if (focusRow == Integer.MIN_VALUE
            || focusRow < frameFirstRow
            || focusRow >= frameFirstRow + frameRowCount) {
            return 0f;
        }
        int matchTopPx = gridTopPx + (focusRow - frameFirstRow) * lineHeightPx;
        int occludedPx = overlayPx - matchTopPx;
        if (occludedPx <= 0) {
            return 0f;
        }
        int maxShiftPx = viewHeightPx - lineHeightPx - matchTopPx;
        if (maxShiftPx <= 0) {
            return 0f;
        }
        return (float) Math.min(occludedPx, maxShiftPx);
    }

    /**
     * Target scroll viewport position within {@code [-historyRows, 0]} that places {@code row}
     * in the unobstructed pixel band below {@code overlayPx}, or {@link Double#NaN} when
     * {@code row} is already completely visible there or the viewport is already as close as
     * normal scrolling allows.
     */
    static double revealTarget(
        int row,
        double currentPosition,
        int historyRows,
        int terminalRows,
        int overlayPx,
        int viewHeightPx,
        int lineHeightPx,
        int gridTopPx
    ) {
        if (terminalRows <= 0 || lineHeightPx <= 0) return Double.NaN;
        int history = Math.max(0, historyRows);
        int effectiveHeight = viewHeightPx > 0
            ? Math.max(viewHeightPx, gridTopPx + lineHeightPx)
            : gridTopPx + terminalRows * lineHeightPx;
        int maxRowTopPx = Math.max(gridTopPx, effectiveHeight - lineHeightPx);
        int safeTopPx = Math.min(Math.max(gridTopPx, Math.max(0, overlayPx)), maxRowTopPx);

        double minOffset = (safeTopPx - gridTopPx) / (double) lineHeightPx;
        double maxOffset = Math.min((maxRowTopPx - gridTopPx) / (double) lineHeightPx, terminalRows - 1e-3);
        if (minOffset > maxOffset) minOffset = maxOffset;

        int currentTop = (int) Math.floor(currentPosition);
        boolean hasFrac = currentPosition - currentTop > 1e-6;
        int currentEnd = currentTop + terminalRows + (hasFrac ? 1 : 0);
        double currentOffset = row - currentPosition;
        double eps = 1e-4;
        if (row >= currentTop && row < currentEnd
            && currentOffset >= minOffset - eps && currentOffset <= maxOffset + eps) {
            return Double.NaN;
        }

        int intMin = (int) Math.ceil(minOffset - 1e-6);
        int intMax = Math.min(terminalRows - 1, (int) Math.floor(maxOffset + 1e-6));
        double desiredOffset;
        if (intMin <= intMax) {
            desiredOffset = Math.max(intMin, (intMin + intMax) / 2);
        } else {
            desiredOffset = (minOffset + maxOffset) * 0.5;
        }

        double target = Math.max(-history, Math.min(0.0, row - desiredOffset));
        if (Math.abs(target - currentPosition) <= 1e-6) {
            return Double.NaN;
        }
        return target;
    }
}
