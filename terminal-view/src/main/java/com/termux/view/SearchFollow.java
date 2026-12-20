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
    /** A target from initial query or active step waiting for its screen. */
    private Object aim;
    /** A viewport resize requested revealing focus once that resize's generation completes. */
    private boolean reposition;
    private long repositionRequest;
    private boolean repositionConfirmed;
    private long repositionGeneration;
    /** A target produced by a resize reposition waiting for its projection to catch up. */
    private Object repositionAim;

    void start() {
        first = true;
        aim = null;
        clearReposition();
    }

    void stop() {
        first = false;
        aim = null;
        clearReposition();
    }

    /** Binds post-resize repositioning to [requestId], dropping any older resize request or waiting reposition target. */
    void repositionFor(long requestId) {
        reposition = true;
        repositionRequest = requestId;
        repositionConfirmed = false;
        repositionGeneration = 0L;
        repositionAim = null;
    }

    /** Confirms that [requestId] took effect in the engine at [appliedGeneration]. */
    boolean confirmReposition(long requestId, long appliedGeneration) {
        if (!reposition || repositionRequest != requestId) return false;
        repositionConfirmed = true;
        repositionGeneration = appliedGeneration;
        return true;
    }

    /** Drops any pending post-resize reposition and its waiting target, e.g. once the user acts on the viewport. */
    void cancelReposition() {
        clearReposition();
    }

    /** Whether a post-resize reposition is pending confirmation/scan or waiting for its projection. */
    boolean hasPendingReposition() {
        return reposition || repositionAim != null;
    }

    /** A later refresh still has a target to reveal. */
    boolean waiting() {
        return first || aim != null || reposition || repositionAim != null;
    }

    /** Applies [search] as it is now; shows it once complete unless its focus is gone, and returns whether complete. */
    boolean refresh(Search search, Sink sink) {
        boolean revealed = false;
        if (aim != null) {
            if (search.placement(aim) == Search.PLACE) revealed = true;
            aim = place(search, aim, sink);
        }
        if (repositionAim != null) {
            repositionAim = place(search, repositionAim, sink);
        }
        if (!search.complete()) return false;
        boolean repositionNow = reposition && repositionConfirmed && search.generation() >= repositionGeneration;
        int total = search.count();
        if (total == 0) {
            first = false;
            if (repositionNow) clearReposition();
            sink.show(0, 0);
            return true;
        }
        int focus = search.focus();
        Object target = search.target(focus);
        if (first) {
            first = false;
            if (repositionNow) clearReposition();
            aim = place(search, target, sink);
        } else if (repositionNow) {
            clearReposition();
            if (!revealed && aim == null) {
                repositionAim = place(search, target, sink);
            }
        }
        // A focus scrolled out since would show a stale position: keep what is shown until a newer result.
        if (search.placement(target) != Search.GONE) sink.show(focus + 1, total);
        return true;
    }

    /** A step's result, unless its target is already gone: then neither its focus nor its count is shown. */
    boolean step(Search search, Sink sink) {
        Object target = search.target(search.focus());
        if (search.placement(target) == Search.GONE) return false;
        clearReposition();
        aim = place(search, target, sink);
        sink.show(search.focus() + 1, search.count());
        return true;
    }

    private void clearReposition() {
        reposition = false;
        repositionRequest = 0L;
        repositionConfirmed = false;
        repositionGeneration = 0L;
        repositionAim = null;
    }

    /** Reveals [target] when it is on screen, and returns it while it waits for its screen. */
    private static Object place(Search search, Object target, Sink sink) {
        int placement = search.placement(target);
        if (placement == Search.PLACE) sink.reveal(search.row(target));
        return placement == Search.WAIT ? target : null;
    }
}
