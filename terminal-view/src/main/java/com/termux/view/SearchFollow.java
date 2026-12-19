package com.termux.view;

import com.termux.terminal.TerminalEngine.Search;

/**
 * Which search targets move the view and what the find bar shows. A target waiting for its screen stays that one
 * target: it is revealed once that screen is shown, or dropped once it can no longer be; it never passes to a later
 * focus. No Android dependencies.
 */
final class SearchFollow {
    interface Sink {
        void reveal(int row);
        void show(int current, int total);
    }

    /** The first completed result of this query is still to be revealed. */
    private boolean first;
    /** A target found on a screen not shown yet. */
    private Object aim;

    void start() {
        first = true;
        aim = null;
    }

    void stop() {
        first = false;
        aim = null;
    }

    /** A later refresh still has a target to reveal. */
    boolean waiting() {
        return first || aim != null;
    }

    /** Applies [search] as it is now; shows it once complete unless its focus is gone, and returns whether complete. */
    boolean refresh(Search search, Sink sink) {
        if (aim != null) aim = place(search, aim, sink);
        if (!search.complete()) return false;
        int total = search.count();
        if (total == 0) {
            first = false;
            sink.show(0, 0);
            return true;
        }
        int focus = search.focus();
        Object target = search.target(focus);
        if (first) {
            first = false;
            aim = place(search, target, sink);
        }
        // A focus scrolled out since would show a stale position: keep what is shown until a newer result.
        if (search.placement(target) != Search.GONE) sink.show(focus + 1, total);
        return true;
    }

    /** A step's result, unless its target is already gone: then neither its focus nor its count is shown. */
    void step(Search search, Sink sink) {
        Object target = search.target(search.focus());
        if (search.placement(target) == Search.GONE) return;
        aim = place(search, target, sink);
        sink.show(search.focus() + 1, search.count());
    }

    /** Reveals [target] when it is on screen, and returns it while it waits for its screen. */
    private static Object place(Search search, Object target, Sink sink) {
        int placement = search.placement(target);
        if (placement == Search.PLACE) sink.reveal(search.row(target));
        return placement == Search.WAIT ? target : null;
    }
}
