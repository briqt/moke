package com.termux.view;

import com.termux.terminal.TerminalEngine;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.termux.terminal.TerminalEngine.Search.GONE;
import static com.termux.terminal.TerminalEngine.Search.PLACE;
import static com.termux.terminal.TerminalEngine.Search.WAIT;
import static org.junit.Assert.*;

public class SearchFollowTest {
    /** A result whose targets are placed as the test says, the way an engine places them against its projection. */
    private static final class Result implements TerminalEngine.Search {
        boolean complete = true;
        int count, focus = -1;
        long generation;
        Object focused;
        final Map<Object, int[]> places = new HashMap<>();

        Result found(int count, int focus, Object target) {
            this.count = count;
            this.focus = focus;
            focused = target;
            complete = true;
            return this;
        }
        void place(Object target, int placement, int row) { places.put(target, new int[] { placement, row }); }

        @Override public TerminalEngine.Screen screen() { return null; }
        @Override public long shift() { return 0; }
        @Override public long generation() { return generation; }
        @Override public int count() { return count; }
        @Override public boolean complete() { return complete; }
        @Override public int focus() { return focus; }
        @Override public int step(boolean forward) { return -1; }
        @Override public Object target(int match) { return match == focus ? focused : null; }
        @Override public int placement(Object target) {
            int[] place = places.get(target);
            return place == null ? GONE : place[0];
        }
        @Override public int row(Object target) { return places.get(target)[1]; }
    }

    private final List<Integer> revealed = new ArrayList<>();
    private final List<String> shown = new ArrayList<>();
    private final SearchFollow.Sink sink = new SearchFollow.Sink() {
        @Override public void reveal(int row) { revealed.add(row); }
        @Override public void show(int current, int total) { shown.add(current + "/" + total); }
    };

    @Test public void aStepWaitingForAReplacedScreenNeverMovesTheView() {
        SearchFollow follow = new SearchFollow();
        Result result = new Result().found(3, 2, "third");
        result.place("third", PLACE, -1);
        follow.start();
        assertTrue(follow.refresh(result, sink));
        // A step lands on a screen the projection has not reached yet.
        result.found(3, 1, "second");
        result.place("second", WAIT, -20);
        follow.step(result, sink);
        assertTrue(follow.waiting());
        // That screen is left before it is shown: the target is gone, and the pass over the new screen is pending.
        result.place("second", GONE, 0);
        result.complete = false;
        assertFalse(follow.refresh(result, sink));
        assertFalse(follow.waiting());
        // The new screen's only match is far above the viewport: the count follows, the view stays.
        result.found(1, 0, "other");
        result.place("other", PLACE, -500);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-1), revealed);
        assertEquals(List.of("3/3", "2/3", "1/1"), shown);
        // A step callback arriving after its screen was replaced shows neither its focus nor its count.
        result.found(4, 3, "late");
        follow.step(result, sink);
        assertEquals(List.of("3/3", "2/3", "1/1"), shown);
        assertEquals(List.of(-1), revealed);
        // Kept on the same screen but its focus scrolled out: a refresh does not bring that position back, and
        // the next result is shown as usual.
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of("3/3", "2/3", "1/1"), shown);
        result.found(3, 2, "rescanned");
        result.place("rescanned", PLACE, -2);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of("3/3", "2/3", "1/1", "3/3"), shown);
        assertEquals(List.of(-1), revealed);
    }

    @Test public void aWaitingTargetIsRevealedOnceWhenItsScreenArrives() {
        SearchFollow follow = new SearchFollow();
        Result result = new Result().found(2, 1, "newest");
        result.place("newest", WAIT, -7);
        follow.start();
        assertTrue(follow.refresh(result, sink));
        assertTrue(follow.refresh(result, sink));
        assertTrue(revealed.isEmpty());
        result.place("newest", PLACE, -7);
        follow.refresh(result, sink);
        follow.refresh(result, sink);
        assertEquals(List.of(-7), revealed);
        assertFalse(follow.waiting());
    }

    @Test public void closingDropsAWaitingTarget() {
        SearchFollow follow = new SearchFollow();
        Result result = new Result().found(2, 1, "newest");
        result.place("newest", WAIT, -7);
        follow.start();
        follow.refresh(result, sink);
        follow.stop();
        assertFalse(follow.waiting());
        result.place("newest", PLACE, -7);
        follow.refresh(result, sink);
        assertTrue(revealed.isEmpty());
    }

    @Test public void repositionForRequiresConfirmationMatchesAppliedGenerationAndCanBeCancelled() {
        SearchFollow follow = new SearchFollow();
        Result result = new Result().found(2, 0, "first");
        result.generation = 5;
        result.place("first", PLACE, -20);
        follow.start();
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-20), revealed);
        assertFalse(follow.waiting());

        // Consecutive resizes: request 1 is superseded by request 2.
        follow.repositionFor(1);
        follow.repositionFor(2);
        assertTrue(follow.waiting());
        assertFalse(follow.confirmReposition(1, 6));
        result.generation = 6;
        result.found(2, 0, "intermediate");
        result.place("intermediate", PLACE, -30);
        assertTrue(follow.refresh(result, sink));
        assertEquals("intermediate resize result must not consume final reposition", List.of(-20), revealed);
        assertTrue(follow.waiting());

        // Final resize result arrives BEFORE confirmation: kept unconsumed until request 2 confirms, then re-checked.
        result.generation = 7;
        result.found(2, 0, "final-early");
        result.place("final-early", PLACE, -35);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-20), revealed);
        assertTrue(follow.waiting());
        assertTrue(follow.confirmReposition(2, 7));
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-20, -35), revealed);
        assertFalse(follow.waiting());
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-20, -35), revealed);

        // Once confirmed for generation 8, older generation 7 does not consume it, and user cancel drops it.
        follow.repositionFor(3);
        assertTrue(follow.confirmReposition(3, 8));
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-20, -35), revealed);
        assertTrue(follow.waiting());
        follow.cancelReposition();
        assertFalse(follow.waiting());
        result.generation = 8;
        result.found(2, 0, "after-cancel");
        result.place("after-cancel", PLACE, -50);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-20, -35), revealed);
    }

    @Test public void cancellingOrSupersedingRepositionDropsWaitingRepositionTargetWithoutDroppingExplicitTargets() {
        SearchFollow follow = new SearchFollow();
        Result result = new Result().found(2, 0, "initial");
        result.generation = 5;
        result.place("initial", PLACE, -13);
        follow.start();
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-13), revealed);

        // 1) Confirmed reposition lands in WAIT -> user cancels -> PLACE does not reveal.
        follow.repositionFor(1);
        assertTrue(follow.confirmReposition(1, 6));
        result.generation = 6;
        result.found(2, 0, "waiting-resize");
        result.place("waiting-resize", WAIT, -36);
        assertTrue(follow.refresh(result, sink));
        assertTrue(follow.waiting());
        assertTrue(follow.hasPendingReposition());
        assertEquals(List.of(-13), revealed);

        follow.cancelReposition();
        assertFalse(follow.waiting());
        assertFalse(follow.hasPendingReposition());

        result.place("waiting-resize", PLACE, -36);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-13), revealed);

        // 2) Confirmed reposition lands in WAIT -> superseded by a newer resize -> old WAIT target is dropped.
        follow.repositionFor(2);
        assertTrue(follow.confirmReposition(2, 7));
        result.generation = 7;
        result.found(2, 0, "waiting-mid");
        result.place("waiting-mid", WAIT, -40);
        assertTrue(follow.refresh(result, sink));
        assertTrue(follow.hasPendingReposition());

        follow.repositionFor(3);
        result.place("waiting-mid", PLACE, -40);
        assertTrue(follow.refresh(result, sink));
        assertEquals("superseded resize WAIT target must not reveal", List.of(-13), revealed);

        assertTrue(follow.confirmReposition(3, 8));
        result.generation = 8;
        result.found(2, 0, "final-wait");
        result.place("final-wait", WAIT, -48);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-13), revealed);
        result.place("final-wait", PLACE, -48);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-13, -48), revealed);
        assertFalse(follow.waiting());

        // 3) Explicit step WAIT target is preserved across cancelReposition and still reveals once on PLACE.
        result.found(2, 1, "step-wait");
        result.place("step-wait", WAIT, -60);
        assertTrue(follow.step(result, sink));
        assertTrue(follow.waiting());
        assertFalse(follow.hasPendingReposition());
        follow.cancelReposition();
        assertTrue(follow.waiting());
        result.place("step-wait", PLACE, -60);
        assertTrue(follow.refresh(result, sink));
        assertEquals(List.of(-13, -48, -60), revealed);
        assertFalse(follow.waiting());
    }
}
