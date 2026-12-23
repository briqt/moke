package com.termux.view;

/** How fast the rows move while a selection handle is held past the first or last one. No Android dependencies. */
public final class EdgeScroll {
    private EdgeScroll() {}

    /** Rows per second just past the edge, and from [reach] pixels past it on. */
    public static final double SLOWEST = 4, FASTEST = 50;

    /**
     * Rows per second for a handle held at pixel [y] over rows shown from [top] to [bottom]: negative towards older
     * rows, zero while it is over the rows.
     */
    public static double speed(float y, float top, float bottom, float reach) {
        float past = y < top ? y - top : y > bottom ? y - bottom : 0;
        if (past == 0 || !(top < bottom) || !(reach > 0)) return 0;
        return Math.copySign(SLOWEST + (FASTEST - SLOWEST) * Math.min(1, Math.abs(past) / reach), past);
    }

    /** The pixels to move after [millis]. A delayed frame does not catch up. */
    public static double pixels(double speed, long millis, double rowHeight) {
        return speed * rowHeight * Math.max(0, Math.min(50, millis)) / 1000.0;
    }
}
