package com.termux.view;

import com.termux.terminal.LegacyEngine;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class MokeScrollPolicyTest {
    /** Same as a desktop terminal's mouse wheel: mouse → wheel, full screen → arrows, otherwise history. */
    @Test public void automaticModeMatchesADesktopWheel() {
        for (boolean alt : new boolean[]{false, true}) {
            for (boolean mouse : new boolean[]{false, true}) {
                int expected = mouse ? MokeScroll.ACTION_WHEEL : alt ? MokeScroll.ACTION_ARROWS : MokeScroll.ACTION_LOCAL;
                assertEquals("alt=" + alt + " mouse=" + mouse, expected, LegacyEngine.decideScroll(MokeScroll.MODE_SMART, alt, mouse));
            }
        }
    }

    @Test public void aFullScreenProgramWithoutMouseAlwaysGetsArrowsSoSwipesAreNeverSilent() {
        assertEquals(MokeScroll.ACTION_ARROWS, LegacyEngine.decideScroll(MokeScroll.MODE_SMART, true, false));
    }

    @Test public void explicitTemporaryModesAreProgramInputInEitherBuffer() {
        for (boolean alt : new boolean[]{false, true}) {
            for (boolean mouse : new boolean[]{false, true}) {
                assertEquals(MokeScroll.ACTION_WHEEL, LegacyEngine.decideScroll(MokeScroll.MODE_WHEEL, alt, mouse));
                assertEquals(MokeScroll.ACTION_ARROWS, LegacyEngine.decideScroll(MokeScroll.MODE_ARROWS, alt, mouse));
            }
        }
    }

    @Test public void unknownModeFallsBackToAutomatic() {
        assertEquals(MokeScroll.ACTION_ARROWS, LegacyEngine.decideScroll(99, true, false));
        assertEquals(MokeScroll.ACTION_LOCAL, LegacyEngine.decideScroll(99, false, false));
    }
}
