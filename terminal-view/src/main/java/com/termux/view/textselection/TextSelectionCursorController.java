package com.termux.view.textselection;

import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;

import com.termux.view.EdgeScroll;
import com.termux.view.TerminalView;

public class TextSelectionCursorController implements CursorController {

    private final TerminalView terminalView;
    private final TextSelectionHandleView mStartHandle, mEndHandle;
    private boolean mIsSelectingText = false;
    private long mShowStartTime = System.currentTimeMillis();

    private final int mHandleHeight;
    private int mSelX1 = -1, mSelX2 = -1, mSelY1 = -1, mSelY2 = -1;

    private ActionMode mActionMode;
    private SelectionContent content;
    private boolean freeSelection;
    private boolean mHandleMoved;
    /** The handle dragged last, and its touch in the pixels of the parent, which stay when the view shifts. */
    private boolean mDragStart;
    private float mDragX, mDragCanvasY;
    /** The first row plus fraction of the frame the held selection's endpoint rows belong to. */
    private double mHeldBase;
    private java.util.List<SelectionContent.Item> mPreparedItems = java.util.Collections.emptyList();

    public TextSelectionCursorController(TerminalView terminalView) {
        this.terminalView = terminalView;
        mStartHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.LEFT);
        mEndHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.RIGHT);

        mHandleHeight = Math.max(mStartHandle.getHandleHeight(), mEndHandle.getHandleHeight());
    }

    @Override
    public boolean hide() { return hide(false); }

    /** Invalidated content, detach and actual input must not leave a stale selection alive. */
    public boolean hide(boolean force) {
        if (!isActive()) return false;

        // prevent hide calls right after a show call, like long pressing the down key
        // 300ms seems long enough that it wouldn't cause hide problems if action button
        // is quickly clicked after the show, otherwise decrease it
        if (!force && System.currentTimeMillis() - mShowStartTime < 300) {
            return false;
        }

        terminalView.stopEdgeScroll();
        mStartHandle.hide();
        mEndHandle.hide();

        ActionMode mode = mActionMode;
        SelectionContent oldContent = content;
        mActionMode = null;
        content = null;
        mPreparedItems = java.util.Collections.emptyList();
        mHandleMoved = false;
        mSelX1 = mSelY1 = mSelX2 = mSelY2 = -1;
        mIsSelectingText = false;
        if (oldContent != null) oldContent.onDismiss();
        if (mode != null) {
            // Hide on this frame before finish starts the floating toolbar's delayed exit.
            if (mode.getType() == ActionMode.TYPE_FLOATING) mode.hide(-1);
            mode.finish();
        }

        return true;
    }

    private boolean isUserFreeSelection() {
        return freeSelection && mHandleMoved;
    }

    public void validateContent() {
        if (isActive() && content != null && !content.isCurrent())
            terminalView.dismissTextSelectionMode();
    }

    /**
     * Show a selection the engine holds, with endpoints in the rows of the drawn frame that carries it, whose first
     * row plus fraction is [base].
     */
    public void showHeld(SelectionContent held, double base, int y1, int x1, int y2, int x2) {
        content = held;
        mHeldBase = base;
        mHandleMoved = false;
        freeSelection = held.entityText == null;
        mSelY1 = y1; mSelX1 = x1; mSelY2 = y2; mSelX2 = x2;
        mStartHandle.positionAtPixel(mSelX1, pointY(mSelY1 + 1), true);
        mEndHandle.positionAtPixel(mSelX2 + 1, pointY(mSelY2 + 1), true);
        mIsSelectingText = true;
        if (freeSelection || !held.hostShowsActions()) setActionModeCallBacks();
        mShowStartTime = System.currentTimeMillis();
    }

    /** Follow the record of a newly drawn frame, in that frame's rows. */
    public void updateHeld(double base, int y1, int x1, int y2, int x2) {
        if (!isActive()) return;
        mHeldBase = base;
        mSelY1 = y1; mSelX1 = x1; mSelY2 = y2; mSelX2 = x2;
    }

    /** The engine turned the held selection into a plain range. */
    public void freeHeld() {
        if (!isActive() || mHandleMoved) return;
        boolean wasEntity = !freeSelection;
        mHandleMoved = true;
        freeSelection = true;
        if (content != null) content.onFreeSelection();
        if (mActionMode == null) setActionModeCallBacks();
        else if (wasEntity) mActionMode.invalidate();
    }

    /** The content of a held selection being shown, or null. */
    public SelectionContent heldContent() {
        return isActive() ? content : null;
    }

    /** The top pixel of [row] in the drawn frame's rows. */
    private int pointY(int row) {
        return terminalView.framePointY(mHeldBase, row);
    }

    @Override
    public void render() {
        if (!isActive()) return;

        mStartHandle.positionAtPixel(mSelX1, pointY(mSelY1 + 1), false);
        mEndHandle.positionAtPixel(mSelX2 + 1, pointY(mSelY2 + 1), false);

        if (mActionMode != null) {
            mActionMode.invalidate();
        }
    }

    private boolean canClipboardPaste() {
        ClipboardManager clipboard = (ClipboardManager) terminalView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        return clipboard != null && clipboard.hasPrimaryClip();
    }

    private boolean prepareMenu(Menu menu) {
        if (content == null) {
            mPreparedItems = java.util.Collections.emptyList();
            boolean hadItems = menu.size() > 0;
            menu.clear();
            return hadItems;
        }
        int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;
        boolean free = isUserFreeSelection();
        if (!free && !content.isCurrent()) {
            mPreparedItems = java.util.Collections.emptyList();
            boolean hadItems = menu.size() > 0;
            menu.clear();
            return hadItems;
        }
        java.util.List<SelectionContent.Item> items = content.actions(free);
        mPreparedItems = items;
        Boolean canPasteLazy = null;
        boolean changed = items.size() != menu.size();
        for (SelectionContent.Item item : items) {
            MenuItem existing = menu.findItem(item.id);
            if (existing == null || !item.title.contentEquals(existing.getTitle())) changed = true;
        }
        if (changed) menu.clear();
        for (SelectionContent.Item item : items) {
            MenuItem entry = menu.findItem(item.id);
            if (entry == null) {
                entry = menu.add(Menu.NONE, item.id, Menu.NONE, item.title);
                entry.setShowAsAction(show);
            }
            boolean enabled = true;
            if (item.paste) {
                if (canPasteLazy == null) canPasteLazy = canClipboardPaste();
                enabled = canPasteLazy;
            }
            if (entry.isEnabled() != enabled) {
                entry.setEnabled(enabled);
                changed = true;
            }
        }
        return changed;
    }

    public void setActionModeCallBacks() {
        final ActionMode.Callback callback = new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                prepareMenu(menu);
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return prepareMenu(menu);
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (!isActive() || mode != mActionMode || content == null) {
                    // Fix issue where the dialog is pressed while being dismissed.
                    return true;
                }

                SelectionContent selected = content;
                boolean free = isUserFreeSelection();
                for (SelectionContent.Item action : mPreparedItems) {
                    if (action.id != item.getItemId() || !item.isEnabled()) continue;
                    // The host checks the item while the selection stands, then closes it as the item requires.
                    selected.click(action.id, free);
                    return true;
                }
                terminalView.dismissTextSelectionMode();
                return true;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
            }

        };

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            mActionMode = terminalView.startActionMode(callback);
            return;
        }

        //noinspection NewApi
        mActionMode = terminalView.startActionMode(new ActionMode.Callback2() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                return callback.onCreateActionMode(mode, menu);
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return prepareMenu(menu);
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return callback.onActionItemClicked(mode, item);
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                if (mActionMode == mode) {
                    mActionMode = null;
                    terminalView.dismissTextSelectionMode();
                }
            }

            @Override
            public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                int x1 = Math.round(mSelX1 * terminalView.mRenderer.getFontWidth());
                int x2 = Math.round(mSelX2 * terminalView.mRenderer.getFontWidth());
                int y1 = pointY(mSelY1 - 1);
                int y2 = pointY(mSelY2 + 1);

                if (x1 > x2) {
                    int tmp = x1;
                    x1 = x2;
                    x2 = tmp;
                }

                int terminalBottom = terminalView.getBottom();
                int top = y1 + mHandleHeight;
                int bottom = y2 + mHandleHeight;
                if (top > terminalBottom) top = terminalBottom;
                if (bottom > terminalBottom) bottom = terminalBottom;

                outRect.set(x1, top, x2, bottom);
            }
        }, ActionMode.TYPE_FLOATING);
    }

    @Override
    public void updatePosition(TextSelectionHandleView handle, int x, int y) {
        if (!isActive()) return;
        mDragStart = handle == mStartHandle;
        mDragX = x;
        mDragCanvasY = y + terminalView.getTranslationY();
        if (content != null) content.onHandleDragged(mDragStart, x, y, false);
        terminalView.updateEdgeScroll();
        terminalView.invalidate();
    }

    @Override
    public void endDrag() {
        mStartHandle.endDrag();
        mEndHandle.endDrag();
        terminalView.stopEdgeScroll();
    }

    /** Rows per second to scroll at for the handle being dragged over rows shown from [top] to [bottom]. */
    public double edgeSpeed(float top, float bottom, float reach) {
        if (!isActive()) return 0;
        double speed = EdgeScroll.speed(mDragCanvasY - terminalView.getTranslationY(), top, bottom, reach);
        // A handle does not pass the other one: once that is on the screen there is nothing more to select.
        boolean met = mDragStart ? speed > 0 && pointY(mSelY2) < bottom : speed < 0 && pointY(mSelY1 + 1) > top;
        return met ? 0 : speed;
    }

    /** The rows moved under a handle that did not: the engine sees the cell once a frame shows those rows. */
    public void onEdgeScrolled() {
        if (content != null)
            content.onHandleDragged(mDragStart, mDragX, mDragCanvasY - terminalView.getTranslationY(), true);
    }

    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    public void onTouchModeChanged(boolean isInTouchMode) {
        if (!isInTouchMode) {
            terminalView.stopTextSelectionMode();
        }
    }

    @Override
    public void onDetached() {
    }

    @Override
    public boolean isActive() {
        return mIsSelectingText;
    }

    public ActionMode getActionMode() {
        return mActionMode;
    }

    /**
     * @return true if this controller is currently used to move the start selection.
     */
    public boolean isSelectionStartDragged() {
        return mStartHandle.isDragging();
    }

    /**
     * @return true if this controller is currently used to move the end selection.
     */
    public boolean isSelectionEndDragged() {
        return mEndHandle.isDragging();
    }

}
