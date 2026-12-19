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
        @Override public long generation() { return 0; }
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
}
