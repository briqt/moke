package com.termux.view;

import android.content.Context;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;

/** One owner per touch sequence. Detector callbacks never retain a caller-owned MotionEvent. */
final class GestureAndScaleRecognizer {
    interface Listener {
        boolean onSingleTapUp(MotionEvent e);
        boolean onDoubleTap(MotionEvent e);
        boolean onScroll(MotionEvent e, float dx, float dy);
        boolean onFling(MotionEvent e, float velocityX, float velocityY);
        boolean onScale(float focusX, float focusY, float scale);
        /** 返回 true 时只抑制点击和长按，仍允许本次触摸转为拖动。 */
        boolean onDown(float x, float y);
        boolean onUp(MotionEvent e);
        void onLongPress(MotionEvent e);
        void onCancel();
    }

    private enum Owner { IDLE, PENDING, SCROLL, SCALE, SELECTION, CONSUMED }
    private Owner owner = Owner.IDLE;
    private final GestureDetector gestures;
    private final ScaleGestureDetector scale;
    private final Listener listener;
    private long downTime = -1, tapDownTime = -1;
    private float pendingX, pendingY, downX, downY;
    private final int tapSlopSquared;
    private boolean tapEligible, stoppedFling, secondTap;

    GestureAndScaleRecognizer(Context context, Listener target) {
        listener = target;
        int tapSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        tapSlopSquared = tapSlop * tapSlop;
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                if (owner == Owner.PENDING && tapEligible) tapDownTime = e.getDownTime();
                return true;
            }
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                tapEligible = false;
                tapDownTime = -1;
                if (owner != Owner.PENDING && owner != Owner.SCROLL) return true;
                if (owner == Owner.PENDING) {
                    pendingX += dx;
                    pendingY += dy;
                    if (Math.abs(pendingY) <= Math.abs(pendingX)) return true;
                    owner = Owner.SCROLL;
                    tapDownTime = -1;
                    dx = pendingX;
                    dy = pendingY;
                }
                return listener.onScroll(e2, dx, dy);
            }
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                return owner == Owner.SCROLL && listener.onFling(e2, vx, vy);
            }
            @Override public void onLongPress(MotionEvent e) {
                if (owner != Owner.PENDING || !tapEligible) return;
                owner = Owner.SELECTION;
                tapEligible = false;
                tapDownTime = -1;
                listener.onLongPress(e);
            }
        });
        gestures.setOnDoubleTapListener(new GestureDetector.OnDoubleTapListener() {
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (tapDownTime != e.getDownTime()) return true;
                tapDownTime = -1;
                return listener.onSingleTapUp(e);
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                tapDownTime = -1;
                secondTap = true;
                return listener.onDoubleTap(e);
            }
            @Override public boolean onDoubleTapEvent(MotionEvent e) { return true; }
        });
        scale = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) { return true; }
            @Override public boolean onScale(ScaleGestureDetector detector) {
                return owner == Owner.SCALE && listener.onScale(detector.getFocusX(), detector.getFocusY(), detector.getScaleFactor());
            }
        });
        scale.setQuickScaleEnabled(false);
    }

    void onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downTime = event.getDownTime();
            secondTap = false;
            pendingX = pendingY = 0;
            downX = event.getX();
            downY = event.getY();
            stoppedFling = listener.onDown(event.getX(), event.getY());
            tapEligible = !stoppedFling;
            owner = Owner.PENDING;
            if (stoppedFling) tapDownTime = -1;
            gestures.setIsLongpressEnabled(!stoppedFling);
        } else if ((action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)
                && tapEligible && isDrag(event)) {
            tapEligible = false;
            tapDownTime = -1;
            // The detector keeps a second touch to itself that comes soon after a tap, also when it is a drag.
            if (secondTap && owner == Owner.PENDING) beginDrag();
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            tapEligible = false;
            if (owner != Owner.CONSUMED && owner != Owner.SELECTION) owner = Owner.SCALE;
            tapDownTime = -1;
            listener.onCancel();
            cancelDetector();
        } else if (action == MotionEvent.ACTION_CANCEL) {
            cancel();
            listener.onCancel();
        }
        // Multi-touch owns the entire sequence, including the last remaining finger.
        scale.onTouchEvent(event);
        if (owner == Owner.PENDING || owner == Owner.SCROLL) {
            // 仅刹停的触摸不留作双击起点；下一次轻点应独立识别。
            if (stoppedFling && owner == Owner.PENDING && action == MotionEvent.ACTION_UP) cancelDetector();
            else gestures.onTouchEvent(event);
        }
        if (action == MotionEvent.ACTION_UP) {
            if (owner == Owner.PENDING && tapEligible && listener.onUp(event)) tapDownTime = -1;
            owner = Owner.IDLE;
        }
    }

    boolean isDrag(MotionEvent event) {
        float dx = event.getX() - downX, dy = event.getY() - downY;
        return owner == Owner.SCROLL || dx * dx + dy * dy > tapSlopSquared;
    }

    void cancel() {
        owner = Owner.CONSUMED;
        tapEligible = false;
        tapDownTime = -1;
        cancelDetector();
    }

    /** What was touched is no longer there: a finger that is down may only go on dragging, and anything else ends. */
    void dragOnly() {
        if (owner != Owner.PENDING && owner != Owner.SCROLL) {
            cancel();
            return;
        }
        tapDownTime = -1;
        if (owner == Owner.SCROLL || !tapEligible) return;
        tapEligible = false;
        beginDrag();
    }

    /** Has the detector take the touch that is under way for a new one, without the long press that would end a drag. */
    private void beginDrag() {
        cancelDetector();
        gestures.setIsLongpressEnabled(false);
        MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, downX, downY, 0);
        gestures.onTouchEvent(down);
        down.recycle();
    }
    boolean isDragging() { return owner == Owner.SCROLL; }

    void claimSelection() { cancel(); owner = Owner.SELECTION; }
    boolean isInProgress() { return owner == Owner.SCALE || scale.isInProgress(); }

    private void cancelDetector() {
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(downTime < 0 ? now : downTime, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        gestures.onTouchEvent(cancel);
        cancel.recycle();
    }
}
