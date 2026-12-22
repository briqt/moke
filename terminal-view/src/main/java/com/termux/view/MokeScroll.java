package com.termux.view;

/** The temporary scroll mode and the frozen gesture route. */
public final class MokeScroll {
    private MokeScroll() {}

    public static final int MODE_SMART = 0;
    public static final int MODE_WHEEL = 1;
    public static final int MODE_ARROWS = 2;
    public static final int ACTION_ARROWS = 0;
    public static final int ACTION_WHEEL = 1;
    public static final int ACTION_LOCAL = 2;
    public static final int ACTION_NONE = 3;
}
