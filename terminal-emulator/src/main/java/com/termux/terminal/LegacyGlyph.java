package com.termux.terminal;

/** Code point classification for the Java engine only. */
public final class LegacyGlyph {
    private LegacyGlyph() {}

    // Two bits per arm, ordered LEFT, RIGHT, UP, DOWN: absent/light/heavy/double.
    // The connection data follows the Unicode Box Drawings character names. Dashes and
    // arcs keep their arm weights here; diagonals have no axis-aligned arms.
    private static final int[] CONNECTIONS = {
        0x05, 0x0A, 0x50, 0xA0, 0x05, 0x0A, 0x50, 0xA0, // U+2500–U+2507
        0x05, 0x0A, 0x50, 0xA0, 0x44, 0x48, 0x84, 0x88, // U+2508–U+250F
        0x41, 0x42, 0x81, 0x82, 0x14, 0x18, 0x24, 0x28, // U+2510–U+2517
        0x11, 0x12, 0x21, 0x22, 0x54, 0x58, 0x64, 0x94, // U+2518–U+251F
        0xA4, 0x68, 0x98, 0xA8, 0x51, 0x52, 0x61, 0x91, // U+2520–U+2527
        0xA1, 0x62, 0x92, 0xA2, 0x45, 0x46, 0x49, 0x4A, // U+2528–U+252F
        0x85, 0x86, 0x89, 0x8A, 0x15, 0x16, 0x19, 0x1A, // U+2530–U+2537
        0x25, 0x26, 0x29, 0x2A, 0x55, 0x56, 0x59, 0x5A, // U+2538–U+253F
        0x65, 0x95, 0xA5, 0x66, 0x69, 0x96, 0x99, 0x6A, // U+2540–U+2547
        0x9A, 0xA6, 0xA9, 0xAA, 0x05, 0x0A, 0x50, 0xA0, // U+2548–U+254F
        0x0F, 0xF0, 0x4C, 0xC4, 0xCC, 0x43, 0xC1, 0xC3, // U+2550–U+2557
        0x1C, 0x34, 0x3C, 0x13, 0x31, 0x33, 0x5C, 0xF4, // U+2558–U+255F
        0xFC, 0x53, 0xF1, 0xF3, 0x4F, 0xC5, 0xCF, 0x1F, // U+2560–U+2567
        0x35, 0x3F, 0x5F, 0xF5, 0xFF, 0x44, 0x41, 0x11, // U+2568–U+256F
        0x14, 0x00, 0x00, 0x00, 0x01, 0x10, 0x04, 0x40, // U+2570–U+2577
        0x02, 0x20, 0x08, 0x80, 0x09, 0x90, 0x06, 0x60  // U+2578–U+257F
    };
    // Upper left, upper right, lower left, lower right occupy bits 0 through 3.
    private static final int[] QUADRANTS = {4, 8, 1, 13, 9, 7, 11, 2, 6, 14};

    public static boolean isSymbol(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.PRIVATE_USE || type == Character.MATH_SYMBOL
            || type == Character.CURRENCY_SYMBOL || type == Character.MODIFIER_SYMBOL
            || type == Character.OTHER_SYMBOL;
    }

    public static boolean canBorrow(boolean symbol, int columns, boolean nextBlank,
                             boolean compatibleStyle, boolean cursorConflict, boolean selectionConflict) {
        return symbol && columns == 1 && nextBlank && compatibleStyle && !cursorConflict && !selectionConflict;
    }

    public static int primitive(int cp) {
        if (cp >= 0xe0b0 && cp <= 0xe0b7)
            return DrawSource.primitive(DrawSource.POWERLINE, (cp & 4) | ((cp & 2) >> 1) | ((cp & 1) << 1), 0);
        if (cp < 0x2500 || cp > 0x259f) return DrawSource.TEXT;
        if (cp >= 0x2596) return DrawSource.primitive(DrawSource.QUADRANTS, QUADRANTS[cp - 0x2596], 0);
        if (cp == 0x2595) return DrawSource.primitive(DrawSource.BLOCK_ELEMENT, 1, 1);
        if (cp == 0x2594) return DrawSource.primitive(DrawSource.BLOCK_ELEMENT, 0, 1);
        if (cp > 0x2590) return DrawSource.primitive(DrawSource.SHADE, cp - 0x2590, 0);
        if (cp == 0x2590) return DrawSource.primitive(DrawSource.BLOCK_ELEMENT, 1, 4);
        if (cp > 0x2588) return DrawSource.primitive(DrawSource.BLOCK_ELEMENT, 3, 0x2590 - cp);
        if (cp > 0x2580) return DrawSource.primitive(DrawSource.BLOCK_ELEMENT, 2, cp - 0x2580);
        if (cp == 0x2580) return DrawSource.primitive(DrawSource.BLOCK_ELEMENT, 0, 4);
        if (cp >= 0x2571 && cp <= 0x2573) return DrawSource.primitive(DrawSource.DIAGONAL, cp - 0x2570, 0);
        int arms = CONNECTIONS[cp - 0x2500];
        if (cp >= 0x256d && cp <= 0x2570)
            return DrawSource.primitive(DrawSource.ARC, ((arms >> 2) & 1) | ((arms >> 5) & 2), 0);
        int dash = cp >= 0x2504 && cp <= 0x2507 ? 3 : cp >= 0x2508 && cp <= 0x250b ? 4
            : cp >= 0x254c && cp <= 0x254f ? 2 : 0;
        return DrawSource.primitive(DrawSource.BOX, arms, dash);
    }
}
