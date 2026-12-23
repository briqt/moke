package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EdgeScrollTest {
    private static double at(float y) { return EdgeScroll.speed(y, 10, 410, 100); }

    @Test public void restsOverTheRowsAndGoesFasterFartherPastThem() {
        for (float y : new float[] {10, 200, 410}) assertEquals(0, at(y), 0);
        assertEquals(-EdgeScroll.SLOWEST, at(9.99f), 0.1);
        assertEquals(EdgeScroll.SLOWEST, at(410.01f), 0.1);
        assertTrue(at(450) > at(420) && at(-40) < at(0));
        assertEquals(at(460), -at(-40), 1e-6);
        assertEquals(EdgeScroll.FASTEST, at(510), 0);
        assertEquals(EdgeScroll.FASTEST, at(5000), 0);
        // Rows with no height left have no edge to hold a handle past.
        assertEquals(0, EdgeScroll.speed(500, 410, 10, 100), 0);
    }

    @Test public void aLateFrameDoesNotCatchUp() {
        assertEquals(-16, EdgeScroll.pixels(-50, 16, 20), 1e-9);
        assertEquals(EdgeScroll.pixels(50, 50, 20), EdgeScroll.pixels(50, 4000, 20), 0);
        assertEquals(0, EdgeScroll.pixels(50, -5, 20), 0);
    }
}
