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

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalEngine;
import com.termux.view.R;
import com.termux.view.TerminalView;

public class TextSelectionCursorController implements CursorController {

    private final TerminalView terminalView;
    private final TextSelectionHandleView mStartHandle, mEndHandle;
    private String mStoredSelectedText;
    private boolean mIsSelectingText = false;
    private long mShowStartTime = System.currentTimeMillis();

    private final int mHandleHeight;
    private int mSelX1 = -1, mSelX2 = -1, mSelY1 = -1, mSelY2 = -1;

    private ActionMode mActionMode;
    private SelectionContent content;
    private boolean freeSelection;
    private boolean mHandleMoved;
    private int[] mSelSpans;
    private String mEntitySelectedText;
    /** The engine holds this selection: endpoints come from drawn frames and actions run in the host. */
    private boolean mHeld;
    /** For a held selection, the first row plus fraction of the frame its endpoint rows belong to. */
    private double mHeldBase;
    private java.util.List<SelectionContent.Item> mPreparedItems = java.util.Collections.emptyList();

    @Nullable
    private static int[] copySpans(@Nullable int[] spans) {
        return spans != null && spans.length >= 3 && spans.length % 3 == 0 ? spans.clone() : null;
    }
    public final int ACTION_COPY = 1;
    public final int ACTION_PASTE = 2;
    public final int ACTION_MORE = 3;

    public TextSelectionCursorController(TerminalView terminalView) {
        this.terminalView = terminalView;
        mStartHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.LEFT);
        mEndHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.RIGHT);

        mHandleHeight = Math.max(mStartHandle.getHandleHeight(), mEndHandle.getHandleHeight());
    }

    @Override
    public void show(MotionEvent event) {
        setInitialTextSelectionPosition(event);
        mStartHandle.positionAtCursor(mSelX1, mSelY1, true);
        mEndHandle.positionAtCursor(mSelX2 + 1, mSelY2, true);

        mIsSelectingText = true;
        if (freeSelection || content == null || !content.hostShowsActions()) {
            setActionModeCallBacks();
        }
        mShowStartTime = System.currentTimeMillis();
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

        mStartHandle.hide();
        mEndHandle.hide();

        ActionMode mode = mActionMode;
        SelectionContent oldContent = content;
        mActionMode = null;
        content = null;
        mSelSpans = null;
        mEntitySelectedText = null;
        mPreparedItems = java.util.Collections.emptyList();
        mHandleMoved = false;
        mHeld = false;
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
        if (isActive() && (mHeld || !isUserFreeSelection()) && content != null && !content.isCurrent())
            terminalView.dismissTextSelectionMode();
    }

    /**
     * Show a selection the engine holds, with endpoints in the rows of the drawn frame that carries it, whose first
     * row plus fraction is [base].
     */
    public void showHeld(SelectionContent held, double base, int y1, int x1, int y2, int x2) {
        content = held;
        mHeld = true;
        mHeldBase = base;
        mHandleMoved = false;
        freeSelection = held.entityText == null;
        mSelSpans = null;
        mEntitySelectedText = held.entityText;
        mSelY1 = y1; mSelX1 = x1; mSelY2 = y2; mSelX2 = x2;
        mStartHandle.positionAtPixel(mSelX1, pointY(mSelY1 + 1), true);
        mEndHandle.positionAtPixel(mSelX2 + 1, pointY(mSelY2 + 1), true);
        mIsSelectingText = true;
        if (freeSelection || !held.hostShowsActions()) setActionModeCallBacks();
        mShowStartTime = System.currentTimeMillis();
    }

    /** Follow the record of a newly drawn frame, in that frame's rows. */
    public void updateHeld(double base, int y1, int x1, int y2, int x2) {
        if (!isActive() || !mHeld) return;
        mHeldBase = base;
        mSelY1 = y1; mSelX1 = x1; mSelY2 = y2; mSelX2 = x2;
    }

    /** The engine turned the held selection into a plain range. */
    public void freeHeld() {
        if (!isActive() || !mHeld || mHandleMoved) return;
        boolean wasEntity = !freeSelection;
        mHandleMoved = true;
        freeSelection = true;
        mEntitySelectedText = null;
        if (content != null) content.onFreeSelection();
        if (mActionMode == null) setActionModeCallBacks();
        else if (wasEntity) mActionMode.invalidate();
    }

    /** The content of a held selection being shown, or null. */
    public SelectionContent heldContent() {
        return isActive() && mHeld ? content : null;
    }

    /** The top pixel of [row]: in the drawn frame's rows for a held selection, else in the viewport's. */
    private int pointY(int row) {
        return mHeld ? terminalView.framePointY(mHeldBase, row) : terminalView.getPointY(row);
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

    public void setInitialTextSelectionPosition(MotionEvent event) {
        int[] columnAndRow = terminalView.getColumnAndRow(event, true);
        mSelX1 = mSelX2 = columnAndRow[0];
        mSelY1 = mSelY2 = columnAndRow[1];

        content = terminalView.mClient.selectText(terminalView, mSelX1, mSelY1);
        mHandleMoved = false;
        freeSelection = content == null || content.entityText == null;
        mSelSpans = !freeSelection && content != null ? copySpans(content.rowSpans()) : null;
        mEntitySelectedText = !freeSelection && content != null ? content.entityText : null;
        if (content != null) {
            mSelX1 = content.firstCol;
            mSelY1 = content.firstRow;
            mSelX2 = content.lastCol;
            mSelY2 = content.lastRow;
            return;
        }
    }

    private boolean canClipboardPaste() {
        ClipboardManager clipboard = (ClipboardManager) terminalView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        return clipboard != null && clipboard.hasPrimaryClip();
    }

    private boolean prepareMenu(Menu menu) {
        int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;
        if (content == null) {
            boolean canPaste = canClipboardPaste();
            mPreparedItems = java.util.Collections.emptyList();
            boolean added = menu.size() == 0;
            if (added) {
                menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, R.string.copy_text).setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, R.string.paste_text).setShowAsAction(show);
                // [moke] 移除 "More…"：本项目未注册 View 上下文菜单，showContextMenu() 无内容可显示，
                //        点击只会关闭工具条、无实际作用，故不再添加该项（ACTION_MORE 处理逻辑保留但不可达）。
            }
            MenuItem paste = menu.findItem(ACTION_PASTE);
            boolean changed = paste.isEnabled() != canPaste;
            if (changed) paste.setEnabled(canPaste);
            return added || changed;
        }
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
                if (!isActive() || mode != mActionMode) {
                    // Fix issue where the dialog is pressed while being dismissed.
                    return true;
                }

                if (content != null) {
                    SelectionContent selected = content;
                    boolean free = isUserFreeSelection();
                    for (SelectionContent.Item action : mPreparedItems) {
                        if (action.id != item.getItemId() || !item.isEnabled()) continue;
                        // The host checks the item while the selection stands, then closes it as the item requires.
                        if (mHeld && selected.click(action.id, free)) return true;
                        if (!free && !action.paste && !selected.isCurrent()) {
                            if (action.usesSelectedText) terminalView.mTermSession.onCopyTextToClipboard(null);
                            break;
                        }
                        String text = action.usesSelectedText ? getSelectedText() : "";
                        terminalView.dismissTextSelectionMode();
                        selected.perform(action.id, free, text);
                        return true;
                    }
                    terminalView.dismissTextSelectionMode();
                    return true;
                }
                switch (item.getItemId()) {
                    case ACTION_COPY:
                        String selectedText = getSelectedText();
                        terminalView.mTermSession.onCopyTextToClipboard(selectedText);
                        terminalView.stopTextSelectionMode();
                        break;
                    case ACTION_PASTE:
                        terminalView.stopTextSelectionMode();
                        terminalView.mTermSession.onPasteTextFromClipboard();
                        break;
                    case ACTION_MORE:
                        // We first store the selected text in case TerminalViewClient needs the
                        // selected text before MORE button was pressed since we are going to
                        // stop selection mode
                        mStoredSelectedText = getSelectedText();
                        // The text selection needs to be stopped before showing context menu,
                        // otherwise handles will show above popup
                        terminalView.stopTextSelectionMode();
                        terminalView.showContextMenu();
                        break;
                }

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
        if (mHeld) {
            // At an edge the viewport moves on; the engine sees the cell once a frame shows those rows.
            boolean scrolled = false;
            if (!terminalView.mEmulator.isAlternateBufferActive()) {
                int row = terminalView.getCursorY(y);
                int topRow = terminalView.getTopRow();
                int target = topRow;
                if (row <= topRow) {
                    target = Math.max(topRow - 1, -terminalView.mEmulator.getScreen().getActiveTranscriptRows());
                } else if (row >= topRow + terminalView.mEmulator.getRows()) {
                    target = Math.min(topRow + 1, 0);
                }
                if (target != topRow) {
                    terminalView.setTopRow(target);
                    scrolled = true;
                }
            }
            if (content != null) content.onHandleDragged(handle == mStartHandle, x, y, scrolled);
            terminalView.invalidate();
            return;
        }
        final int prevX1 = mSelX1, prevY1 = mSelY1, prevX2 = mSelX2, prevY2 = mSelY2;
        TerminalEngine engine = terminalView.mEmulator;
        final int scrollRows = engine.getScreen().getActiveTranscriptRows();
        final int maxCol = Math.max(0, engine.getColumns() - 1);
        if (handle == mStartHandle) {
            mSelX1 = terminalView.getCursorX(x);
            mSelY1 = terminalView.getCursorY(y);
            if (mSelX1 < 0) {
                mSelX1 = 0;
            } else if (mSelX1 > maxCol) {
                mSelX1 = maxCol;
            }

            if (mSelY1 < -scrollRows) {
                mSelY1 = -scrollRows;

            } else if (mSelY1 > engine.getRows() - 1) {
                mSelY1 = engine.getRows() - 1;

            }

            if (mSelY1 > mSelY2) {
                mSelY1 = mSelY2;
            }
            if (mSelY1 == mSelY2 && mSelX1 > mSelX2) {
                mSelX1 = mSelX2;
            }

            if (!terminalView.mEmulator.isAlternateBufferActive()) {
                int topRow = terminalView.getTopRow();

                if (mSelY1 <= topRow) {
                    topRow--;
                    if (topRow < -scrollRows) {
                        topRow = -scrollRows;
                    }
                } else if (mSelY1 >= topRow + engine.getRows()) {
                    topRow++;
                    if (topRow > 0) {
                        topRow = 0;
                    }
                }

                terminalView.setTopRow(topRow);
            }
        } else {
            mSelX2 = terminalView.getCursorX(x);
            mSelY2 = terminalView.getCursorY(y);
            if (mSelX2 < 0) {
                mSelX2 = 0;
            } else if (mSelX2 > maxCol) {
                mSelX2 = maxCol;
            }

            if (mSelY2 < -scrollRows) {
                mSelY2 = -scrollRows;
            } else if (mSelY2 > engine.getRows() - 1) {
                mSelY2 = engine.getRows() - 1;
            }

            if (mSelY1 > mSelY2) {
                mSelY2 = mSelY1;
            }
            if (mSelY1 == mSelY2 && mSelX1 > mSelX2) {
                mSelX2 = mSelX1;
            }

            if (!terminalView.mEmulator.isAlternateBufferActive()) {
                int topRow = terminalView.getTopRow();

                if (mSelY2 <= topRow) {
                    topRow--;
                    if (topRow < -scrollRows) {
                        topRow = -scrollRows;
                    }
                } else if (mSelY2 >= topRow + engine.getRows()) {
                    topRow++;
                    if (topRow > 0) {
                        topRow = 0;
                    }
                }

                terminalView.setTopRow(topRow);
            }
        }

        boolean start = handle == mStartHandle;
        int[] ends = engine.dragSelection(start, start ? mSelY1 : mSelY2, start ? mSelX1 : mSelX2,
            prevY1, prevY2, prevX1, prevX2, getSelectionSpans());
        if (ends == null) {
            mSelY1 = prevY1; mSelX1 = prevX1;
            mSelY2 = prevY2; mSelX2 = prevX2;
            return;
        }
        mSelY1 = ends[0]; mSelX1 = ends[1];
        mSelY2 = ends[2]; mSelX2 = ends[3];
        final boolean changed = mSelX1 != prevX1 || mSelY1 != prevY1 || mSelX2 != prevX2 || mSelY2 != prevY2;
        if (changed) {
            boolean wasInitialSelection = !freeSelection || !mHandleMoved;
            mHandleMoved = true;
            freeSelection = true;
            mSelSpans = null;
            mEntitySelectedText = null;
            if (wasInitialSelection && content != null) {
                content.onFreeSelection();
            }
            if (mActionMode == null) {
                setActionModeCallBacks();
            } else {
                mActionMode.invalidate();
            }
        }
        terminalView.invalidate();
    }

    public void decrementYTextSelectionCursors(int decrement) {
        if (mHeld) return;
        mSelY1 -= decrement;
        mSelY2 -= decrement;
        if (mSelSpans != null) {
            for (int i = 0; i + 2 < mSelSpans.length; i += 3) {
                mSelSpans[i] -= decrement;
            }
        }
    }

    @Nullable
    public int[] getSelectionSpans() {
        return !freeSelection && !mHeld ? mSelSpans : null;
    }

    /** Whether the engine holds the current selection. */
    public boolean isHeld() {
        return mHeld;
    }

    public void updateEntitySelection(int firstRow, int firstCol, int lastRow, int lastCol,
                                      @Nullable int[] rowSpans, @Nullable String entityText) {
        if (!isActive() || freeSelection) return;
        mSelY1 = firstRow;
        mSelX1 = firstCol;
        mSelY2 = lastRow;
        mSelX2 = lastCol;
        mSelSpans = copySpans(rowSpans);
        if (entityText != null) mEntitySelectedText = entityText;
        mStartHandle.positionAtCursor(mSelX1, mSelY1, true);
        mEndHandle.positionAtCursor(mSelX2 + 1, mSelY2, true);
        terminalView.invalidate();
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

    public void getSelectors(int[] sel) {
        if (sel == null || sel.length != 4) {
            return;
        }

        sel[0] = mSelY1;
        sel[1] = mSelY2;
        sel[2] = mSelX1;
        sel[3] = mSelX2;
    }

    /** Get the currently selected text. */
    public String getSelectedText() {
        if (!freeSelection && content != null) {
            String entity = mEntitySelectedText != null ? mEntitySelectedText : content.entityText;
            return content.isCurrent() ? entity : "";
        }
        if (!mHandleMoved && content != null && !content.isCurrent()) {
            return "";
        }
        return terminalView.mEmulator.getSelectedText(mSelX1, mSelY1, mSelX2, mSelY2);
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mStoredSelectedText;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        mStoredSelectedText = null;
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
